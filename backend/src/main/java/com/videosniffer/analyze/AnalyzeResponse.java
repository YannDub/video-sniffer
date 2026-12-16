package com.videosniffer.analyze;

import java.util.List;

/**
 * Résultat de l'analyse d'une URL.
 *
 * @param type           "MASTER" (playlist HLS à plusieurs qualités / pistes), "MEDIA" (playlist HLS à une seule
 *                       qualité) ou "DIRECT" (fichier vidéo téléchargeable tel quel : MP4, WebM…)
 * @param sizeBytes      taille du fichier (DIRECT uniquement), null si inconnue
 * @param contentType    type MIME annoncé par le serveur (DIRECT uniquement)
 * @param rangeSupported le serveur accepte les requêtes partielles : téléchargement en parallèle possible (DIRECT)
 */
public record AnalyzeResponse(
        String url,
        String type,
        Double durationSeconds,
        Integer segmentCount,
        String encryption,
        boolean drm,
        boolean live,
        boolean fmp4,
        List<VariantInfo> variants,
        List<TrackInfo> audioTracks,
        List<TrackInfo> subtitles,
        Long sizeBytes,
        String contentType,
        boolean rangeSupported
) {

    public record VariantInfo(String url, long bandwidth, Long averageBandwidth, Integer width, Integer height,
                              String codecs, Double frameRate, String audioGroup, String subtitlesGroup) {
    }

    /** @param url null si la piste est intégrée (muxée) dans le flux vidéo */
    public record TrackInfo(String url, String groupId, String language, String name, boolean defaultTrack,
                            String channels) {
    }
}
