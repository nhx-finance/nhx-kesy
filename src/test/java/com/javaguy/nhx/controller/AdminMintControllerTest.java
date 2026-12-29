package com.javaguy.nhx.controller;

import com.javaguy.nhx.config.TestSecurityConfig;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.model.dto.request.ApproveMintRequest;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.dto.request.ReconcileMintRequest;
import com.javaguy.nhx.model.dto.request.RejectMintRequest;
import com.javaguy.nhx.model.dto.response.MintAdminResponse;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.mint.MintExecutionService;
import com.javaguy.nhx.service.mint.MintWorkflowService;
import com.javaguy.nhx.service.mint.PaymentConfirmationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(controllers = AdminMintController.class, excludeFilters = {
        @org.springframework.context.annotation.ComponentScan.Filter(
                type = org.springframework.context.annotation.FilterType.ASSIGNABLE_TYPE,
                classes = {com.javaguy.nhx.config.SecurityConfig.class,
                        com.javaguy.nhx.security.JwtAuthenticationFilter.class})
})
@Import(AdminMintControllerTest.MethodSecurityTestConfig.class)
class AdminMintControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @org.springframework.boot.test.context.TestConfiguration
    @org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
    @org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
    static class MethodSecurityTestConfig {
        @org.springframework.context.annotation.Bean
        org.springframework.security.web.SecurityFilterChain permitAllTestChain(
                org.springframework.security.config.annotation.web.builders.HttpSecurity http) throws Exception {
            http.csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll());
            return http.build();
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private RequestMappingHandlerMapping handlerMapping;

    @MockitoBean private MintWorkflowService workflowService;
    @MockitoBean private PaymentConfirmationService paymentConfirmationService;
    @MockitoBean private MintExecutionService executionService;
    @MockitoBean private JwtTokenProvider jwtTokenProvider;
    @MockitoBean private CustomUserDetailsService customUserDetailsService;
    @MockitoBean private ProblemDetailWriter problemWriter;

    private UUID mintId = UUID.randomUUID();
    private UUID principalId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        lenient().when(problemWriter.build(any(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> ProblemDetail.forStatusAndDetail(
                        (HttpStatus) inv.getArgument(0), inv.getArgument(2)));
        lenient().when(problemWriter.currentTraceId()).thenReturn("trace-test");
        Mint mint = Mint.builder().id(mintId).status(MintStatus.APPROVED).amountKes(new BigDecimal("1000000.00"))
                .tokensAmount(new BigDecimal("1000000.00000000")).createdAt(Instant.now()).build();
        mint.setApproverId(principalId);
        lenient().when(workflowService.approve(eq(mintId), eq(principalId), any()))
                .thenReturn(MintWorkflowResponse.from(mint));
        lenient().when(executionService.execute(eq(mintId), eq(principalId), any()))
                .thenReturn(MintWorkflowResponse.from(mint));
        lenient().when(workflowService.reject(eq(mintId), eq(principalId), any()))
                .thenAnswer(inv -> {
                    mint.setStatus(MintStatus.REJECTED);
                    return MintWorkflowResponse.from(mint);
                });
        lenient().when(workflowService.reconcile(eq(mintId), eq(principalId), any()))
                .thenAnswer(inv -> {
                    ReconcileMintRequest r = inv.getArgument(2);
                    mint.setStatus(r.targetStatus());
                    return MintWorkflowResponse.from(mint);
                });
        Mint confirmed = Mint.builder().id(mintId).status(MintStatus.PAYMENT_CONFIRMED)
                .providerReceipt("RCPT-1").amountKes(new BigDecimal("1000000.00")).build();
        lenient().when(paymentConfirmationService.confirmPayment(eq(mintId), eq(principalId), any()))
                .thenReturn(confirmed);
    }

    private RequestPostProcessor asRole(String role) {
        UserPrincipal principal = new UserPrincipal(principalId, "admin@test.com", "x",
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return authentication(new UsernamePasswordAuthenticationToken(principal, "x", principal.getAuthorities()));
    }

    @Test
    void listMintsAllowsApproverAndExecutorRolesAndReturnsPage() throws Exception {
        when(workflowService.listMints(eq(MintStatus.PAYMENT_CONFIRMED), eq(0), eq(10)))
                .thenReturn(new PageImpl<>(List.of(MintAdminResponse.builder().requestId(mintId)
                        .status(MintStatus.PAYMENT_CONFIRMED).amountKes(new BigDecimal("1000000.00")).build())));

        mockMvc.perform(get("/api/admin/mints")
                        .param("status", "PAYMENT_CONFIRMED").param("size", "10").param("page", "0")
                        .with(asRole("MINT_APPROVER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].requestId").value(mintId.toString()));
    }

    @Test
    void listMintsRejectsInvalidPagination() throws Exception {
        mockMvc.perform(get("/api/admin/mints").param("size", "0").with(asRole("ADMIN")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/admin/mints").param("size", "101").with(asRole("ADMIN")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/admin/mints").param("page", "-1").with(asRole("ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void approvePassesPrincipalIdAndExpectedVersion() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/approve", mintId)
                        .with(asRole("MINT_APPROVER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notes\":\"checked\",\"expectedVersion\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(MintStatus.APPROVED.name()))
                .andExpect(jsonPath("$.approverId").value(principalId.toString()));

        verify(workflowService).approve(eq(mintId), eq(principalId),
                argThat((ApproveMintRequest r) -> "checked".equals(r.notes()) && Long.valueOf(2).equals(r.expectedVersion())));
    }

    @Test
    void approveForbiddenForMINT_EXECUTORRole() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/approve", mintId)
                        .with(asRole("MINT_EXECUTOR"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
        verify(workflowService, never()).approve(any(), any(), any());
    }

    @Test
    void approveValidationRejectsOverlongNotesAndNegativeVersion() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/approve", mintId)
                        .with(asRole("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("notes", "x".repeat(1001), "expectedVersion", -1))))
                .andExpect(status().isBadRequest());
        verify(workflowService, never()).approve(any(), any(), any());
    }

    @Test
    void rejectBlankReasonReturns400AndNonAdminApproverRoleForbiddenForReconcile() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/reject", mintId)
                        .with(asRole("MINT_APPROVER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"\"}"))
                .andExpect(status().isBadRequest());
        verify(workflowService, never()).reject(any(), any(), any());

        mockMvc.perform(post("/api/admin/mints/{id}/reconcile", mintId)
                        .with(asRole("MINT_APPROVER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"FAILED\",\"reason\":\"ops\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void reconcileBlankReasonReturns400() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/reconcile", mintId)
                        .with(asRole("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"FAILED\",\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
        verify(workflowService, never()).reconcile(any(), any(), any());
    }

    @Test
    void executeAllowsOptionalBodyAndCallsExecutorService() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/execute", mintId).with(asRole("MINT_EXECUTOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(MintStatus.APPROVED.name()));
        verify(executionService).execute(mintId, principalId, null);

        mockMvc.perform(post("/api/admin/mints/{id}/execute", mintId)
                        .with(asRole("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\":5}"))
                .andExpect(status().isOk());
        verify(executionService).execute(mintId, principalId, 5L);
    }

    @Test
    void confirmPaymentEndpointValidatesAndReturnsStatus() throws Exception {
        mockMvc.perform(post("/api/admin/mints/{id}/payments/confirm", mintId)
                        .with(asRole("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentReference\":\"KESY-1\",\"providerReceipt\":\"RCPT-1\",\"paidAmountKes\":1000000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(MintStatus.PAYMENT_CONFIRMED.name()))
                .andExpect(jsonPath("$.providerReceipt").value("RCPT-1"));

        mockMvc.perform(post("/api/admin/mints/{id}/payments/confirm", mintId)
                        .with(asRole("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentReference\":\"\",\"providerReceipt\":\"\",\"paidAmountKes\":null}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/admin/mints/{id}/payments/confirm", mintId)
                        .with(asRole("MINT_APPROVER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentReference\":\"KESY-1\",\"providerReceipt\":\"RCPT-1\",\"paidAmountKes\":1000000.00}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void getAuditAndAttemptsEndpointsRequireWorkflowRole() throws Exception {
        when(workflowService.getAuditEvents(mintId)).thenReturn(List.of());
        when(workflowService.getExecutionAttempts(mintId)).thenReturn(List.of());

        mockMvc.perform(get("/api/admin/mints/{id}/audit-events", mintId).with(asRole("MINT_EXECUTOR")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/mints/{id}/execution-attempts", mintId).with(asRole("MINT_APPROVER")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/mints/{id}/audit-events", mintId).with(asRole("INSTITUTIONAL_USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void noLegacyDirectMintOrTransferEndpointsExistOnAdminMintController() {
        boolean legacyMapping = handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(e -> e.getValue().getBeanType().equals(AdminMintController.class))
                .flatMap(e -> e.getKey().getPathPatternsCondition().getPatterns().stream()
                        .map(p -> p.getPatternString()))
                .anyMatch(p -> p.equals("/api/admin/mint") || p.equals("/api/admin/transfer")
                        || p.equals("/api/admin/mints/{mintId}/status"));
        assertFalse(legacyMapping, "AdminMintController must not expose legacy direct mint/transfer/generic status endpoints");
    }
}
