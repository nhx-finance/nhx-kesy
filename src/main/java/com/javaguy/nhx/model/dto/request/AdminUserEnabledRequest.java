package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.NotNull;

public record AdminUserEnabledRequest(
        @NotNull Boolean enabled
) {}
