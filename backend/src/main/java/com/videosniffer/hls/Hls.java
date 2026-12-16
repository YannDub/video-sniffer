package com.videosniffer.hls;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Modèle des playlists HLS (RFC 8216). */
public final class Hls {

    private Hls() {
    }

    public record ByteRange(long length, long offset) {
    }

    /** Clé de chiffrement déclarée par #EXT-X-KEY. */
    public record Key(String method, String uri, byte[] iv, String keyFormat) {

        public boolean isAes128() {
            return "AES-128".equalsIgnoreCase(method) && isIdentityFormat();
        }

        /** SAMPLE-AES ou KEYFORMAT propriétaire (Widevine, PlayReady, FairPlay) = DRM. */
        public boolean isDrm() {
            String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
            return m.startsWith("SAMPLE-AES") || !isIdentityFormat();
        }

        private boolean isIdentityFormat() {
            return keyFormat == null || keyFormat.isBlank() || "identity".equalsIgnoreCase(keyFormat);
        }
    }

    /** Segment d'initialisation (#EXT-X-MAP), utilisé par les flux fMP4. */
    public record InitSection(String uri, ByteRange range, Key key) {
    }

    public record Segment(int index, long sequence, double duration, String uri, ByteRange range, Key key,
                          InitSection init) {
    }

    public record MediaPlaylist(String url, double targetDuration, long mediaSequence, boolean endList,
                                List<Segment> segments, List<Key> keys) {

        public double totalDuration() {
            return segments.stream().mapToDouble(Segment::duration).sum();
        }

        public boolean isFmp4() {
            return segments.stream().anyMatch(s -> s.init() != null);
        }

        public boolean isDrm() {
            return keys.stream().anyMatch(Key::isDrm);
        }

        public String encryptionLabel() {
            if (keys.isEmpty()) return "Aucun";
            Set<String> labels = new LinkedHashSet<>();
            for (Key k : keys) {
                labels.add(k.isDrm() ? "DRM (" + k.method() + (k.keyFormat() != null ? ", " + k.keyFormat() : "") + ")"
                        : k.method());
            }
            return String.join(" + ", labels);
        }
    }

    public record Variant(String url, long bandwidth, Long averageBandwidth, Integer width, Integer height,
                          String codecs, Double frameRate, String audioGroup, String subtitlesGroup) {
    }

    /** Rendu alternatif déclaré par #EXT-X-MEDIA (pistes audio, sous-titres…). */
    public record Rendition(String type, String groupId, String language, String name, boolean defaultTrack,
                            boolean autoselect, String uri, String channels) {
    }

    public record MasterPlaylist(String url, List<Variant> variants, List<Rendition> renditions) {
    }
}
