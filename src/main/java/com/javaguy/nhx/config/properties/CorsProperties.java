package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(List<String> allowedOrigins) {
    public CorsProperties {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            allowedOrigins = List.of("https://www.nhx.finance", "https://nhx.finance", "https://admin.nhx.finance");
        } else {
            allowedOrigins = List.copyOf(allowedOrigins);
        }
    }
}
