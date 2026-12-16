package com.videosniffer.download;

import java.util.Map;

/**
 * @param videoUrl    playlist média de la qualité choisie (si c'est une master, la meilleure qualité est prise),
 *                    ou URL du fichier vidéo si {@code type} vaut "DIRECT"
 * @param audioUrl    playlist de la piste audio séparée choisie, ou null si l'audio est intégré à la vidéo
 * @param subtitleUrl playlist des sous-titres choisis (enregistrés à côté de la vidéo en .vtt), ou null
 * @param container   "mp4" (défaut) ou "mkv"
 * @param type        "DIRECT" pour un fichier vidéo (MP4, WebM…), sinon HLS (défaut)
 */
public record DownloadRequest(
        String title,
        String pageUrl,
        String videoUrl,
        String audioUrl,
        String subtitleUrl,
        String subtitleLanguage,
        Map<String, String> headers,
        String container,
        String type
) {
    public boolean isDirect() {
        return "DIRECT".equalsIgnoreCase(type);
    }
}
