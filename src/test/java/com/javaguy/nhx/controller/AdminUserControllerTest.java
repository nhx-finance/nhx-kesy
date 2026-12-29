package com.javaguy.nhx.controller;

import com.javaguy.nhx.config.TestSecurityConfig;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.model.dto.request.AdminUserEnabledRequest;
import com.javaguy.nhx.service.auth.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminUserController.class)
@Import({TestSecurityConfig.class, AdminUserControllerTest.Config.class})
class AdminUserControllerTest {

    @TestConfiguration
    static class Config {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        ProblemDetailWriter problemDetailWriter(ObjectMapper mapper, Clock clock) {
            return new ProblemDetailWriter(mapper, clock);
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoBean
    private AuthService authService;
    @MockitoBean
    private com.javaguy.nhx.security.JwtTokenProvider jwtTokenProvider;
    @MockitoBean
    private com.javaguy.nhx.security.CustomUserDetailsService customUserDetailsService;
    @MockitoBean
    private com.javaguy.nhx.repository.RevokedAccessTokenRepository revokedAccessTokenRepository;

    @Test
    @WithMockUser(roles = "ADMIN")
    void adminCanDisableUser() throws Exception {
        UUID userId = UUID.randomUUID();
        mockMvc.perform(patch("/api/admin/users/{userId}/enabled", userId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdminUserEnabledRequest(false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.enabled").value(false));

        verify(authService).setUserEnabled(userId, false);
    }

    @Test
    @WithMockUser(roles = "MINT_APPROVER")
    void nonAdminRoleIsForbiddenByMethodSecurity() throws Exception {
        mockMvc.perform(patch("/api/admin/users/{userId}/enabled", UUID.randomUUID())
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdminUserEnabledRequest(false))))
                .andExpect(status().isForbidden());

        verify(authService, never()).setUserEnabled(any(), anyBoolean());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void nullEnabledFailsValidation() throws Exception {
        mockMvc.perform(patch("/api/admin/users/{userId}/enabled", UUID.randomUUID())
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AdminUserEnabledRequest(null))))
                .andExpect(status().isBadRequest());

        verify(authService, never()).setUserEnabled(any(), anyBoolean());
    }
}
