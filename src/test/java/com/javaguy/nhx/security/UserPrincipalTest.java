package com.javaguy.nhx.security;

import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class UserPrincipalTest {

    @Test
    void fourArgConstructorDefaultsEnabledAndZeroVersion() {
        UserPrincipal principal = new UserPrincipal(UUID.randomUUID(), "a@b.c", "pw",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        assertThat(principal.isEnabled()).isTrue();
        assertThat(principal.getTokenVersion()).isZero();
    }

    @Test
    void createReflectsUserEnabledAndTokenVersion() {
        User user = User.builder()
                .id(UUID.randomUUID())
                .email("a@b.c")
                .passwordHash("hash")
                .role(UserRole.ADMIN)
                .enabled(false)
                .tokenVersion(7L)
                .build();

        UserPrincipal disabled = UserPrincipal.create(user);
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.getTokenVersion()).isEqualTo(7L);
        assertThat(disabled.getAuthorities()).extracting("authority").contains("ROLE_ADMIN");

        user.setEnabled(true);
        UserPrincipal enabled = UserPrincipal.create(user);
        assertThat(enabled.isEnabled()).isTrue();
        assertThat(enabled.getUsername()).isEqualTo("a@b.c");
        assertThat(enabled.getPassword()).isEqualTo("hash");
    }

    @Test
    void sixArgConstructorAndSettersWork() {
        UUID id = UUID.randomUUID();
        UserPrincipal principal = new UserPrincipal(id, "a@b.c", "pw", List.of(), true, 2L);
        assertThat(principal.getId()).isEqualTo(id);

        UUID otherId = UUID.randomUUID();
        principal.setId(otherId);
        principal.setEnabled(false);
        assertThat(principal.getId()).isEqualTo(otherId);
        assertThat(principal.isEnabled()).isFalse();
    }
}
