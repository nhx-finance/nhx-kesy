package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String name,
        String baseUrl,
        String supportEmail,
        String adminEmail,
        String domain
) {
    public AppProperties {
        if (name == null || name.isBlank()) name = "NHX KESY";
        if (baseUrl == null || baseUrl.isBlank()) baseUrl = "http://localhost:3000";
        if (supportEmail == null || supportEmail.isBlank()) supportEmail = "support@nhx.finance";
        if (adminEmail == null) adminEmail = "";
        if (domain == null || domain.isBlank()) domain = "localhost";
    }
}
