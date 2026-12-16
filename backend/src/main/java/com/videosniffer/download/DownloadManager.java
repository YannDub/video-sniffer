package com.videosniffer.download;

import com.videosniffer.analyze.AnalyzeService;
import com.videosniffer.config.AppProperties;
import com.videosniffer.hls.Hls.InitSection;
import com.videosniffer.hls.Hls.Key;
import com.videosniffer.hls.Hls.MasterPlaylist;
import com.videosniffer.hls.Hls.MediaPlaylist;
import com.videosniffer.hls.Hls.Segment;
import com.videosniffer.hls.Hls.Variant;
import com.videosniffer.hls.HlsException;
import com.videosniffer.hls.HlsParser;
import com.videosniffer.http.HttpFetcher;
import com.videosniffer.http.MediaProbe;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Télécharge les segments HLS en parallèle, déchiffre l'AES-128 standard si besoin,
 * recolle les segments par piste puis remuxe le tout avec ffmpeg.
 */
@Service
public class DownloadManager {

    private static final Logger log = LoggerFactory.getLogger(DownloadManager.class);

    private final Map<String, DownloadJob> jobs = new ConcurrentHashMap<>();
    private final ExecutorService jobExecutor;
    private final HttpFetcher http;
    private final HlsParser parser;
    private final FfmpegService ffmpeg;
    private final AppProperties props;
    private final DirectDownloader direct;

    public DownloadManager(HttpFetcher http, HlsParser parser, FfmpegService ffmpeg, AppProperties props,
                           DirectDownloader direct) {
        this.http = http;
        this.parser = parser;
        this.ffmpeg = ffmpeg;
        this.props = props;
        this.direct = direct;
        this.jobExecutor = Executors.newFixedThreadPool(props.maxConcurrentJobs());
    }

    @PreDestroy
    void shutdown() {
        jobs.values().forEach(DownloadJob::cancel);
        jobExecutor.shutdownNow();
    }

    // ---------------------------------------------------------------- API

    public DownloadJob submit(DownloadRequest request) {
        AnalyzeService.validateUrl(request.videoUrl());
        if (request.audioUrl() != null && !request.audioUrl().isBlank()) AnalyzeService.validateUrl(request.audioUrl());
        DownloadJob job = new DownloadJob(UUID.randomUUID().toString(), request);
        jobs.put(job.id(), job);
        job.setFuture(jobExecutor.submit(() -> run(job)));
        return job;
    }

    public List<DownloadJob> list() {
        return jobs.values().stream().sorted(Comparator.comparing(DownloadJob::createdAt).reversed()).toList();
    }

    public Optional<DownloadJob> get(String id) {
        return Optional.ofNullable(jobs.get(id));
    }

    /** Annule un téléchargement en cours, ou retire de la liste un téléchargement terminé. */
    public boolean cancelOrRemove(String id) {
        DownloadJob job = jobs.get(id);
        if (job == null) return false;
        if (job.status().isFinished()) {
            jobs.remove(id);
        } else {
            job.cancel();
        }
        return true;
    }

    // ---------------------------------------------------------------- traitement

