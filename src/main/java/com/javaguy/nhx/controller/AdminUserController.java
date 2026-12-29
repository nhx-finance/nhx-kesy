package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.AdminUserEnabledRequest;
import com.javaguy.nhx.model.dto.response.AdminUserEnabledResponse;
import com.javaguy.nhx.service.auth.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final AuthService authService;

    @PatchMapping("/{userId}/enabled")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AdminUserEnabledResponse> updateEnabled(
            @PathVariable UUID userId,
            @Valid @RequestBody AdminUserEnabledRequest request) {
        boolean enabled = Boolean.TRUE.equals(request.enabled());
        authService.setUserEnabled(userId, enabled);
        return ResponseEntity.ok(new AdminUserEnabledResponse(userId, enabled));
    }
}
