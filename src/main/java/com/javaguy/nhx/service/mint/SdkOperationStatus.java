package com.javaguy.nhx.service.mint;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

public record SdkOperationStatus(
        boolean known,
        boolean notFound,
        String status,
        String transactionId,
        BigDecimal amount,
        String rawBody) {

    private static final Set<String> CONFIRMED_STATES =
            Set.of("CONFIRMED", "COMPLETED", "SUCCESS", "SUCCEEDED");
    private static final Set<String> PENDING_STATES =
            Set.of("PENDING", "PROCESSING", "SUBMITTED", "ACCEPTED", "IN_PROGRESS", "QUEUED");
    private static final Set<String> FAILED_STATES =
            Set.of("FAILED", "REJECTED", "CANCELLED", "CANCELED");

    public static SdkOperationStatus notFoundStatus() {
        return new SdkOperationStatus(false, true, "NOT_FOUND", null, null, null);
    }

    public static SdkOperationStatus known(String status, String transactionId, BigDecimal amount, String rawBody) {
        return new SdkOperationStatus(true, false,
                status == null ? "UNKNOWN" : status.toUpperCase(Locale.ROOT), transactionId, amount, rawBody);
    }

    public boolean isConfirmed() {
        return known && CONFIRMED_STATES.contains(status == null ? "" : status.toUpperCase(Locale.ROOT));
    }

    public boolean isPending() {
        return known && PENDING_STATES.contains(status == null ? "" : status.toUpperCase(Locale.ROOT));
    }

    public boolean isFailed() {
        return known && FAILED_STATES.contains(status == null ? "" : status.toUpperCase(Locale.ROOT));
    }
}
