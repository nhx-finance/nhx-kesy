package com.javaguy.nhx.controller;

import tools.jackson.databind.ObjectMapper;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.model.dto.request.UpdateKycStatusRequest;
import com.javaguy.nhx.model.dto.response.DownloadUrlResponse;
import com.javaguy.nhx.model.dto.response.KycCaseAdminResponse;
import com.javaguy.nhx.model.dto.response.KycReviewResponse;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.kyc.KycFileService;
import com.javaguy.nhx.service.kyc.KycReviewService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(AdminKycController.class)
@Import({AdminKycControllerTest.AdminKycSecurityTestConfig.class, ProblemDetailWriter.class})
class AdminKycControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @TestConfiguration
    @EnableWebSecurity
    @EnableMethodSecurity
    static class AdminKycSecurityTestConfig {
        @Bean
        java.time.Clock testClock() {
            return java.time.Clock.systemUTC();
        }

        @Bean
        SecurityFilterChain adminKycTestChain(HttpSecurity http) throws Exception {
            http
                    .csrf(csrf -> csrf.disable())
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(a -> a
                            .requestMatchers("/api/admin/**").hasAnyRole(
                                    "ADMIN", "KYC_REVIEWER", "MINT_APPROVER", "MINT_EXECUTOR")
                            .anyRequest().authenticated())
                    .exceptionHandling(e -> e
                            .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
            return http.build();
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private KycReviewService kycReviewService;
    @MockitoBean
    private KycFileService kycFileService;
    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;
    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;

    private final UUID targetId = UUID.randomUUID();
    private final UUID reviewerId = UUID.randomUUID();
    private UserPrincipal adminPrincipal;
    private UserPrincipal reviewerPrincipal;

    @BeforeEach
    void setUp() {
        adminPrincipal = new UserPrincipal(reviewerId, "admin@example.com", "pw",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        reviewerPrincipal = new UserPrincipal(reviewerId, "reviewer@example.com", "pw",
                List.of(new SimpleGrantedAuthority("ROLE_KYC_REVIEWER")));
    }

    private RequestPostProcessor principal(UserPrincipal principal) {
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .authentication(new UsernamePasswordAuthenticationToken(
                        principal, principal.getPassword(), principal.getAuthorities()));
    }

    @Test
    void listCases_AdminAndKycReviewerAllowed_ReturnsMaskedSafeFields() throws Exception {
        KycCaseAdminResponse item = KycCaseAdminResponse.builder()
                .caseId(UUID.randomUUID())
                .currentSubmissionId(targetId)
                .userId(UUID.randomUUID())
                .fullName("Jane Applicant")
                .documentType("NATIONAL_ID")
                .documentNumberMasked("****7654")
                .status(KycStatus.SUBMITTED)
                .submissionStatus(KycStatus.SUBMITTED)
                .version(4L)
                .submittedAt(Instant.parse("2026-06-15T11:00:00Z"))
                .build();
        when(kycReviewService.listCases(eq(KycStatus.SUBMITTED), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(item)));

        for (UserPrincipal p : List.of(adminPrincipal, reviewerPrincipal)) {
            mockMvc.perform(get("/api/admin/kyc").param("status", "SUBMITTED").with(principal(p)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content[0].caseId").value(item.caseId().toString()))
                    .andExpect(jsonPath("$.content[0].documentNumberMasked").value("****7654"))
                    .andExpect(jsonPath("$.content[0].version").value(4))
                    .andExpect(jsonPath("$.content[0].documentNumber").doesNotExist())
                    .andExpect(jsonPath("$.content[0].dob").doesNotExist())
                    .andExpect(jsonPath("$.content[0].documentFrontPath").doesNotExist());
        }
        verify(kycReviewService, times(2)).listCases(KycStatus.SUBMITTED, 0, 20);
    }

    @Test
    void listCases_InvalidPaginationOrStatus_Returns400ProblemJson() throws Exception {
        mockMvc.perform(get("/api/admin/kyc").param("size", "500").with(principal(adminPrincipal)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/admin/kyc").param("size", "0").with(principal(adminPrincipal)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/admin/kyc").param("page", "-1").with(principal(adminPrincipal)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/admin/kyc").param("status", "BOGUS").with(principal(adminPrincipal)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void decision_HappyPathUsesReviewerPrincipalIdAndReturns200() throws Exception {
        Instant reviewedAt = Instant.parse("2026-06-15T12:00:00Z");
        when(kycReviewService.reviewDecision(eq(targetId), any(UpdateKycStatusRequest.class), eq(reviewerId)))
                .thenReturn(new KycReviewResponse(UUID.randomUUID(), targetId, KycStatus.VERIFIED, 4L, reviewedAt));

        UpdateKycStatusRequest request = new UpdateKycStatusRequest();
        request.setStatus(KycStatus.VERIFIED);
        request.setExpectedVersion(3L);

        mockMvc.perform(patch("/api/admin/kyc/{kycId}/status", targetId)
                        .with(principal(reviewerPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.version").value(4));

        verify(kycReviewService).reviewDecision(eq(targetId), any(UpdateKycStatusRequest.class), eq(reviewerId));
    }

    @Test
    void decision_StaleExpectedVersionReturns409ProblemDetailWithCodeAndTraceId() throws Exception {
        when(kycReviewService.reviewDecision(any(), any(), any()))
                .thenThrow(new ConflictException("KYC case version is stale; reload and retry"));

        UpdateKycStatusRequest request = new UpdateKycStatusRequest();
        request.setStatus(KycStatus.VERIFIED);
        request.setExpectedVersion(1L);

        mockMvc.perform(patch("/api/admin/kyc/{kycId}/status", targetId)
                        .with(principal(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").exists())
                .andExpect(jsonPath("$.traceId").exists())
                .andExpect(header().exists("X-Trace-Id"));
    }

    @Test
    void decision_MissingStatusOrBlankReasonValidationHandledAs400() throws Exception {
        mockMvc.perform(patch("/api/admin/kyc/{kycId}/status", targetId)
                        .with(principal(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.REJECTED);
        when(kycReviewService.reviewDecision(any(), any(), any()))
                .thenThrow(new BadRequestException("rejectionReason is required for rejection or resubmission decisions"));

        mockMvc.perform(patch("/api/admin/kyc/{kycId}/status", targetId)
                        .with(principal(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void authorization_MintApproverBlockedByMethodSecurityAndAnonymous401() throws Exception {
        UserPrincipal mintApprover = new UserPrincipal(UUID.randomUUID(), "ma@example.com", "pw",
                List.of(new SimpleGrantedAuthority("ROLE_MINT_APPROVER")));

        mockMvc.perform(get("/api/admin/kyc").with(principal(mintApprover)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/kyc"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void downloadContentAndDownloadUrlEndpointsWorkForReviewers() throws Exception {
        byte[] bytes = "doc-bytes".getBytes(StandardCharsets.UTF_8);
        when(kycFileService.openForAdmin(eq(targetId), eq("front"), eq(reviewerId)))
                .thenReturn(new StorageObjectContent(new ByteArrayInputStream(bytes), "application/pdf", bytes.length));

        mockMvc.perform(get("/api/admin/kyc/files/{id}/content", targetId).with(principal(reviewerPrincipal)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(bytes));

        when(kycFileService.createAdminDownloadUrl(targetId, "front", reviewerId))
                .thenReturn(new DownloadUrlResponse("/api/admin/kyc/files/" + targetId + "/content?side=front",
                        null, false));

        mockMvc.perform(post("/api/admin/kyc/files/{id}/download-url", targetId)
                        .with(principal(reviewerPrincipal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalUrl").value(false))
                .andExpect(jsonPath("$.url").value("/api/admin/kyc/files/" + targetId + "/content?side=front"));
    }
}
