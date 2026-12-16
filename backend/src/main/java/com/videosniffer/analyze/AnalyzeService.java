package com.videosniffer.analyze;

import com.videosniffer.analyze.AnalyzeResponse.TrackInfo;
import com.videosniffer.analyze.AnalyzeResponse.VariantInfo;
import com.videosniffer.download.FfmpegService;
import com.videosniffer.download.FfmpegService.MediaInfo;
import com.videosniffer.hls.HlsException;
import com.videosniffer.hls.Hls.MasterPlaylist;
import com.videosniffer.hls.Hls.MediaPlaylist;
import com.videosniffer.hls.Hls.Rendition;
import com.videosniffer.hls.Hls.Variant;
import com.videosniffer.hls.HlsParser;
import com.videosniffer.http.HttpFetcher;
import com.videosniffer.http.MediaProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Service
public class AnalyzeService {

    private static final Logger log = LoggerFactory.getLogger(AnalyzeService.class);

    private final HttpFetcher http;
    private final HlsParser parser;
    private final FfmpegService ffmpeg;

    public AnalyzeService(HttpFetcher http, HlsParser parser, FfmpegService ffmpeg) {
        this.http = http;
        this.parser = parser;
        this.ffmpeg = ffmpeg;
    }

    public AnalyzeResponse analyze(String url, Map<String, String> headers) throws IOException {
        validateUrl(url);

        // On regarde d'abord les premiers octets : une vidéo directe peut peser plusieurs Go,
        // il ne faut surtout pas la télécharger en entier pour découvrir que ce n'est pas une playlist.
        MediaProbe probe = null;
        try {
            probe = http.probe(url, headers);
        } catch (IOException e) {
            // Certains serveurs refusent les requêtes partielles : la lecture classique dira si l'erreur est réelle.
            log.debug("Sonde impossible, on tente la lecture d'une playlist : {}", e.getMessage());
        }
        if (probe != null && !probe.isPlaylist()) {
            if (probe.isDirectMedia()) return analyzeDirect(probe, headers);
            throw new HlsException("La ressource n'est ni une playlist M3U8 ni un fichier vidéo ("
                    + (probe.contentType() == null ? "type inconnu" : probe.contentType()) + ") : " + url);
        }
        return analyzePlaylist(url, headers);
    }

    private AnalyzeResponse analyzeDirect(MediaProbe probe, Map<String, String> headers) {
        MediaInfo info = ffmpeg.probe(probe.url(), headers).orElse(null);
        List<TrackInfo> audio = new ArrayList<>();
        VariantInfo variant;
        if (info == null) {
            variant = new VariantInfo(probe.url(), 0, null, null, null, null, null, null, null);
        } else {
            String codecs = info.videoCodec();
            for (FfmpegService.AudioStream a : info.audio()) {
                codecs = codecs == null ? a.codec() : codecs + "," + a.codec();
                audio.add(new TrackInfo(null, null, a.language(), null, audio.isEmpty(), a.channels()));
            }
            long bandwidth = info.bitrate() != null ? info.bitrate()
                    : probe.totalSize() != null && info.durationSeconds() != null && info.durationSeconds() > 0
                    ? (long) (probe.totalSize() * 8 / info.durationSeconds()) : 0;
            variant = new VariantInfo(probe.url(), bandwidth, null, info.width(), info.height(), codecs,
                    info.frameRate(), null, null);
        }
        return new AnalyzeResponse(probe.url(), "DIRECT", info == null ? null : info.durationSeconds(), null,
                null, false, false, false, List.of(variant), audio, List.of(),
                probe.totalSize(), probe.contentType(), probe.rangeSupported());
    }

    private AnalyzeResponse analyzePlaylist(String url, Map<String, String> headers) throws IOException {
        String content = http.getText(url, headers);
        parser.ensurePlaylist(content, url);

        if (!parser.isMaster(content)) {
            MediaPlaylist media = parser.parseMedia(content, url);
            VariantInfo single = new VariantInfo(url, 0, null, null, null, null, null, null, null);
            return new AnalyzeResponse(url, "MEDIA", media.totalDuration(), media.segments().size(),
                    media.encryptionLabel(), media.isDrm(), !media.endList(), media.isFmp4(),
                    List.of(single), List.of(), List.of(), null, null, false);
        }

        MasterPlaylist master = parser.parseMaster(content, url);
        List<VariantInfo> variants = master.variants().stream()
                .sorted(Comparator.comparingLong(Variant::bandwidth).reversed())
                .map(v -> new VariantInfo(v.url(), v.bandwidth(), v.averageBandwidth(), v.width(), v.height(),
                        v.codecs(), v.frameRate(), v.audioGroup(), v.subtitlesGroup()))
                .toList();
        List<TrackInfo> audio = tracks(master, "AUDIO");
        List<TrackInfo> subtitles = tracks(master, "SUBTITLES").stream().filter(t -> t.url() != null).toList();

        // On lit la meilleure qualité pour connaître la durée, le nombre de segments et le chiffrement.
        Double duration = null;
        Integer segmentCount = null;
        String encryption = null;
        boolean drm = false;
        boolean live = false;
        boolean fmp4 = false;
        if (!variants.isEmpty()) {
            try {
                String mediaContent = http.getText(variants.getFirst().url(), headers);
                MediaPlaylist media = parser.parseMedia(mediaContent, variants.getFirst().url());
                duration = media.totalDuration();
                segmentCount = media.segments().size();
                encryption = media.encryptionLabel();
                drm = media.isDrm();
                live = !media.endList();
                fmp4 = media.isFmp4();
            } catch (Exception e) {
                log.warn("Impossible de lire la playlist de la meilleure qualité : {}", e.getMessage());
            }
        }

        return new AnalyzeResponse(url, "MASTER", duration, segmentCount, encryption, drm, live, fmp4,
                variants, audio, subtitles, null, null, false);
    }

    private static List<TrackInfo> tracks(MasterPlaylist master, String type) {
        return master.renditions().stream()
                .filter(r -> type.equalsIgnoreCase(r.type()))
                .map(AnalyzeService::toTrack)
                .toList();
    }

    private static TrackInfo toTrack(Rendition r) {
        return new TrackInfo(r.uri(), r.groupId(), r.language(), r.name(), r.defaultTrack(), r.channels());
    }

    public static void validateUrl(String url) {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            throw new IllegalArgumentException("URL http(s) attendue : " + url);
        }
    }
}
