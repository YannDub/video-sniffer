package com.videosniffer.http;

import java.io.IOException;

public class HttpStatusException extends IOException {

    private final int status;
    private final String url;

    public HttpStatusException(int status, String url) {
        super("Le serveur distant a répondu HTTP " + status + " pour " + url);
        this.status = status;
        this.url = url;
    }

    public int status() {
        return status;
    }

    public String url() {
        return url;
    }

    public boolean isRetryable() {
        return status >= 500 || status == 429 || status == 408;
    }
}
