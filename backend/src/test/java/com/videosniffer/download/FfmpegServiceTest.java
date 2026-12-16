package com.videosniffer.download;

import com.videosniffer.download.FfmpegService.MediaInfo;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FfmpegServiceTest {

    @Test
    void parsesFfmpegInputInfo() {
        String out = """
                Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'https://pro1.goliath.website/movies/Film.mp4?ff=1':
                  Metadata:
                    major_brand     : isom
                  Duration: 01:16:03.52, start: 0.000000, bitrate: 6739 kb/s
                  Stream #0:0[0x1](und): Video: hevc (Main 10) (hvc1 / 0x31637668), yuv420p10le(tv, bt709), 1920x1036 [SAR 1:1 DAR 480:259], 6100 kb/s, 23.98 fps, 23.98 tbr, 24k tbn (default)
                  Stream #0:1[0x2](fre): Audio: eac3 (ec-3 / 0x332D6365), 48000 Hz, 5.1(side), fltp, 384 kb/s (default)
                  Stream #0:2[0x3](eng): Audio: aac (LC) (mp4a / 0x6134706D), 48000 Hz, stereo, fltp, 128 kb/s
                At least one output file must be specified
                """;
        MediaInfo info = FfmpegService.parseInfo(out).orElseThrow();

        assertThat(info.durationSeconds()).isCloseTo(4563.52, org.assertj.core.data.Offset.offset(0.001));
        assertThat(info.bitrate()).isEqualTo(6_739_000L);
        assertThat(info.videoCodec()).isEqualTo("hevc");
        assertThat(info.width()).isEqualTo(1920);
        assertThat(info.height()).isEqualTo(1036);
        assertThat(info.frameRate()).isEqualTo(23.98);
        assertThat(info.audio()).hasSize(2);
        assertThat(info.audio().get(0).language()).isEqualTo("fre");
        assertThat(info.audio().get(0).codec()).isEqualTo("eac3");
        assertThat(info.audio().get(0).channels()).isEqualTo("5.1(side)");
        assertThat(info.audio().get(1).language()).isEqualTo("eng");
    }

    @Test
    void returnsEmptyWhenFfmpegFailed() {
        assertThat(FfmpegService.parseInfo("https://x/y.mp4: Server returned 403 Forbidden")).isEmpty();
    }
}
