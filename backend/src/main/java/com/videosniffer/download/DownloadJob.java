package com.videosniffer.download;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class DownloadJob {

    public enum Status {
        QUEUED, PREPARING, DOWNLOADING, MERGING, COMPLETED, FAILED, CANCELLED;

        public boolean isFinished() {
            return this == COMPLETED || this == FAILED || this == CANCELLED;
        }
    }

    private final String id;
    private final DownloadRequest request;
    private final Instant createdAt = Instant.now();
    private final AtomicInteger totalSegments = new AtomicInteger();
    private final AtomicInteger doneSegments = new AtomicInteger();
    private final AtomicLong bytes = new AtomicLong();

    private volatile Status status = Status.QUEUED;
    private volatile String message = "En attente…";
    private volatile String error;
    private volatile Path outputFile;
    private volatile Instant finishedAt;
    private volatile boolean cancelRequested;
    private volatile Future<?> future;

    public DownloadJob(String id, DownloadRequest request) {
        this.id = id;
        this.request = request;
    }

    public String id() {
        return id;
    }

    public DownloadRequest request() {
        return request;
    }

    public Status status() {
        return status;
    }

    public Path outputFile() {
        return outputFile;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    void setFuture(Future<?> future) {
        this.future = future;
    }

    synchronized void update(Status status, String message) {
        if (this.status.isFinished()) return;
        this.status = status;
        this.message = message;
    }

    void setTotalSegments(int total) {
        totalSegments.set(total);
    }

    void segmentDone(long size) {
        doneSegments.incrementAndGet();
        bytes.addAndGet(size);
    }

    /** Pour les fichiers directs : octets comptés au fil de l'eau (négatif si une tentative est annulée). */
    void addBytes(long delta) {
        bytes.addAndGet(delta);
    }

    void chunkDone() {
        doneSegments.incrementAndGet();
    }

    synchronized void complete(Path output) {
        this.outputFile = output;
        this.status = Status.COMPLETED;
        this.message = "Terminé";
        this.finishedAt = Instant.now();
    }

    synchronized void fail(String error) {
        if (status.isFinished()) return;
        this.status = Status.FAILED;
        this.error = error;
        this.message = "Échec";
        this.finishedAt = Instant.now();
    }

    synchronized void markCancelled() {
        if (status.isFinished()) return;
        this.status = Status.CANCELLED;
        this.message = "Annulé";
        this.finishedAt = Instant.now();
    }

    void cancel() {
        cancelRequested = true;
        Future<?> f = future;
        if (f != null) f.cancel(true);
        markCancelled();
    }

    public DownloadStatus toStatus() {
        int total = totalSegments.get();
        int done = doneSegments.get();
        double progress = switch (status) {
            case COMPLETED, MERGING -> 1.0;
            case QUEUED, PREPARING -> 0.0;
            default -> total == 0 ? 0.0 : (double) done / total;
        };
        String title = request.title() == null || request.title().isBlank() ? "video" : request.title();
        return new DownloadStatus(id, title, request.isDirect() ? "DIRECT" : "HLS", status, message, progress, done, total, bytes.get(),
                outputFile == null ? null : outputFile.toString(), error, createdAt, finishedAt);
    }
}
