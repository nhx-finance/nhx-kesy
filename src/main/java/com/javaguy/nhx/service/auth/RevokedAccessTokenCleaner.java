package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

@Component
@ConditionalOnProperty(prefix = "app.auth", name = "cleanup-enabled", havingValue = "true", matchIfMissing = true)
public class RevokedAccessTokenCleaner {

    private final RevokedAccessTokenRepository revokedAccessTokenRepository;
    private final Clock clock;

    public RevokedAccessTokenCleaner(RevokedAccessTokenRepository revokedAccessTokenRepository, Clock clock) {
        this.revokedAccessTokenRepository = revokedAccessTokenRepository;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.auth.cleanup-interval-ms:3600000}")
    @Transactional
    public void purgeExpiredTokens() {
        revokedAccessTokenRepository.deleteExpiredBefore(Instant.now(clock));
    }
}
