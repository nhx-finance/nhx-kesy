package com.javaguy.nhx.controller;

import com.javaguy.nhx.model.dto.request.ApproveMintRequest;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.dto.request.ExecuteMintRequest;
import com.javaguy.nhx.model.dto.request.ReconcileMintRequest;
import com.javaguy.nhx.model.dto.request.RejectMintRequest;
import com.javaguy.nhx.model.dto.response.MintAdminResponse;
import com.javaguy.nhx.model.dto.response.MintAuditEventResponse;
import com.javaguy.nhx.model.dto.response.MintExecutionAttemptResponse;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.mint.MintExecutionService;
import com.javaguy.nhx.service.mint.MintWorkflowService;
import com.javaguy.nhx.service.mint.PaymentConfirmationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/mints")
@RequiredArgsConstructor
@Validated
@Tag(name = "Admin Mint Workflow", description = "Payment-gated four-eyes mint approval, execution and reconciliation")
public class AdminMintController {

    private final MintWorkflowService workflowService;
    private final PaymentConfirmationService paymentConfirmationService;
    private final MintExecutionService executionService;

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER','MINT_EXECUTOR')")
    public ResponseEntity<Page<MintAdminResponse>> listMints(
            @RequestParam(required = false) MintStatus status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ResponseEntity.ok(workflowService.listMints(status, page, size));
    }

    @Operation(summary = "Approve a payment-confirmed mint", description = "notes is internal audit metadata and is never emailed to customers.")
    @PostMapping("/{mintId}/approve")
    @PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER')")
    public ResponseEntity<MintWorkflowResponse> approve(
            @PathVariable UUID mintId,
            @Valid @RequestBody(required = false) ApproveMintRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        ApproveMintRequest body = request != null ? request : new ApproveMintRequest(null, null);
        return ResponseEntity.ok(workflowService.approve(mintId, principal.getId(), body));
    }

    @Operation(summary = "Reject a mint before execution", description = "reason is a customer-safe rejection message emailed to the user.")
    @PostMapping("/{mintId}/reject")
    @PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER')")
    public ResponseEntity<MintWorkflowResponse> reject(
            @PathVariable UUID mintId,
            @Valid @RequestBody RejectMintRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(workflowService.reject(mintId, principal.getId(), request));
    }

    @Operation(summary = "Execute approved mint leg",
            description = "Returns HTTP 200 with current workflow state. Repeated calls while a leg is submitted are idempotent "
                    + "and do not issue a second SDK POST. Approver and executor must be different principals.")
    @PostMapping("/{mintId}/execute")
    @PreAuthorize("hasAnyRole('ADMIN','MINT_EXECUTOR')")
    public ResponseEntity<MintWorkflowResponse> execute(
            @PathVariable UUID mintId,
            @Valid @RequestBody(required = false) ExecuteMintRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        Long expectedVersion = request != null ? request.expectedVersion() : null;
        return ResponseEntity.ok(executionService.execute(mintId, principal.getId(), expectedVersion));
    }

    @PostMapping("/{mintId}/reconcile")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<MintWorkflowResponse> reconcile(
            @PathVariable UUID mintId,
            @Valid @RequestBody ReconcileMintRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(workflowService.reconcile(mintId, principal.getId(), request));
    }

    @Operation(summary = "Manually verify and confirm payment for a mint",
            description = "Mismatched amount/reference or duplicate receipt flags the mint RECONCILIATION_REQUIRED (HTTP 200) without minting.")
    @PostMapping("/{mintId}/payments/confirm")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public ResponseEntity<MintWorkflowResponse> confirmPayment(
            @PathVariable UUID mintId,
            @Valid @RequestBody ConfirmMintPaymentRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(MintWorkflowResponse.from(
                paymentConfirmationService.confirmPayment(mintId, principal.getId(), request)));
    }

    @GetMapping("/{mintId}/audit-events")
    @PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER','MINT_EXECUTOR')")
    public ResponseEntity<List<MintAuditEventResponse>> getAuditEvents(@PathVariable UUID mintId) {
        return ResponseEntity.ok(workflowService.getAuditEvents(mintId));
    }

    @GetMapping("/{mintId}/execution-attempts")
    @PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER','MINT_EXECUTOR')")
    public ResponseEntity<List<MintExecutionAttemptResponse>> getExecutionAttempts(@PathVariable UUID mintId) {
        return ResponseEntity.ok(workflowService.getExecutionAttempts(mintId));
    }
}
