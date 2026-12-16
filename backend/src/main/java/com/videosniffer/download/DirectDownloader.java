package com.videosniffer.download;

import com.videosniffer.config.AppProperties;
import com.videosniffer.http.HttpFetcher;
import com.videosniffer.http.MediaProbe;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Télécharge un fichier vidéo direct (MP4, WebM…) : par morceaux en parallèle quand le serveur accepte les
 * requêtes partielles, sinon en un seul flux. Les octets sont écrits directement à leur place dans le fichier,
 * sans jamais garder le fichier en mémoire.
 */
@Component
public class DirectDownloader {

    static final long CHUNK_SIZE = 8L * 1024 * 1024;

    private final HttpFetcher http;
    private final AppProperties props;

    public DirectDownloader(HttpFetcher http, AppProperties props) {
        this.http = http;
        this.props = props;
    }

    public MediaProbe probe(String url, Map<String, String> headers) throws IOException {
        return http.probe(url, headers);
    }

    /** Télécharge le fichier décrit par {@code probe} dans {@code target}. */
    public void download(DownloadJob job, MediaProbe probe, Map<String, String> headers, Path target)
            throws IOException, InterruptedException {
        Long size = probe.totalSize();
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            if (!probe.rangeSupported() || size == null || size <= 0) {
                job.setTotalSegments(1);
                http.downloadRange(probe.url(), headers, 0, null, channel, job::addBytes);
                job.chunkDone();
                return;
            }

            int chunks = (int) ((size + CHUNK_SIZE - 1) / CHUNK_SIZE);
            job.setTotalSegments(chunks);
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(props.parallelSegments(), chunks));
            try {
                List<Future<?>> futures = new ArrayList<>(chunks);
                for (int i = 0; i < chunks; i++) {
                    long start = i * CHUNK_SIZE;
                    long end = Math.min(size, start + CHUNK_SIZE) - 1;
                    futures.add(pool.submit(() -> {
                        if (job.isCancelRequested() || Thread.currentThread().isInterrupted()) {
                            throw new CancellationException();
                        }
                        http.downloadRange(probe.url(), headers, start, end, channel, job::addBytes);
                        job.chunkDone();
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
            if (channel.size() != size) {
                throw new IOException("Fichier incomplet : " + channel.size() + " octets sur " + size);
            }
        }
    }
}
