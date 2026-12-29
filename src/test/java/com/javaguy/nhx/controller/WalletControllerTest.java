package com.javaguy.nhx.controller;

import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.WalletAlreadyWhitelistedException;
import com.javaguy.nhx.model.dto.request.VerifyWalletRequest;
import com.javaguy.nhx.model.dto.request.WalletRequest;
import com.javaguy.nhx.model.dto.response.WalletChallengeResponse;
import com.javaguy.nhx.model.dto.response.WalletVerificationResponse;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.model.enums.WalletStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.WithUserPrincipal;
import com.javaguy.nhx.service.auth.UserService;
import com.javaguy.nhx.service.wallet.WalletVerificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(WalletController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(ProblemDetailWriter.class)
class WalletControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private WalletVerificationService walletVerificationService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;

    @MockitoBean
    private Clock clock;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void createChallenge_Returns201WithCanonicalFields() throws Exception {
        when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:00Z"));
        UUID challengeId = UUID.randomUUID();
        Instant expiresAt = Instant.parse("2026-01-01T00:05:00Z");
        WalletChallengeResponse response = new WalletChallengeResponse(
                challengeId, "0.0.12345", "hedera-testnet", "canonical message", expiresAt);
        when(walletVerificationService.createChallenge(any(UUID.class), any(WalletRequest.class)))
                .thenReturn(response);

        mockMvc.perform(post("/api/wallet/challenge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new WalletRequest(" 0.0.12345 ", "testnet"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.challengeId").value(challengeId.toString()))
                .andExpect(jsonPath("$.walletAddress").value("0.0.12345"))
                .andExpect(jsonPath("$.network").value("hedera-testnet"))
                .andExpect(jsonPath("$.message").value("canonical message"))
                .andExpect(jsonPath("$.expiresAt").value("2026-01-01T00:05:00Z"));

        verify(walletVerificationService).createChallenge(any(UUID.class), any(WalletRequest.class));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void createChallenge_BlankOrOversizedAddress_ReturnsProblemJson400() throws Exception {
        mockMvc.perform(post("/api/wallet/challenge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"walletAddress\":\"\",\"network\":\"testnet\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/wallet/challenge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"walletAddress\":\"" + "0.0.123456789".repeat(8) + "\",\"network\":\"testnet\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));

        verify(walletVerificationService, never()).createChallenge(any(), any());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void createChallenge_MapsDomainErrorsToProblemDetail() throws Exception {
        WalletRequest body = new WalletRequest("0.0.12345", "testnet");

        when(walletVerificationService.createChallenge(any(UUID.class), any()))
                .thenThrow(new BadRequestException("Unsupported Hedera network"))
                .thenThrow(new KycNotVerifiedException("KYC required"))
                .thenThrow(new WalletAlreadyWhitelistedException("Wallet is already registered"))
                .thenThrow(new TooManyRequestsException("Too many challenges"));

        mockMvc.perform(post("/api/wallet/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        mockMvc.perform(post("/api/wallet/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("KYC_NOT_VERIFIED"));

        mockMvc.perform(post("/api/wallet/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("WALLET_ALREADY_WHITELISTED"));

        mockMvc.perform(post("/api/wallet/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("TOO_MANY_REQUESTS"));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void verifyWallet_Returns200WithVerificationFields() throws Exception {
        when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:00Z"));
        UUID walletId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        Instant verifiedAt = Instant.parse("2026-01-01T00:01:00Z");
        when(walletVerificationService.verifyChallenge(any(UUID.class), any(VerifyWalletRequest.class)))
                .thenReturn(new WalletVerificationResponse(
                        walletId, "0.0.12345", "hedera-testnet", WalletStatus.ACTIVE, verifiedAt, true));

        VerifyWalletRequest request = new VerifyWalletRequest(challengeId, "aabb", "ccdd");
        mockMvc.perform(post("/api/wallet/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.walletId").value(walletId.toString()))
                .andExpect(jsonPath("$.walletAddress").value("0.0.12345"))
                .andExpect(jsonPath("$.network").value("hedera-testnet"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.verifiedAt").value("2026-01-01T00:01:00Z"))
                .andExpect(jsonPath("$.verified").value(true));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void verifyWallet_MissingChallengeId_ReturnsValidationProblem400() throws Exception {
        mockMvc.perform(post("/api/wallet/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"signature\":\"aabb\",\"publicKey\":\"ccdd\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verify(walletVerificationService, never()).verifyChallenge(any(), any());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void verifyWallet_MapsReplaySignatureAndMirrorFailures() throws Exception {
        VerifyWalletRequest request = new VerifyWalletRequest(UUID.randomUUID(), "aabb", "ccdd");
        String json = objectMapper.writeValueAsString(request);

        when(walletVerificationService.verifyChallenge(any(UUID.class), any()))
                .thenThrow(new ConflictException("Challenge already used"))
                .thenThrow(new ForbiddenException("Invalid wallet signature"))
                .thenThrow(new ServiceUnavailableException("Mirror unavailable"));

        mockMvc.perform(post("/api/wallet/verify").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        mockMvc.perform(post("/api/wallet/verify").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/wallet/verify").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void legacyAddEndpoint_IsRemoved() throws Exception {
        mockMvc.perform(post("/api/wallet/add")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"walletAddress\":\"0.0.1\",\"network\":\"mainnet\"}"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void getWhitelistedWallets_ReturnsExtendedSummaryFields() throws Exception {
        UUID walletId = UUID.randomUUID();
        Wallet wallet = Wallet.builder()
                .id(walletId)
                .walletAddress("0.0.12345")
                .network("hedera-testnet")
                .status(WalletStatus.ACTIVE)
                .verifiedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();
        Wallet pending = Wallet.builder()
                .id(UUID.randomUUID())
                .walletAddress("0.0.999")
                .network("hedera-mainnet")
                .status(WalletStatus.PENDING_VERIFICATION)
                .build();
        when(userService.getWhitelistedWallets(any(UUID.class))).thenReturn(List.of(wallet, pending));

        mockMvc.perform(get("/api/wallet/list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wallets[0].walletId").value(walletId.toString()))
                .andExpect(jsonPath("$.wallets[0].address").value("0.0.12345"))
                .andExpect(jsonPath("$.wallets[0].network").value("hedera-testnet"))
                .andExpect(jsonPath("$.wallets[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.wallets[0].verified").value(true))
                .andExpect(jsonPath("$.wallets[1].status").value("PENDING_VERIFICATION"))
                .andExpect(jsonPath("$.wallets[1].verified").value(false));

        verify(userService).getWhitelistedWallets(any(UUID.class));
    }
}
