package com.javaguy.nhx.service.kyc;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.kyc", name = "cleanup-enabled", havingValue = "true", matchIfMissing = true)
public class KycStorageCleanupScheduler {

    private final KycStorageCleanupService service;

    public KycStorageCleanupScheduler(KycStorageCleanupService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.kyc.cleanup-interval:60s}")
    public void run() {
        service.processBatch();
    }
}
