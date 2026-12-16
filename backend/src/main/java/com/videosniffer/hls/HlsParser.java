package com.videosniffer.hls;

import com.videosniffer.hls.Hls.ByteRange;
import com.videosniffer.hls.Hls.InitSection;
import com.videosniffer.hls.Hls.Key;
import com.videosniffer.hls.Hls.MasterPlaylist;
import com.videosniffer.hls.Hls.MediaPlaylist;
import com.videosniffer.hls.Hls.Rendition;
import com.videosniffer.hls.Hls.Segment;
import com.videosniffer.hls.Hls.Variant;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class HlsParser {

    private static final Pattern ATTRIBUTE = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    public static String normalize(String content) {
        if (content == null) return "";
        return content.startsWith("﻿") ? content.substring(1) : content;
    }

    public void ensurePlaylist(String content, String url) {
        if (!normalize(content).stripLeading().startsWith("#EXTM3U")) {
            throw new HlsException("La ressource n'est pas une playlist M3U8 : " + url);
        }
    }

    public boolean isMaster(String content) {
        return content.contains("#EXT-X-STREAM-INF");
    }

    public MasterPlaylist parseMaster(String content, String baseUrl) {
        List<Variant> variants = new ArrayList<>();
        List<Rendition> renditions = new ArrayList<>();
        Map<String, String> pendingVariant = null;

        for (String raw : normalize(content).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingVariant = attributes(line);
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> a = attributes(line);
                renditions.add(new Rendition(
                        a.get("TYPE"),
                        a.get("GROUP-ID"),
                        a.get("LANGUAGE"),
                        a.get("NAME"),
                        "YES".equalsIgnoreCase(a.get("DEFAULT")),
                        "YES".equalsIgnoreCase(a.get("AUTOSELECT")),
                        a.containsKey("URI") ? resolve(baseUrl, a.get("URI")) : null,
                        a.get("CHANNELS")));
            } else if (!line.startsWith("#") && pendingVariant != null) {
                variants.add(toVariant(pendingVariant, resolve(baseUrl, line)));
                pendingVariant = null;
            }
        }
        return new MasterPlaylist(baseUrl, variants, renditions);
    }

    public MediaPlaylist parseMedia(String content, String baseUrl) {
        List<Segment> segments = new ArrayList<>();
        List<Key> keys = new ArrayList<>();
        long mediaSequence = 0;
        double targetDuration = 0;
        boolean endList = false;

        Key currentKey = null;
        InitSection currentInit = null;
        double pendingDuration = 0;
        ByteRange pendingRange = null;
        long nextRangeOffset = 0;

        for (String raw : normalize(content).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = parseDouble(value(line), 0);
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = (long) parseDouble(value(line), 0);
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                endList = true;
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                if ("VOD".equalsIgnoreCase(value(line))) endList = true;
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = attributes(line);
                String method = a.getOrDefault("METHOD", "NONE");
                if ("NONE".equalsIgnoreCase(method)) {
                    currentKey = null;
                } else {
                    Key key = new Key(method,
                            a.containsKey("URI") ? resolve(baseUrl, a.get("URI")) : null,
                            parseIv(a.get("IV")),
                            a.get("KEYFORMAT"));
                    keys.add(key);
                    // Plusieurs EXT-X-KEY peuvent coexister (un par système DRM) : on garde la clé "identity" si présente.
                    if (currentKey == null || !currentKey.isAes128() || key.isAes128()) currentKey = key;
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = attributes(line);
                ByteRange range = a.containsKey("BYTERANGE") ? parseRange(a.get("BYTERANGE"), 0) : null;
                currentInit = new InitSection(resolve(baseUrl, a.get("URI")), range, currentKey);
            } else if (line.startsWith("#EXTINF:")) {
                String v = value(line);
                int comma = v.indexOf(',');
                pendingDuration = parseDouble(comma >= 0 ? v.substring(0, comma) : v, 0);
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                pendingRange = parseRange(value(line), nextRangeOffset);
            } else if (!line.startsWith("#")) {
                if (pendingRange != null) nextRangeOffset = pendingRange.offset() + pendingRange.length();
                int index = segments.size();
                segments.add(new Segment(index, mediaSequence + index, pendingDuration, resolve(baseUrl, line),
                        pendingRange, currentKey, currentInit));
                pendingDuration = 0;
                pendingRange = null;
            }
        }
        return new MediaPlaylist(baseUrl, targetDuration, mediaSequence, endList, segments, keys);
    }

    // ---------------------------------------------------------------- helpers

    static Map<String, String> attributes(String line) {
        int colon = line.indexOf(':');
        String list = colon < 0 ? "" : line.substring(colon + 1);
        Map<String, String> map = new HashMap<>();
        Matcher m = ATTRIBUTE.matcher(list);
        while (m.find()) {
            String v = m.group(2).trim();
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            map.put(m.group(1), v);
        }
        return map;
    }

    static String resolve(String base, String ref) {
        if (ref == null) return null;
        String r = ref.trim();
        if (r.startsWith("http://") || r.startsWith("https://")) return r;
        try {
            return URI.create(base).resolve(r.replace(" ", "%20")).toString();
        } catch (IllegalArgumentException e) {
            // Repli manuel si l'URL contient des caractères refusés par java.net.URI
            if (r.startsWith("//")) return base.substring(0, base.indexOf(':') + 1) + r;
            if (r.startsWith("/")) {
                int schemeEnd = base.indexOf("://");
                int pathStart = base.indexOf('/', schemeEnd + 3);
                return (pathStart < 0 ? base : base.substring(0, pathStart)) + r;
            }
            String noQuery = base.split("[?#]", 2)[0];
            return noQuery.substring(0, noQuery.lastIndexOf('/') + 1) + r;
        }
    }

    private static Variant toVariant(Map<String, String> a, String url) {
        Integer width = null;
        Integer height = null;
        String res = a.get("RESOLUTION");
        if (res != null && res.toLowerCase().contains("x")) {
            String[] parts = res.toLowerCase().split("x");
            width = (int) parseDouble(parts[0], 0);
            height = (int) parseDouble(parts[1], 0);
        }
        String avg = a.get("AVERAGE-BANDWIDTH");
        String fps = a.get("FRAME-RATE");
        return new Variant(url,
                (long) parseDouble(a.get("BANDWIDTH"), 0),
                avg == null ? null : (long) parseDouble(avg, 0),
                width, height,
                a.get("CODECS"),
                fps == null ? null : parseDouble(fps, 0),
                a.get("AUDIO"),
                a.get("SUBTITLES"));
    }

    private static String value(String line) {
        int colon = line.indexOf(':');
        return colon < 0 ? "" : line.substring(colon + 1).trim();
    }

    private static ByteRange parseRange(String v, long defaultOffset) {
        String[] parts = v.split("@");
        long length = Long.parseLong(parts[0].trim());
        long offset = parts.length > 1 ? Long.parseLong(parts[1].trim()) : defaultOffset;
        return new ByteRange(length, offset);
    }

    private static byte[] parseIv(String iv) {
        if (iv == null || iv.isBlank()) return null;
        String hex = iv.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
        if (hex.length() % 2 == 1) hex = "0" + hex;
        byte[] raw = HexFormat.of().parseHex(hex);
        byte[] out = new byte[16];
        int len = Math.min(16, raw.length);
        System.arraycopy(raw, raw.length - len, out, 16 - len, len);
        return out;
    }

    private static double parseDouble(String s, double fallback) {
        if (s == null) return fallback;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
