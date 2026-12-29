package com.javaguy.nhx.model.enums;

import lombok.Getter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Set;
import java.util.stream.Collectors;

@Getter
public enum UserRole {
    INSTITUTIONAL_USER(Set.of("ROLE_INSTITUTIONAL_USER")),
    MINT_APPROVER(Set.of("ROLE_MINT_APPROVER")),
    MINT_EXECUTOR(Set.of("ROLE_MINT_EXECUTOR")),
    KYC_REVIEWER(Set.of("ROLE_KYC_REVIEWER")),
    ADMIN(Set.of("ROLE_ADMIN"));

    private final Set<String> permissions;

    UserRole(Set<String> permissions) {
        this.permissions = permissions;
    }

    public Set<GrantedAuthority> getAuthorities() {
        return permissions.stream()
                .map(SimpleGrantedAuthority::new)
                .collect(Collectors.toSet());
    }
}
