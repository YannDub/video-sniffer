package com.videosniffer.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // Seules les extensions de navigateur peuvent appeler l'API (les pages web classiques sont bloquées par CORS).
        registry.addMapping("/api/**")
                .allowedOriginPatterns("chrome-extension://*")
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("*");
    }
}
