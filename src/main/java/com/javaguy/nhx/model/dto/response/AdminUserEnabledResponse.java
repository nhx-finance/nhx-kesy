package com.javaguy.nhx.model.dto.response;

import java.util.UUID;

public record AdminUserEnabledResponse(
        UUID userId,
        boolean enabled
) {}
