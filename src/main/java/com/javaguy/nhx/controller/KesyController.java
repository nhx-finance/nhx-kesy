package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.MintRequest;
import com.javaguy.nhx.model.dto.response.MintResponse;
import com.javaguy.nhx.model.dto.response.MintStatusResponse;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.mint.MintRequestService;
import com.javaguy.nhx.service.mint.MintSubmissionResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/kesy")
@RequiredArgsConstructor
@Tag(name = "Token Minting", description = "APIs for managing token minting requests")
public class KesyController {

    private final MintRequestService mintRequestService;

    @Operation(summary = "Request Token Mint",
            description = "Submits a mint request (minimum 1,000,000.00 KES) and opens a payment window. "
                    + "Supports client idempotency via the Idempotency-Key header.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201", description = "Mint request created",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = MintResponse.class))),
            @ApiResponse(responseCode = "200", description = "Idempotent replay of an existing mint request"),
            @ApiResponse(responseCode = "400", description = "Invalid amount or wallet"),
            @ApiResponse(responseCode = "403", description = "KYC or wallet not verified"),
            @ApiResponse(responseCode = "404", description = "User or wallet not found"),
            @ApiResponse(responseCode = "409", description = "Idempotency key reused with a different payload")
    })
    @PostMapping("/mint")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<MintResponse> requestMint(
            @Valid @RequestBody MintRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        MintSubmissionResult result = mintRequestService.requestMintWithResult(
                currentUser.getId(), request, idempotencyKey);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.response());
    }

    @Operation(summary = "Check Mint Status", description = "Retrieves the status of a specific token mint request by its ID.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Mint status retrieved successfully",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = MintStatusResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "404", description = "Mint request not found")
    })
    @GetMapping("/mint/{requestId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<MintStatusResponse> getMintStatus(
            @PathVariable UUID requestId,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        MintStatusResponse response = mintRequestService.getMintStatus(currentUser.getId(), requestId);
        return ResponseEntity.ok(response);
    }
}
