package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "storage.local")
public record LocalStorageProperties(String basePath) {
    public LocalStorageProperties {
        if (basePath == null || basePath.isBlank()) {
            basePath = "./target/kyc-storage";
        }
    }
}
