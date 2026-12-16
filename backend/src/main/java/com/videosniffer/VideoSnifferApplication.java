package com.videosniffer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class VideoSnifferApplication {

    public static void main(String[] args) {
        SpringApplication.run(VideoSnifferApplication.class, args);
    }
}
