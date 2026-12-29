package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.UpdateKycStatusRequest;
import com.javaguy.nhx.model.dto.response.DownloadUrlResponse;
import com.javaguy.nhx.model.dto.response.KycCaseAdminResponse;
import com.javaguy.nhx.model.dto.response.KycReviewResponse;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.kyc.KycFileService;
import com.javaguy.nhx.service.kyc.KycReviewService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/admin/kyc")
@RequiredArgsConstructor
@Validated
@Tag(name = "Admin KYC Review", description = "Case-based KYC review, decision, and private document access endpoints")
public class AdminKycController {

    private final KycReviewService kycReviewService;
    private final KycFileService kycFileService;

    @Operation(summary = "List current KYC submissions by case status",
            description = "Returns current submission snapshots with masked document numbers and no storage paths or DOB. "
                    + "The status filter matches the KYC case current status.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Page of current KYC cases"),
            @ApiResponse(responseCode = "400", description = "Invalid pagination or status parameter",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','KYC_REVIEWER')")
    public ResponseEntity<Page<KycCaseAdminResponse>> listKycCases(
            @RequestParam(required = false) KycStatus status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ResponseEntity.ok(kycReviewService.listCases(status, page, size));
    }

    @Operation(summary = "Record a KYC review decision",
            description = "kycId may be a submission ID or case ID. Only the case's current active submission in SUBMITTED state "
                    + "can transition to VERIFIED, REJECTED, or RESUBMISSIONREQUIRED. Reviewer identity comes from the "
                    + "authenticated principal. Optional expectedVersion protects against stale reviewer views. "
                    + "rejectionReason is required for REJECTED and RESUBMISSIONREQUIRED and is customer-safe; "
                    + "reviewerNotes are stored internally only and never emailed or returned to the applicant.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Decision applied",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = KycReviewResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid decision target or missing rejection reason",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "Forbidden",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "Submission or case not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "Stale submission, invalid case state, or stale expectedVersion",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PatchMapping("/{kycId}/status")
    @PreAuthorize("hasAnyRole('ADMIN','KYC_REVIEWER')")
    public ResponseEntity<KycReviewResponse> reviewDecision(
            @PathVariable UUID kycId,
            @Valid @RequestBody UpdateKycStatusRequest request,
            @AuthenticationPrincipal UserPrincipal reviewer) {
        return ResponseEntity.ok(kycReviewService.reviewDecision(kycId, request, reviewer.getId()));
    }

    @Operation(summary = "Stream KYC document privately",
            description = "Streams the stored object with canonical content type, attachment disposition, nosniff and no-store headers.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Document stream",
                    content = @Content(mediaType = "application/octet-stream", schema = @Schema(type = "string", format = "binary"))),
            @ApiResponse(responseCode = "404", description = "Document or file not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/files/{documentId}/content")
    @PreAuthorize("hasAnyRole('ADMIN','KYC_REVIEWER')")
    public ResponseEntity<Resource> downloadFile(
            @PathVariable UUID documentId,
            @RequestParam(defaultValue = "front") String side,
            @AuthenticationPrincipal UserPrincipal reviewer) {
        StorageObjectContent content = kycFileService.openForAdmin(documentId, side, reviewer.getId());
        return KycFileService.buildStreamResponse(content, side);
    }

    @Operation(summary = "Create private download URL for a KYC document",
            description = "Returns a short-lived (max 5 min TTL) signed blob URL for Azure-backed storage, or the authenticated "
                    + "relative content URL when the active storage backend does not issue external URLs.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Download URL issued",
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = DownloadUrlResponse.class))),
            @ApiResponse(responseCode = "404", description = "Document or file not found",
                    content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/files/{documentId}/download-url")
    @PreAuthorize("hasAnyRole('ADMIN','KYC_REVIEWER')")
    public ResponseEntity<DownloadUrlResponse> createDownloadUrl(
            @PathVariable UUID documentId,
            @RequestParam(defaultValue = "front") String side,
            @AuthenticationPrincipal UserPrincipal reviewer) {
        return ResponseEntity.ok(kycFileService.createAdminDownloadUrl(documentId, side, reviewer.getId()));
    }
}
