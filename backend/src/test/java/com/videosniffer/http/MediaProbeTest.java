package com.videosniffer.http;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class MediaProbeTest {

    private static final byte[] MP4_HEAD = {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    private static MediaProbe probe(String url, String type, byte[] head) {
        return new MediaProbe(url, 206, type, 3_844_139_805L, true, head);
    }

    @Test
    void parsesTotalSizeFromContentRange() {
        assertThat(MediaProbe.totalFromContentRange("bytes 0-63/3844139805")).isEqualTo(3_844_139_805L);
        assertThat(MediaProbe.totalFromContentRange("bytes 0-63/*")).isNull();
        assertThat(MediaProbe.totalFromContentRange(null)).isNull();
    }

    @Test
    void detectsDirectMp4FromSignedUrl() {
        MediaProbe p = probe("https://pro1.goliath.website/movies/Film.mp4?ff=1796661959.abc", "video/mp4", MP4_HEAD);
        assertThat(p.isPlaylist()).isFalse();
        assertThat(p.isDirectMedia()).isTrue();
        assertThat(p.extension()).isEqualTo("mp4");
    }

    @Test
    void detectsMediaBySignatureWhenServedAsOctetStream() {
        MediaProbe p = probe("https://cdn.example.com/dl?id=42", "application/octet-stream", MP4_HEAD);
        assertThat(p.isDirectMedia()).isTrue();
        byte[] webm = {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0, 0, 0, 0};
        assertThat(probe("https://x/y", null, webm).isDirectMedia()).isTrue();
    }

    @Test
    void playlistIsNotDirectMedia() {
        MediaProbe p = probe("https://x/master.m3u8", "application/octet-stream",
                "﻿#EXTM3U\n#EXT-X-VERSION:3\n".getBytes(StandardCharsets.UTF_8));
        assertThat(p.isPlaylist()).isTrue();
        assertThat(p.isDirectMedia()).isFalse();
    }

    @Test
    void htmlPageIsNotDirectMedia() {
        MediaProbe p = probe("https://x/video.mp4", "text/html; charset=utf-8",
                "<!doctype html>".getBytes(StandardCharsets.UTF_8));
        assertThat(p.isDirectMedia()).isFalse();
    }
}
