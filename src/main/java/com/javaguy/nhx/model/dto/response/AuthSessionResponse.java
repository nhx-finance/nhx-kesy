package com.javaguy.nhx.model.dto.response;

import lombok.Builder;

import java.util.UUID;

@Builder
public record AuthSessionResponse(
        UUID userId,
        Long expiresIn,
        String role,
        String tokenType
) {
    public AuthSessionResponse {
        if (tokenType == null) {
            tokenType = "Cookie";
        }
    }

    public static AuthSessionResponse from(AuthResponse authResponse) {
        return AuthSessionResponse.builder()
                .userId(authResponse.getUserId())
                .expiresIn(authResponse.getExpiresIn())
                .role(authResponse.getRole())
                .tokenType("Cookie")
                .build();
    }
}
