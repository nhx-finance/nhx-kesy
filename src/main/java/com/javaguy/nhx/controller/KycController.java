package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
import com.javaguy.nhx.model.dto.response.KycStatusResponse;
import com.javaguy.nhx.model.dto.response.KycSubmissionResponse;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.kyc.KycFileService;
import com.javaguy.nhx.service.kyc.KycService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/kyc")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "KYC", description = "APIs for Know Your Customer (KYC) process")
public class KycController {

    private final KycService kycService;
    private final KycFileService kycFileService;

    @Operation(
            summary = "Initiate KYC Process",
            description = "Starts or resumes a KYC case in INITIATED state. Returns the canonical KYC case ID as kycId. "
                    + "Already INITIATED or SUBMITTED cases are returned unchanged without status downgrade."
    )
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202", description = "KYC initiation accepted",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Account disabled",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "User not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "KYC already verified",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/initiate")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Map<String, String>> initiateKyc(@AuthenticationPrincipal UserPrincipal currentUser) {
        log.debug("KYC initiation requested by user {}", currentUser.getId());
        Map<String, String> response = kycService.initiateKyc(currentUser.getId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    @Operation(
            summary = "Submit KYC Documents",
            description = "Uploads KYC documents for the current case. Allowed case states: UNVERIFIED (auto-initiates case), "
                    + "INITIATED, RESUBMISSIONREQUIRED. Direct submit from SUBMITTED or REJECTED returns 409 (re-initiate rejected cases first). "
                    + "documentBack is required for NATIONAL_ID and DRIVERS_LICENSE and optional for PASSPORT. "
                    + "Response kycId is the canonical KYC case ID and submissionId is the immutable submission attempt ID."
    )
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202", description = "KYC documents submitted and under review",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = KycSubmissionResponse.class))),
            @ApiResponse(responseCode = "400", description = "Validation or file magic/format failure",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Account disabled",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "User not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "KYC already verified or submission already under review",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "413", description = "File exceeds maximum upload size",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "503", description = "Storage unavailable",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping(value = "/submit", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<KycSubmissionResponse> submitKycDocuments(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @RequestPart("data") @Valid KycSubmissionRequest data,
            @RequestPart("documentFront") MultipartFile documentFront,
            @RequestPart(value = "documentBack", required = false) MultipartFile documentBack) {

        KycSubmissionResponse response = kycService.submitDocuments(
                currentUser.getId(), data, documentFront, documentBack);

        log.debug("KYC submission accepted for user {} case {}", currentUser.getId(), response.getKycId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    @Operation(summary = "Get KYC Status", description = "Returns case-level status and customer-safe status details")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "KYC status retrieved",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = KycStatusResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthorized",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "User not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/status")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<KycStatusResponse> getKycStatus(@AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(kycService.getKycStatus(currentUser.getId()));
    }

    @Operation(summary = "Download own KYC document", description = "Streams the owning user's submitted document privately")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Document stream",
                    content = @Content(mediaType = "application/octet-stream", schema = @Schema(type = "string", format = "binary"))),
            @ApiResponse(responseCode = "404", description = "Document not found or not owned by caller",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/files/{documentId}/content")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Resource> downloadOwnDocument(
            @AuthenticationPrincipal UserPrincipal currentUser,
            @PathVariable UUID documentId,
            @RequestParam(defaultValue = "front") String side) {
        StorageObjectContent content = kycFileService.openForOwner(documentId, side, currentUser.getId());
        return KycFileService.buildStreamResponse(content, side);
    }
}
