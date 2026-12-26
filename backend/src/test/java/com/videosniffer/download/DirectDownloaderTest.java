package com.videosniffer.download;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.videosniffer.config.AppProperties;
import com.videosniffer.http.HttpFetcher;
import com.videosniffer.http.HttpStatusException;
import com.videosniffer.http.MediaProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Télécharge un faux MP4 servi par un petit serveur HTTP local qui gère (ou non) les requêtes Range. */
class DirectDownloaderTest {

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");

    @TempDir
    Path tmp;

    private HttpServer server;
    private byte[] file;
    private final AtomicInteger rangedRequests = new AtomicInteger();
    private final AtomicInteger failuresToInject = new AtomicInteger();
    private final AtomicInteger rateLimitsToInject = new AtomicInteger();
    private volatile String retryAfter = "0";
    private volatile boolean rangeSupported = true;
    private DirectDownloader downloader;
    private HttpFetcher http;

    @BeforeEach
    void setUp() throws IOException {
        // 20 Mo + quelques octets : 3 morceaux de 8 Mo, le dernier incomplet
        file = new byte[(int) (2.5 * DirectDownloader.CHUNK_SIZE) + 123];
        new Random(42).nextBytes(file);
        System.arraycopy(new byte[]{0, 0, 0, 0x20, 'f', 't', 'y', 'p'}, 0, file, 0, 8);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/movies/film.mp4", this::serve);
        server.start();

        AppProperties props = new AppProperties(tmp, "ffmpeg", 4, 1, 3, 10, Duration.ofSeconds(10), "test");
        http = new HttpFetcher(props);
        downloader = new DirectDownloader(http, props);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void serve(HttpExchange ex) throws IOException {
        if (!"https://site.example/".equals(ex.getRequestHeaders().getFirst("Referer"))) {
            ex.sendResponseHeaders(403, -1);
            ex.close();
            return;
        }
        if (ex.getRequestHeaders().getFirst("Range") != null && rateLimitsToInject.getAndDecrement() > 0) {
            if (retryAfter != null) ex.getResponseHeaders().set("Retry-After", retryAfter);
            ex.sendResponseHeaders(429, -1);
            ex.close();
            return;
        }
        String range = ex.getRequestHeaders().getFirst("Range");
        Matcher m = range == null ? null : RANGE.matcher(range);
        ex.getResponseHeaders().set("Content-Type", "video/mp4");
        try (OutputStream os = ex.getResponseBody()) {
            if (rangeSupported && m != null && m.matches()) {
                int start = Integer.parseInt(m.group(1));
                int end = m.group(2).isEmpty() ? file.length - 1 : Math.min(file.length - 1, Integer.parseInt(m.group(2)));
                if (start > 0 && failuresToInject.getAndDecrement() > 0) {
                    // coupure au milieu de la réponse : le morceau doit être retéléchargé
                    ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + file.length);
                    ex.sendResponseHeaders(206, end - start + 1);
                    os.write(file, start, 1000);
                    os.flush();
                    throw new IOException("coupure simulée");
                }
                rangedRequests.incrementAndGet();
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + file.length);
                ex.sendResponseHeaders(206, end - start + 1);
                os.write(file, start, end - start + 1);
            } else {
                ex.sendResponseHeaders(200, file.length);
                os.write(file);
            }
        }
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/movies/film.mp4?ff=123.token";
    }

    private static final Map<String, String> HEADERS = Map.of("referer", "https://site.example/");

    @Test
    void probeReadsOnlyTheHead() throws IOException {
        MediaProbe probe = http.probe(url(), HEADERS);

        assertThat(probe.rangeSupported()).isTrue();
        assertThat(probe.totalSize()).isEqualTo(file.length);
        assertThat(probe.isDirectMedia()).isTrue();
        assertThat(probe.head()).hasSize(64);
    }

    @Test
    void downloadsInParallelChunksWithRetry() throws Exception {
        failuresToInject.set(1);
        DownloadJob job = new DownloadJob("1", request());
        Path target = tmp.resolve("out.mp4");

        downloader.download(job, http.probe(url(), HEADERS), HEADERS, target);

        assertThat(Files.readAllBytes(target)).isEqualTo(file);
        assertThat(job.toStatus().totalSegments()).isEqualTo(3);
        assertThat(job.toStatus().doneSegments()).isEqualTo(3);
        assertThat(job.toStatus().bytesDownloaded()).isEqualTo(file.length);
    }

    @Test
    void fallsBackToSingleStreamWhenRangesAreIgnored() throws Exception {
        rangeSupported = false;
        DownloadJob job = new DownloadJob("2", request());
        Path target = tmp.resolve("out2.mp4");

        MediaProbe probe = http.probe(url(), HEADERS);
        assertThat(probe.rangeSupported()).isFalse();
        downloader.download(job, probe, HEADERS, target);

        assertThat(Files.readAllBytes(target)).isEqualTo(file);
        assertThat(job.toStatus().totalSegments()).isEqualTo(1);
    }

    @Test
    void waitsAndRetriesWhenServerReturns429() throws Exception {
        // Plus de 429 que l'ancien budget de 3 essais : chaque 429 doit donner lieu à une pause, pas à un échec.
        MediaProbe probe = http.probe(url(), HEADERS);
        rateLimitsToInject.set(6);
        DownloadJob job = new DownloadJob("3", request());
        Path target = tmp.resolve("out3.mp4");

        downloader.download(job, probe, HEADERS, target);

        assertThat(Files.readAllBytes(target)).isEqualTo(file);
        assertThat(rateLimitsToInject.get()).isNegative();
    }

    @Test
    void failsWithExplicitMessageWhenRateLimitPersists() {
        rateLimitsToInject.set(Integer.MAX_VALUE);

        assertThatThrownBy(() -> http.probe(url(), HEADERS))
                .isInstanceOf(HttpStatusException.class)
                .hasMessageContaining("HTTP 429")
                .hasMessageContaining("parallel-segments");
    }

    private DownloadRequest request() {
        return new DownloadRequest("film", null, url(), null, null, null, HEADERS, "mp4", "DIRECT");
    }
}
