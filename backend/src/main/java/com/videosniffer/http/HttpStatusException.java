package com.videosniffer.http;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

public class HttpStatusException extends IOException {

    private final int status;
    private final String url;
    private final Duration retryAfter;

    public HttpStatusException(int status, String url) {
        this(status, url, null);
    }

    public HttpStatusException(int status, String url, Duration retryAfter) {
        super(message(status, url));
        this.status = status;
        this.url = url;
        this.retryAfter = retryAfter;
    }

    static HttpStatusException of(HttpResponse<?> response, String url) {
        Duration retryAfter = parseRetryAfter(response.headers().firstValue("retry-after").orElse(null), Instant.now());
        return new HttpStatusException(response.statusCode(), url, retryAfter);
    }

    private static String message(int status, String url) {
        if (status == 429) {
            return "Le serveur distant limite le nombre de requêtes (HTTP 429) et a continué de refuser après "
                    + "plusieurs pauses. Réessayez plus tard ou baissez app.parallel-segments. URL : " + url;
        }
        return "Le serveur distant a répondu HTTP " + status + " pour " + url;
    }

    /** {@code Retry-After} : un nombre de secondes ou une date HTTP ; null si absent ou illisible. */
    static Duration parseRetryAfter(String value, Instant now) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(v)));
        } catch (NumberFormatException ignored) {
            // pas un nombre : on essaie le format date
        }
        try {
            Instant date = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration d = Duration.between(now, date);
            return d.isNegative() ? Duration.ZERO : d;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public int status() {
        return status;
    }

    public String url() {
        return url;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    /** Le serveur demande de ralentir : 429, ou 503 accompagné d'un {@code Retry-After}. */
    public boolean isRateLimited() {
        return status == 429 || (status == 503 && retryAfter != null);
    }

    public boolean isRetryable() {
        return status >= 500 || status == 429 || status == 408;
    }
}
