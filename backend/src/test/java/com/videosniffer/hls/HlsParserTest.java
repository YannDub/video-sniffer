package com.videosniffer.hls;

import com.videosniffer.hls.Hls.MasterPlaylist;
import com.videosniffer.hls.Hls.MediaPlaylist;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HlsParserTest {

    private final HlsParser parser = new HlsParser();

    @Test
    void parsesMasterWithAudioTracks() {
        String m3u8 = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="fr",NAME="Français",DEFAULT=YES,URI="audio/fr.m3u8"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",URI="audio/en.m3u8"
                #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",LANGUAGE="fr",NAME="FR",URI="subs/fr.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud",SUBTITLES="subs"
                1080/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=854x480,AUDIO="aud"
                /abs/480.m3u8?token=abc
                """;
        MasterPlaylist master = parser.parseMaster(m3u8, "https://cdn.example.com/video/master.m3u8?t=1");

        assertThat(master.variants()).hasSize(2);
        assertThat(master.variants().get(0).height()).isEqualTo(1080);
        assertThat(master.variants().get(0).codecs()).isEqualTo("avc1.640028,mp4a.40.2");
        assertThat(master.variants().get(0).url()).isEqualTo("https://cdn.example.com/video/1080/index.m3u8");
        assertThat(master.variants().get(1).url()).isEqualTo("https://cdn.example.com/abs/480.m3u8?token=abc");
        assertThat(master.renditions()).hasSize(3);
        assertThat(master.renditions().get(0).language()).isEqualTo("fr");
        assertThat(master.renditions().get(0).defaultTrack()).isTrue();
        assertThat(master.renditions().get(1).uri()).isEqualTo("https://cdn.example.com/video/audio/en.m3u8");
    }

    @Test
    void parsesMediaWithAesKey() {
        String m3u8 = """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXT-X-MEDIA-SEQUENCE:5
                #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x0000000000000000000000000000ABCD
                #EXTINF:10.0,
                seg0.ts
                #EXTINF:4.5,
                seg1.ts
                #EXT-X-ENDLIST
                """;
        MediaPlaylist media = parser.parseMedia(m3u8, "https://cdn.example.com/v/index.m3u8");

        assertThat(media.segments()).hasSize(2);
        assertThat(media.totalDuration()).isEqualTo(14.5);
        assertThat(media.endList()).isTrue();
        assertThat(media.isDrm()).isFalse();
        assertThat(media.segments().get(1).sequence()).isEqualTo(6);
        assertThat(media.segments().get(0).key().isAes128()).isTrue();
        assertThat(media.segments().get(0).key().iv()[15]).isEqualTo((byte) 0xCD);
        assertThat(media.segments().get(0).key().uri()).isEqualTo("https://cdn.example.com/v/key.bin");
    }

    @Test
    void detectsDrm() {
        String m3u8 = """
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://abc",KEYFORMAT="com.apple.streamingkeydelivery"
                #EXTINF:6,
                a.ts
                #EXT-X-ENDLIST
                """;
        assertThat(parser.parseMedia(m3u8, "https://x.y/a.m3u8").isDrm()).isTrue();
    }
}