    private void run(DownloadJob job) {
        DownloadRequest req = job.request();
        Map<String, String> headers = req.headers() == null ? Map.of() : req.headers();
        Path work = null;
        try {
            job.update(DownloadJob.Status.PREPARING, "Vérification de ffmpeg…");
            if (ffmpeg.version().isEmpty()) {
                throw new IOException("ffmpeg introuvable (" + props.ffmpegPath()
                        + "). Installez-le ou renseignez app.ffmpeg-path dans application.yml");
            }
            if (req.isDirect()) {
                work = Files.createTempDirectory(Files.createDirectories(props.outputDir()), ".video-sniffer-");
                runDirect(job, headers, work);
                return;
            }
            job.update(DownloadJob.Status.PREPARING, "Lecture des playlists…");
            MediaPlaylist video = loadMedia(req.videoUrl(), headers);
            MediaPlaylist audio = isBlank(req.audioUrl()) ? null : loadMedia(req.audioUrl(), headers);
            check(video);
            if (audio != null) check(audio);

            Files.createDirectories(props.outputDir());
            work = Files.createTempDirectory("video-sniffer-");
            job.setTotalSegments(video.segments().size() + (audio == null ? 0 : audio.segments().size()));

            job.update(DownloadJob.Status.DOWNLOADING, "Téléchargement de la vidéo…");
            Path videoFile = downloadTrack(job, video, headers, work, "video");
            Path audioFile = null;
            if (audio != null) {
                job.update(DownloadJob.Status.DOWNLOADING, "Téléchargement de l'audio…");
                audioFile = downloadTrack(job, audio, headers, work, "audio");
            }

            String container = "mkv".equalsIgnoreCase(req.container()) ? "mkv" : "mp4";
            Path output = uniqueOutput(sanitize(req.title()), container);

            job.update(DownloadJob.Status.MERGING, "Assemblage avec ffmpeg…");
            ffmpeg.merge(videoFile, audioFile, output, work.resolve("ffmpeg.log"));

            if (!isBlank(req.subtitleUrl())) {
                try {
                    job.update(DownloadJob.Status.MERGING, "Récupération des sous-titres…");
                    String lang = isBlank(req.subtitleLanguage()) ? "sub" : sanitize(req.subtitleLanguage());
                    String base = output.getFileName().toString().replaceFirst("\\.[^.]+$", "");
                    downloadSubtitles(req.subtitleUrl(), headers, output.resolveSibling(base + "." + lang + ".vtt"));
                } catch (Exception e) {
                    log.warn("Sous-titres ignorés : {}", e.getMessage());
                }
            }

            job.complete(output);
            log.info("Téléchargement terminé : {}", output);
        } catch (InterruptedException | InterruptedIOException | CancellationException e) {
            job.markCancelled();
        } catch (Exception e) {
            if (job.isCancelRequested()) {
                job.markCancelled();
            } else {
                log.error("Échec du téléchargement {}", job.id(), e);
                job.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Fichier vidéo direct : téléchargement par morceaux puis remux ffmpeg (index moov en tête, conteneur choisi).
     * Le dossier de travail est dans le dossier de sortie : un film fait souvent plusieurs Go,
     * inutile de remplir le disque système ni de recopier le fichier d'un disque à l'autre.
     */
    private void runDirect(DownloadJob job, Map<String, String> headers, Path work)
            throws IOException, InterruptedException {
        DownloadRequest req = job.request();
        job.update(DownloadJob.Status.PREPARING, "Lecture des informations du fichier…");
        MediaProbe probe = direct.probe(req.videoUrl(), headers);
        if (!probe.isDirectMedia()) {
            throw new HlsException("La ressource n'est pas un fichier vidéo (" + probe.contentType() + ")");
        }
        Path source = work.resolve("source." + probe.extension());

        job.update(DownloadJob.Status.DOWNLOADING, probe.rangeSupported()
                ? "Téléchargement de la vidéo…"
                : "Téléchargement de la vidéo (un seul flux : le serveur refuse les requêtes partielles)…");
        direct.download(job, probe, headers, source);

        String container = "mkv".equalsIgnoreCase(req.container()) ? "mkv" : "mp4";
        Path output = uniqueOutput(sanitize(req.title()), container);
        job.update(DownloadJob.Status.MERGING, "Remux avec ffmpeg…");
        try {
            ffmpeg.merge(source, null, output, work.resolve("ffmpeg.log"));
        } catch (IOException e) {
            // Conteneur exotique : on garde le fichier tel que servi plutôt que de tout perdre.
            log.warn("Remux impossible, fichier conservé tel quel : {}", e.getMessage());
            Files.deleteIfExists(output);
            output = uniqueOutput(sanitize(req.title()), probe.extension());
            Files.move(source, output);
        }
        job.complete(output);
        log.info("Téléchargement terminé : {}", output);
    }

    /** Charge une playlist média ; si on reçoit une master, prend la meilleure qualité. */
    private MediaPlaylist loadMedia(String url, Map<String, String> headers) throws IOException {
        String content = http.getText(url, headers);
        parser.ensurePlaylist(content, url);
        if (parser.isMaster(content)) {
            MasterPlaylist master = parser.parseMaster(content, url);
            Variant best = master.variants().stream()
                    .max(Comparator.comparingLong(Variant::bandwidth))
                    .orElseThrow(() -> new HlsException("Playlist master sans variante : " + url));
            return loadMedia(best.url(), headers);
        }
        return parser.parseMedia(content, url);
    }

    private static void check(MediaPlaylist playlist) {
        if (playlist.isDrm()) {
            throw new HlsException("Ce flux est protégé par DRM (" + playlist.encryptionLabel()
                    + ") : il ne peut pas être téléchargé.");
        }
        if (!playlist.endList()) {
            throw new HlsException("Flux en direct (live) : non supporté.");
        }
        if (playlist.segments().isEmpty()) {
            throw new HlsException("Aucun segment dans la playlist " + playlist.url());
        }
    }

    private Path downloadTrack(DownloadJob job, MediaPlaylist playlist, Map<String, String> headers,
                               Path work, String name) throws IOException, InterruptedException {
        Path dir = Files.createDirectories(work.resolve(name));
        Map<String, byte[]> keyCache = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(props.parallelSegments());
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Segment segment : playlist.segments()) {
                futures.add(pool.submit(() -> {
                    if (job.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                        throw new CancellationException();
                    }
                    byte[] data = http.getBytes(segment.uri(), headers, segment.range());
                    data = decrypt(data, segment.key(), segment.sequence(), headers, keyCache);
                    Files.write(segmentPath(dir, segment), data);
                    job.segmentDone(data.length);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof IOException io) throw io;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new IOException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // Recollage des segments dans l'ordre (TS : concaténation binaire ; fMP4 : init + fragments)
        Path out = work.resolve(name + (playlist.isFmp4() ? ".mp4" : ".ts"));
        try (OutputStream os = Files.newOutputStream(out)) {
            InitSection lastInit = null;
            for (Segment segment : playlist.segments()) {
                if (segment.init() != null && segment.init() != lastInit) {
                    os.write(fetchInit(segment.init(), headers, keyCache));
                    lastInit = segment.init();
                }
                Files.copy(segmentPath(dir, segment), os);
            }
        }
        deleteRecursively(dir);
        return out;
    }

    private byte[] fetchInit(InitSection init, Map<String, String> headers, Map<String, byte[]> keyCache)
            throws IOException {
        byte[] data = http.getBytes(init.uri(), headers, init.range());
        // La section d'init n'est chiffrée que si une clé AES-128 avec IV explicite la précède
        if (init.key() != null && init.key().isAes128() && init.key().iv() != null) {
            data = decrypt(data, init.key(), 0, headers, keyCache);
        }
        return data;
    }

    private byte[] decrypt(byte[] data, Key key, long sequence, Map<String, String> headers,
                           Map<String, byte[]> keyCache) throws IOException {
        if (key == null || !key.isAes128()) return data;
        if (key.uri() == null) throw new HlsException("Clé AES-128 sans URI");

        byte[] keyBytes = keyCache.get(key.uri());
        if (keyBytes == null) {
            keyBytes = http.getBytes(key.uri(), headers, null);
            if (keyBytes.length != 16) {
                throw new HlsException("Clé AES-128 invalide (" + keyBytes.length + " octets) : " + key.uri());
            }
            keyCache.put(key.uri(), keyBytes);
        }
        byte[] iv = key.iv() != null ? key.iv() : ByteBuffer.allocate(16).putLong(8, sequence).array();

        try {
            return aes(data, keyBytes, iv, "AES/CBC/PKCS5Padding");
        } catch (BadPaddingException e) {
            try {
                return aes(data, keyBytes, iv, "AES/CBC/NoPadding");
            } catch (GeneralSecurityException e2) {
                throw new IOException("Déchiffrement AES-128 impossible", e2);
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("Déchiffrement AES-128 impossible", e);
        }
    }

    private static byte[] aes(byte[] data, byte[] key, byte[] iv, String transformation)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(transformation);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    private void downloadSubtitles(String url, Map<String, String> headers, Path target) throws IOException {
        String content = http.getText(url, headers);
        if (!HlsParser.normalize(content).stripLeading().startsWith("#EXTM3U")) {
            Files.writeString(target, content, StandardCharsets.UTF_8); // fichier VTT direct
            return;
        }
        MediaPlaylist playlist = parser.parseMedia(content, url);
        StringBuilder sb = new StringBuilder("WEBVTT\n\n");
        for (Segment s : playlist.segments()) {
            String part = new String(http.getBytes(s.uri(), headers, s.range()), StandardCharsets.UTF_8);
            sb.append(stripVttHeader(part)).append("\n");
        }
        Files.writeString(target, sb.toString(), StandardCharsets.UTF_8);
    }

    static String stripVttHeader(String vtt) {
        String text = HlsParser.normalize(vtt).replace("\r\n", "\n");
        if (!text.startsWith("WEBVTT")) return text.trim();
        int end = text.indexOf("\n\n");
        return end < 0 ? "" : text.substring(end + 2).trim();
    }

    // ---------------------------------------------------------------- fichiers

    private static Path segmentPath(Path dir, Segment segment) {
        return dir.resolve("%06d.seg".formatted(segment.index()));
    }

    private Path uniqueOutput(String baseName, String extension) {
        Path candidate = props.outputDir().resolve(baseName + "." + extension);
        for (int i = 2; Files.exists(candidate); i++) {
            candidate = props.outputDir().resolve(baseName + " (" + i + ")." + extension);
        }
        return candidate;
    }

    static String sanitize(String name) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        s = s.replaceAll("[. ]+$", "");
        if (s.length() > 150) s = s.substring(0, 150).trim();
        return s.isEmpty() ? "video" : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) return;
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // fichier verrouillé : tant pis, c'est un dossier temporaire
                }
            });
        } catch (IOException ignored) {
            // idem
        }
    }
}
