package com.javaguy.nhx.controller;

import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.MintRequest;
import com.javaguy.nhx.model.dto.response.MintResponse;
import com.javaguy.nhx.model.dto.response.MintStatusResponse;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.WithUserPrincipal;
import com.javaguy.nhx.service.mint.MintRequestService;
import com.javaguy.nhx.service.mint.MintSubmissionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(KesyController.class)
class KesyControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @Autowired private MockMvc mockMvc;
    @MockitoBean private MintRequestService mintRequestService;
    @MockitoBean private ProblemDetailWriter problemWriter;
    @MockitoBean private JwtTokenProvider jwtTokenProvider;
    @MockitoBean private CustomUserDetailsService customUserDetailsService;
    @Autowired private ObjectMapper objectMapper;

    private MintRequest mintRequest;
    private MintResponse mintResponse;
    private MintStatusResponse mintStatusResponse;
    private UUID requestId;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(problemWriter.build(any(), any(), any(), any()))
                .thenAnswer(inv -> org.springframework.http.ProblemDetail.forStatusAndDetail(
                        (org.springframework.http.HttpStatus) inv.getArgument(0), inv.getArgument(2)));
        org.mockito.Mockito.lenient().when(problemWriter.currentTraceId()).thenReturn("trace-kesy");
        requestId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        mintRequest = new MintRequest();
        mintRequest.setAmountKes(new BigDecimal("1000000.00"));
        mintRequest.setWalletId(walletId);

        mintResponse = MintResponse.builder()
                .requestId(requestId).status(MintStatus.PAYMENT_PENDING)
                .amountKes(new BigDecimal("1000000.00"))
                .paymentReference("KESY-ABCDEF1234567890")
                .paymentExpiresAt(Instant.now().plusSeconds(86400))
                .transactionId(null).build();

        mintStatusResponse = MintStatusResponse.builder()
                .requestId(requestId)
                .status(MintStatus.PAYMENT_PENDING)
                .tokensMinted(BigDecimal.ZERO)
                .dateInitiated(Instant.now())
                .paymentReference("KESY-ABCDEF1234567890")
                .build();
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void requestMint_AuthenticatedUser_Returns201OnCreateAnd200OnIdempotentReplay() throws Exception {
        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), any()))
                .thenReturn(new MintSubmissionResult(mintResponse, true));

        mockMvc.perform(post("/api/kesy/mint")
                        .with(csrf()).header("Idempotency-Key", "client-req-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requestId").value(requestId.toString()))
                .andExpect(jsonPath("$.status").value("PAYMENT_PENDING"))
                .andExpect(jsonPath("$.paymentReference").value("KESY-ABCDEF1234567890"))
                .andExpect(jsonPath("$.transactionId").doesNotExist());

        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), eq("client-req-1")))
                .thenReturn(new MintSubmissionResult(mintResponse, false));
        mockMvc.perform(post("/api/kesy/mint")
                        .with(csrf()).header("Idempotency-Key", "client-req-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isOk());
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void requestMint_NullFieldsAndBelowMinimum150_ReturnBadRequestBeforeService() throws Exception {
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new MintRequest())))
                .andExpect(status().isBadRequest());

        mintRequest.setAmountKes(new BigDecimal("150"));
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isBadRequest());

        mintRequest.setAmountKes(new BigDecimal("999999.99"));
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isBadRequest());

        org.mockito.Mockito.verifyNoInteractions(mintRequestService);
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void requestMint_MinimumBoundaryAmount1000000PassesValidation() throws Exception {
        mintRequest.setAmountKes(new BigDecimal("1000000"));
        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), isNull()))
                .thenReturn(new MintSubmissionResult(mintResponse, true));

        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isCreated());
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void requestMint_KycNotVerified_ReturnsForbidden() throws Exception {
        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), any()))
                .thenThrow(new KycNotVerifiedException("KYC not verified"));

        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void requestMint_IdempotencyConflictAndWalletNotFound_MapToProblemJson() throws Exception {
        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), any()))
                .thenThrow(new ConflictException("Idempotency key already used with a different payload"));
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isConflict());

        when(mintRequestService.requestMintWithResult(any(UUID.class), any(MintRequest.class), any()))
                .thenThrow(new ResourceNotFoundException("Wallet not found"));
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isNotFound());
    }

    @Test
    void requestMint_Unauthenticated_ReturnsUnauthorized() throws Exception {
        mockMvc.perform(post("/api/kesy/mint").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mintRequest)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void getMintStatus_AuthenticatedUser_ReturnsOkWithZeroTokensAndNullCompletedDate() throws Exception {
        when(mintRequestService.getMintStatus(any(UUID.class), eq(requestId)))
                .thenReturn(mintStatusResponse);

        mockMvc.perform(get("/api/kesy/mint/{requestId}", requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(requestId.toString()))
                .andExpect(jsonPath("$.status").value("PAYMENT_PENDING"))
                .andExpect(jsonPath("$.tokensMinted").value(0))
                .andExpect(jsonPath("$.dateCompleted").doesNotExist());
    }

    @Test
    @WithUserPrincipal(username = "test@example.com", roles = "USER")
    void getMintStatus_ResourceNotFound_ReturnsNotFound() throws Exception {
        when(mintRequestService.getMintStatus(any(UUID.class), eq(requestId)))
                .thenThrow(new ResourceNotFoundException("Mint request not found"));

        mockMvc.perform(get("/api/kesy/mint/{requestId}", requestId))
                .andExpect(status().isNotFound());
    }

    @Test
    void getMintStatus_Unauthenticated_ReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/kesy/mint/{requestId}", requestId))
                .andExpect(status().isUnauthorized());
    }
}
