package com.videosniffer.download;

import java.time.Instant;

public record DownloadStatus(
        String id,
        String title,
        /* "HLS" ou "DIRECT" : pour un fichier direct, les « segments » sont des morceaux de 8 Mo */
        String type,
        DownloadJob.Status status,
        String message,
        double progress,
        int doneSegments,
        int totalSegments,
        long bytesDownloaded,
        String outputFile,
        String error,
        Instant createdAt,
        Instant finishedAt
) {
}
