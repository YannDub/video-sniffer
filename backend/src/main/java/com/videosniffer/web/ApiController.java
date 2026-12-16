package com.videosniffer.web;

import com.videosniffer.analyze.AnalyzeRequest;
import com.videosniffer.analyze.AnalyzeResponse;
import com.videosniffer.analyze.AnalyzeService;
import com.videosniffer.config.AppProperties;
import com.videosniffer.download.DownloadJob;
import com.videosniffer.download.DownloadManager;
import com.videosniffer.download.DownloadRequest;
import com.videosniffer.download.DownloadStatus;
import com.videosniffer.download.FfmpegService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final AnalyzeService analyzeService;
    private final DownloadManager downloads;
    private final FfmpegService ffmpeg;
    private final AppProperties props;

    public ApiController(AnalyzeService analyzeService, DownloadManager downloads, FfmpegService ffmpeg,
                         AppProperties props) {
        this.analyzeService = analyzeService;
        this.downloads = downloads;
        this.ffmpeg = ffmpeg;
        this.props = props;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("ffmpeg", ffmpeg.version().orElse(null));
        body.put("outputDir", props.outputDir().toAbsolutePath().toString());
        return body;
    }

    @PostMapping("/analyze")
    public AnalyzeResponse analyze(@RequestBody AnalyzeRequest request) throws IOException {
        return analyzeService.analyze(request.url(), request.headers());
    }

    @GetMapping("/downloads")
    public List<DownloadStatus> list() {
        return downloads.list().stream().map(DownloadJob::toStatus).toList();
    }

    @PostMapping("/downloads")
    public DownloadStatus create(@RequestBody DownloadRequest request) {
        return downloads.submit(request).toStatus();
    }

    @GetMapping("/downloads/{id}")
    public DownloadStatus get(@PathVariable String id) {
        return downloads.get(id).map(DownloadJob::toStatus)
                .orElseThrow(() -> new NoSuchElementException("Téléchargement inconnu : " + id));
    }

    @DeleteMapping("/downloads/{id}")
    public ResponseEntity<Void> cancel(@PathVariable String id) {
        return downloads.cancelOrRemove(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    /** Ouvre l'explorateur de fichiers sur la vidéo téléchargée (ou sur le dossier de sortie). */
    @PostMapping("/downloads/{id}/reveal")
    public ResponseEntity<Void> reveal(@PathVariable String id) throws IOException {
        Path file = downloads.get(id).map(DownloadJob::outputFile).orElse(null);
        openInExplorer(file != null && Files.exists(file) ? file : null);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/open-output-dir")
    public ResponseEntity<Void> openOutputDir() throws IOException {
        openInExplorer(null);
        return ResponseEntity.noContent().build();
    }

    private void openInExplorer(Path file) throws IOException {
        Path dir = Files.createDirectories(props.outputDir());
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        ProcessBuilder pb;
        if (os.contains("win")) {
            pb = file != null ? new ProcessBuilder("explorer.exe", "/select,", file.toString())
                    : new ProcessBuilder("explorer.exe", dir.toString());
        } else if (os.contains("mac")) {
            pb = file != null ? new ProcessBuilder("open", "-R", file.toString())
                    : new ProcessBuilder("open", dir.toString());
        } else {
            pb = new ProcessBuilder("xdg-open", (file != null ? file.getParent() : dir).toString());
        }
        pb.start();
    }
}
