package com.videosniffer.download;

import com.videosniffer.config.AppProperties;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class FfmpegService {

    private static final Logger log = LoggerFactory.getLogger(FfmpegService.class);

    private final AppProperties props;
    /** Exécutable effectivement utilisé (mis en cache une fois trouvé). */
    private volatile String executable;

    public FfmpegService(AppProperties props) {
        this.props = props;
    }

    /** Première ligne de "ffmpeg -version", ou vide si ffmpeg est introuvable. */
    public Optional<String> version() {
        String exe = executable;
        if (exe != null) {
            Optional<String> v = versionOf(exe);
            if (v.isPresent()) return v;
            executable = null;
        }
        for (String candidate : candidates()) {
            Optional<String> v = versionOf(candidate);
            if (v.isPresent()) {
                if (!candidate.equals(props.ffmpegPath())) log.info("ffmpeg trouvé : {}", candidate);
                executable = candidate;
                return v;
            }
        }
        return Optional.empty();
    }

    /** Chemin configuré, puis emplacements d'installation courants (utile si le PATH du processus est périmé). */
    private List<String> candidates() {
        List<String> list = new ArrayList<>();
        list.add(props.ffmpegPath());
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        String exe = windows ? "ffmpeg.exe" : "ffmpeg";
        String home = System.getProperty("user.home");
        List<Path> dirs = new ArrayList<>();
        if (windows) {
            String localAppData = Optional.ofNullable(System.getenv("LOCALAPPDATA"))
                    .orElse(home + "\\AppData\\Local");
            Path winget = Path.of(localAppData, "Microsoft", "WinGet");
            dirs.add(winget.resolve("Links"));
            // winget : ...\WinGet\Packages\Gyan.FFmpeg_xxx\ffmpeg-x.y-full_build\bin\ffmpeg.exe
            try (Stream<Path> found = Files.exists(winget.resolve("Packages"))
                    ? Files.find(winget.resolve("Packages"), 4,
                    (p, a) -> p.getFileName().toString().equalsIgnoreCase(exe))
                    : Stream.empty()) {
                found.map(Path::getParent).forEach(dirs::add);
            } catch (IOException ignored) {
                // dossier illisible
            }
            dirs.add(Path.of("C:\\ffmpeg\\bin"));
            dirs.add(Path.of("C:\\Program Files\\ffmpeg\\bin"));
            dirs.add(Path.of("C:\\ProgramData\\chocolatey\\bin"));
            dirs.add(Path.of(home, "scoop", "shims"));
        } else {
            dirs.add(Path.of("/opt/homebrew/bin"));
            dirs.add(Path.of("/usr/local/bin"));
            dirs.add(Path.of("/usr/bin"));
        }
        for (Path dir : dirs) {
            Path p = dir.resolve(exe);
            if (Files.isRegularFile(p)) list.add(p.toString());
        }
        return list;
    }

    private String executable() {
        if (executable == null) version();
        return executable != null ? executable : props.ffmpegPath();
    }

    private static Optional<String> versionOf(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-hide_banner", "-version")
                    .redirectErrorStream(true).start();
            String first;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                first = r.readLine();
                while (r.readLine() != null) {
                    // vider la sortie
                }
            }
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return Optional.empty();
            }
            return p.exitValue() == 0 ? Optional.ofNullable(first) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /** Informations lues par ffmpeg dans l'en-tête d'un fichier vidéo. */
    public record MediaInfo(Double durationSeconds, Integer width, Integer height, String videoCodec,
                            Double frameRate, Long bitrate, List<AudioStream> audio) {
    }

    public record AudioStream(String language, String codec, String channels) {
    }

    private static final Pattern DURATION = Pattern.compile("Duration: (\\d+):(\\d{2}):(\\d{2}(?:\\.\\d+)?)");
    private static final Pattern BITRATE = Pattern.compile("Duration: .*bitrate: (\\d+) kb/s");
    private static final Pattern VIDEO = Pattern.compile("Stream #\\d+:\\d+.*?: Video: (\\w+).*?, (\\d{2,5})x(\\d{2,5})");
    private static final Pattern FPS = Pattern.compile("([\\d.]+) fps");
    private static final Pattern AUDIO = Pattern.compile(
            "Stream #\\d+:\\d+(?:\\[\\w+])?(?:\\((\\w+)\\))?: Audio: (\\w+)[^,]*, \\d+ Hz, ([^,]+)");

    /**
     * Lit l'en-tête d'un fichier distant avec {@code ffmpeg -i} (ffmpeg ne télécharge que ce qui est nécessaire :
     * le début du fichier, et l'index moov s'il est à la fin). Best-effort : vide en cas d'échec.
     */
    public Optional<MediaInfo> probe(String url, Map<String, String> headers) {
        List<String> cmd = new ArrayList<>(List.of(executable(), "-hide_banner", "-nostdin"));
        StringBuilder extra = new StringBuilder();
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (value == null || value.isBlank()) return;
                String n = name.toLowerCase(Locale.ROOT);
                if (n.equals("user-agent")) {
                    cmd.addAll(List.of("-user_agent", value));
                } else if (List.of("referer", "origin", "cookie", "authorization").contains(n)) {
                    extra.append(name).append(": ").append(value).append("\r\n");
                }
            });
        }
        if (!extra.isEmpty()) cmd.addAll(List.of("-headers", extra.toString()));
        cmd.addAll(List.of("-i", url));

        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = p.getInputStream()) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("ffmpeg -i trop long, analyse abandonnée : {}", url);
                return Optional.empty();
            }
            // Sans fichier de sortie, ffmpeg termine toujours en erreur : seul le texte affiché compte.
            return parseInfo(output.get(5, TimeUnit.SECONDS));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Analyse ffmpeg impossible : {}", e.getMessage());
            return Optional.empty();
        }
    }

    static Optional<MediaInfo> parseInfo(String text) {
        Matcher d = DURATION.matcher(text);
        Matcher v = VIDEO.matcher(text);
        boolean hasDuration = d.find();
        boolean hasVideo = v.find();
        if (!hasDuration && !hasVideo) return Optional.empty();

        Double duration = hasDuration ? Integer.parseInt(d.group(1)) * 3600 + Integer.parseInt(d.group(2)) * 60
                + Double.parseDouble(d.group(3)) : null;
        Matcher b = BITRATE.matcher(text);
        Long bitrate = b.find() ? Long.parseLong(b.group(1)) * 1000 : null;
        Double fps = null;
        if (hasVideo) {
            int lineEnd = text.indexOf('\n', v.start());
            Matcher f = FPS.matcher(text.substring(v.start(), lineEnd < 0 ? text.length() : lineEnd));
            if (f.find()) fps = Double.parseDouble(f.group(1));
        }
        List<AudioStream> audio = new ArrayList<>();
        Matcher a = AUDIO.matcher(text);
        while (a.find()) {
            String lang = a.group(1);
            if (lang != null && (lang.equals("und") || lang.matches("0x\\w+"))) lang = null;
            audio.add(new AudioStream(lang, a.group(2), a.group(3).trim()));
        }
        return Optional.of(new MediaInfo(duration,
                hasVideo ? Integer.parseInt(v.group(2)) : null,
                hasVideo ? Integer.parseInt(v.group(3)) : null,
                hasVideo ? v.group(1) : null, fps, bitrate, audio));
    }

    /**
     * Remuxe (sans ré-encodage) la piste vidéo et, si fournie, la piste audio séparée dans le conteneur final.
     */
    public void merge(Path video, Path audio, Path output, Path logFile) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of(executable(), "-hide_banner", "-y", "-loglevel", "error",
                "-i", video.toString()));
        if (audio != null) {
            cmd.addAll(List.of("-i", audio.toString(), "-map", "0:v:0", "-map", "1:a:0"));
        } else {
            cmd.addAll(List.of("-map", "0:v?", "-map", "0:a?"));
        }
        cmd.addAll(List.of("-c", "copy"));
        if (output.toString().toLowerCase().endsWith(".mp4")) {
            cmd.addAll(List.of("-movflags", "+faststart"));
        }
        cmd.add(output.toString());

        Process process;
        try {
            process = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(logFile.toFile())
                    .start();
        } catch (IOException e) {
            throw new IOException("ffmpeg introuvable (" + props.ffmpegPath()
                    + "). Installez-le ou renseignez app.ffmpeg-path dans application.yml", e);
        }

        try {
            int code = process.waitFor();
            if (code != 0) {
                String logText = Files.exists(logFile) ? Files.readString(logFile, StandardCharsets.UTF_8).trim() : "";
                if (logText.length() > 800) logText = "…" + logText.substring(logText.length() - 800);
                throw new IOException("ffmpeg a échoué (code " + code + ") : " + logText);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw e;
        }
    }
}
