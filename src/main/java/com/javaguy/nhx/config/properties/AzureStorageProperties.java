package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "spring.cloud.azure.storage.blob")
public record AzureStorageProperties(String accountName, String accountKey, String containerName) {
    public AzureStorageProperties {
        if (accountName == null) accountName = "";
        if (accountKey == null) accountKey = "";
        if (containerName == null) containerName = "";
    }
}
