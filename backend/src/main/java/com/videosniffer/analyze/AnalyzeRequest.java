package com.videosniffer.analyze;

import java.util.Map;

public record AnalyzeRequest(String url, Map<String, String> headers) {
}
