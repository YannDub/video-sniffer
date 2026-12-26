package com.videosniffer.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Path outputDir,
        String ffmpegPath,
        int parallelSegments,
        int maxConcurrentJobs,
        int retries,
        int rateLimitRetries,
        Duration httpTimeout,
        String defaultUserAgent
) {
    public AppProperties {
        if (ffmpegPath == null || ffmpegPath.isBlank()) ffmpegPath = "ffmpeg";
        if (parallelSegments <= 0) parallelSegments = 8;
        if (maxConcurrentJobs <= 0) maxConcurrentJobs = 2;
        if (retries <= 0) retries = 4;
        if (rateLimitRetries <= 0) rateLimitRetries = 10;
        if (httpTimeout == null) httpTimeout = Duration.ofSeconds(30);
        if (outputDir == null) outputDir = Path.of(System.getProperty("user.home"), "Downloads", "VideoSniffer");
    }
}
