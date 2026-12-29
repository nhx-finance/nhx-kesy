package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.VerifyWalletRequest;
import com.javaguy.nhx.model.dto.request.WalletRequest;
import com.javaguy.nhx.model.dto.response.WalletChallengeResponse;
import com.javaguy.nhx.model.dto.response.WalletListResponse;
import com.javaguy.nhx.model.dto.response.WalletVerificationResponse;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.auth.UserService;
import com.javaguy.nhx.service.wallet.WalletVerificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/wallet")
@RequiredArgsConstructor
@Tag(name = "Wallet Management", description = "Hedera wallet ownership verification and verified wallet listing")
public class WalletController {

    private final UserService userService;
    private final WalletVerificationService walletVerificationService;

    @Operation(
            summary = "Create a wallet ownership challenge",
            description = "Creates a single-use, expiring Hedera ownership message to sign. Wallet addresses must be plain "
                    + "canonical shard.realm.num account IDs (no checksum or 0x EVM alias). Network must be mainnet, "
                    + "hedera-mainnet, testnet, or hedera-testnet (normalized to hedera-mainnet or hedera-testnet).")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Challenge created",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = WalletChallengeResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid network or non-canonical Hedera account ID",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Account disabled, KYC not verified, or unauthenticated",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "Wallet already registered by another user",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "429", description = "Hourly challenge rate limit exceeded",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/challenge")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<WalletChallengeResponse> createChallenge(
            @Valid @RequestBody WalletRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        WalletChallengeResponse response = walletVerificationService.createChallenge(currentUser.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @Operation(
            summary = "Verify a Hedera wallet signature",
            description = "Verifies the wallet signature over the exact stored challenge message and confirms the public key "
                    + "controls the account on-chain via the Hedera mirror node before activating the wallet.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Wallet ownership verified and wallet activated",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = WalletVerificationResponse.class))),
            @ApiResponse(responseCode = "400", description = "Malformed key/signature or expired challenge",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Invalid signature, wrong key for account, or challenge owned by another user",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "Challenge not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "Challenge already used or wallet bound to another user",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "503", description = "Hedera mirror node unavailable; ownership was not verified",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/verify")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<WalletVerificationResponse> verifyWallet(
            @Valid @RequestBody VerifyWalletRequest request,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        WalletVerificationResponse response = walletVerificationService.verifyChallenge(currentUser.getId(), request);
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "List user wallets", description = "Returns wallets linked to the authenticated user with network, status, and verification flag.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Wallets returned",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = WalletListResponse.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden - not authenticated",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "User not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/list")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<WalletListResponse> getWhitelistedWallets(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        List<Wallet> wallets = userService.getWhitelistedWallets(currentUser.getId());
        List<WalletListResponse.WalletSummary> walletSummaries = wallets.stream()
                .map(wallet -> WalletListResponse.WalletSummary.builder()
                        .walletId(wallet.getId())
                        .address(wallet.getWalletAddress())
                        .network(wallet.getNetwork())
                        .status(wallet.getStatus())
                        .verified(wallet.isVerified())
                        .build())
                .toList();
        return ResponseEntity.ok(WalletListResponse.builder().wallets(walletSummaries).build());
    }
}
