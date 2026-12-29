package com.javaguy.nhx.config;

import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtAuthenticationFilter;
import com.javaguy.nhx.security.JwtTokenProvider;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = SecurityConfigTest.SampleController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, SecurityConfigTest.SampleController.class,
        SecurityConfigTest.BeansConfig.class})
class SecurityConfigTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SecurityFilterChain securityFilterChain;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;
    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;
    @MockitoBean
    private RevokedAccessTokenRepository revokedAccessTokenRepository;

    @TestConfiguration
    static class BeansConfig {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        ProblemDetailWriter problemDetailWriter(ObjectMapper objectMapper, Clock clock) {
            return new ProblemDetailWriter(objectMapper, clock);
        }

        @Bean
        com.javaguy.nhx.config.properties.CorsProperties corsProperties() {
            return new com.javaguy.nhx.config.properties.CorsProperties(
                    java.util.List.of("http://localhost:3000"));
        }
    }

    @RestController
    static class SampleController {
        @GetMapping("/actuator/health")
        public String health() {
            return "UP";
        }

        @GetMapping("/actuator/metrics")
        public String metrics() {
            return "metrics";
        }

        @GetMapping("/api/admin/ping")
        public String adminPing() {
            return "pong";
        }

        @PostMapping("/api/auth/refresh")
        public String refresh() {
            return "refreshed";
        }

        @PostMapping("/api/auth/login")
        public String login() {
            return "logged-in";
        }
    }

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Test
    void securityFilterChainBuildsAndPasswordEncoderWorks() {
        assertThat(securityFilterChain).isNotNull();
        assertThat(passwordEncoder.matches("pw", passwordEncoder.encode("pw"))).isTrue();
    }

    @Test
    void actuatorHealthIsPublicAndMetricsRequireAdmin() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());

        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void adminEndpointIsProtectedByRoleHierarchyConfiguration() throws Exception {
        mockMvc.perform(get("/api/admin/ping"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/ping")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user("u").roles("INSTITUTIONAL_USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/admin/ping")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user("u").roles("MINT_APPROVER")))
                .andExpect(status().isOk());
    }

    @Test
    void csrfProtectsRefreshAndLogoutButIgnoresLoginAndReturnsCsrfProblemCode() throws Exception {
        mockMvc.perform(post("/api/auth/refresh"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CSRF_TOKEN_INVALID"));

        mockMvc.perform(post("/api/auth/login")).andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-token-value"))
                        .header("X-XSRF-TOKEN", "csrf-token-value"))
                .andExpect(status().isOk());
    }
}
