package com.videosniffer.http;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Premiers octets d'une ressource, lus avec {@code Range: bytes=0-N} sans télécharger le reste :
 * permet de distinguer une playlist M3U8 d'un fichier vidéo direct (MP4, WebM…) de plusieurs Go.
 *
 * @param totalSize      taille totale du fichier (Content-Range ou Content-Length), null si inconnue
 * @param rangeSupported true si le serveur a répondu 206 à la requête partielle
 */
public record MediaProbe(String url, int status, String contentType, Long totalSize, boolean rangeSupported,
                         byte[] head) {

    private static final Pattern CONTENT_RANGE_TOTAL = Pattern.compile("bytes\\s+\\d+-\\d+/(\\d+)",
            Pattern.CASE_INSENSITIVE);

    /** Taille totale indiquée par un en-tête {@code Content-Range: bytes 0-15/3844139805}. */
    public static Long totalFromContentRange(String contentRange) {
        if (contentRange == null) return null;
        Matcher m = CONTENT_RANGE_TOTAL.matcher(contentRange.trim());
        return m.matches() ? Long.parseLong(m.group(1)) : null;
    }

    public boolean isPlaylist() {
        String text = new String(head, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) text = text.substring(1);
        return text.stripLeading().startsWith("#EXTM3U")
                || (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("mpegurl"));
    }

    /** Fichier audio/vidéo lisible tel quel (et pas un segment HLS ni une page HTML). */
    public boolean isDirectMedia() {
        if (isPlaylist()) return false;
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.startsWith("text/") || ct.contains("html") || ct.contains("json")) return false;
        return ct.startsWith("video/") || ct.startsWith("audio/") || looksLikeMediaContainer(head);
    }

    /** Reconnaît les signatures MP4/MOV (ftyp), Matroska/WebM (EBML), FLV et AVI. */
    public static boolean looksLikeMediaContainer(byte[] b) {
        if (b == null || b.length < 4) return false;
        if (b.length >= 8 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return true;
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) return true;
        if (b[0] == 'F' && b[1] == 'L' && b[2] == 'V') return true;
        return b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'A' && b[9] == 'V' && b[10] == 'I';
    }

    /** Extension à donner au fichier brut, d'après l'URL puis le type MIME. */
    public String extension() {
        String path = url.replaceFirst("[?#].*$", "").toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("\\.(mp4|m4v|mov|webm|mkv|flv|avi|m4a|mp3)$").matcher(path);
        if (m.find()) return m.group(1);
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("webm")) return "webm";
        if (ct.contains("matroska")) return "mkv";
        if (ct.contains("quicktime")) return "mov";
        return "mp4";
    }
}
