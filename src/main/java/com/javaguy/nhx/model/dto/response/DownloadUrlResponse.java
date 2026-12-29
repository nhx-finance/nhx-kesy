package com.javaguy.nhx.model.dto.response;

import lombok.Builder;

import java.time.Instant;

@Builder
public record DownloadUrlResponse(
        String url,
        Instant expiresAt,
        boolean externalUrl
) {
}
