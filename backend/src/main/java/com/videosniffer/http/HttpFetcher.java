package com.videosniffer.http;

import com.videosniffer.config.AppProperties;
import com.videosniffer.hls.Hls.ByteRange;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;

/**
 * Client HTTP qui rejoue les en-têtes utiles capturés par l'extension (Referer, Origin, Cookie…),
 * indispensables pour beaucoup d'hébergeurs vidéo qui vérifient la provenance des requêtes.
 */
@Component
public class HttpFetcher {

    private static final Set<String> FORWARDED_HEADERS =
            Set.of("referer", "origin", "user-agent", "cookie", "authorization", "accept-language");
    private static final int PROBE_BYTES = 64;

    private final HttpClient client;
    private final AppProperties props;

    public HttpFetcher(AppProperties props) {
        this.props = props;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public String getText(String url, Map<String, String> headers) throws IOException {
        return new String(getBytes(url, headers, null), StandardCharsets.UTF_8);
    }

    public byte[] getBytes(String url, Map<String, String> headers, ByteRange range) throws IOException {
        return withRetries(() -> doGet(url, headers, range), () -> { });
    }

    private byte[] doGet(String url, Map<String, String> headers, ByteRange range) throws IOException {
        HttpRequest.Builder builder = request(url, headers);
        if (range != null) {
            builder.setHeader("Range", "bytes=" + range.offset() + "-" + (range.offset() + range.length() - 1));
        }
        HttpResponse<byte[]> response = send(builder, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() >= 400) {
            throw new HttpStatusException(response.statusCode(), url);
        }
        return response.body();
    }

    /**
     * Lit seulement les premiers octets de la ressource ({@code Range: bytes=0-N}) : type, taille totale et
     * prise en charge des requêtes partielles, sans télécharger un fichier qui peut faire plusieurs Go.
     */
    public MediaProbe probe(String url, Map<String, String> headers) throws IOException {
        return withRetries(() -> doProbe(url, headers), () -> { });
    }

    private MediaProbe doProbe(String url, Map<String, String> headers) throws IOException {
        HttpRequest.Builder builder = request(url, headers).setHeader("Range", "bytes=0-" + (PROBE_BYTES - 1));
        HttpResponse<InputStream> response = send(builder, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() >= 400) {
                throw new HttpStatusException(response.statusCode(), url);
            }
            // Le serveur peut ignorer le Range (200 + fichier complet) : on ne lit que le début puis on ferme.
            byte[] head = in.readNBytes(PROBE_BYTES);
            boolean partial = response.statusCode() == 206;
            Long total = partial
                    ? MediaProbe.totalFromContentRange(response.headers().firstValue("content-range").orElse(null))
                    : response.headers().firstValueAsLong("content-length").stream().boxed().findFirst().orElse(null);
            String type = response.headers().firstValue("content-type").orElse(null);
            return new MediaProbe(response.uri().toString(), response.statusCode(), type, total, partial, head);
        }
    }

    /**
     * Télécharge les octets {@code [start, end]} (bornes incluses ; {@code end} null = jusqu'à la fin) et les écrit
     * directement dans {@code target} à partir de la position {@code start}, sans tout garder en mémoire.
     * En cas d'erreur réseau, 5xx ou 429, la plage entière est retéléchargée.
     *
     * @param onBytes reçoit le nombre d'octets écrits au fil de l'eau (négatif si une tentative est annulée)
     * @return nombre d'octets écrits
     */
    public long downloadRange(String url, Map<String, String> headers, long start, Long end, FileChannel target,
                              LongConsumer onBytes) throws IOException {
        long[] written = {0};
        return withRetries(() -> {
            written[0] = 0;
            return doDownloadRange(url, headers, start, end, target, n -> {
                written[0] += n;
                onBytes.accept(n);
            });
        }, () -> onBytes.accept(-written[0]));
    }

    private long doDownloadRange(String url, Map<String, String> headers, long start, Long end, FileChannel target,
                                 LongConsumer onBytes) throws IOException {
        HttpRequest.Builder builder = request(url, headers);
        boolean ranged = start > 0 || end != null;
        if (ranged) builder.setHeader("Range", "bytes=" + start + "-" + (end == null ? "" : end));
        HttpResponse<InputStream> response = send(builder, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            int status = response.statusCode();
            if (status >= 400) throw new HttpStatusException(status, url);
            if (ranged && status != 206) {
                throw new IOException("Le serveur a ignoré la requête partielle (HTTP " + status + ") : " + url);
            }
            byte[] buffer = new byte[256 * 1024];
            long position = start;
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Téléchargement interrompu");
                ByteBuffer bb = ByteBuffer.wrap(buffer, 0, n);
                while (bb.hasRemaining()) position += target.write(bb, position);
                onBytes.accept(n);
            }
            long written = position - start;
            if (end != null && written != end - start + 1) {
                throw new IOException("Réponse tronquée : " + written + " octets reçus sur " + (end - start + 1));
            }
            return written;
        }
    }

    // ---------------------------------------------------------------- outils

    private interface IoCall<T> {
        T call() throws IOException;
    }

    /** Réessaie sur erreur réseau, 5xx, 429 et 408 ; {@code onFailedAttempt} est appelé avant chaque nouvel essai. */
    private <T> T withRetries(IoCall<T> call, Runnable onFailedAttempt) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= props.retries(); attempt++) {
            try {
                return call.call();
            } catch (HttpStatusException e) {
                if (!e.isRetryable()) throw e;
                last = e;
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            }
            onFailedAttempt.run();
            try {
                Thread.sleep(500L * attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Téléchargement interrompu");
            }
        }
        throw last;
    }

    private HttpRequest.Builder request(String url, Map<String, String> headers) throws IOException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("URL invalide : " + url, e);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(props.httpTimeout()).GET();
        boolean hasUserAgent = false;
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                String name = h.getKey() == null ? "" : h.getKey().toLowerCase(Locale.ROOT);
                if (FORWARDED_HEADERS.contains(name) && h.getValue() != null && !h.getValue().isBlank()) {
                    builder.setHeader(h.getKey(), h.getValue());
                    hasUserAgent |= name.equals("user-agent");
                }
            }
        }
        if (!hasUserAgent && props.defaultUserAgent() != null) {
            builder.setHeader("User-Agent", props.defaultUserAgent());
        }
        return builder;
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder builder, HttpResponse.BodyHandler<T> handler)
            throws IOException {
        try {
            return client.send(builder.build(), handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Téléchargement interrompu");
        }
    }
}
