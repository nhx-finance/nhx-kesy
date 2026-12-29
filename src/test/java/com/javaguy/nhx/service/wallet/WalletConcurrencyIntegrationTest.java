package com.javaguy.nhx.service.wallet;

import com.hedera.hashgraph.sdk.PrivateKey;
import com.javaguy.nhx.BaseIntegrationTest;
import com.javaguy.nhx.model.dto.request.VerifyWalletRequest;
import com.javaguy.nhx.model.dto.response.WalletChallengeResponse;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs against real Postgres after all sibling migrations are merged (ddl-auto: validate).
 */
class WalletConcurrencyIntegrationTest extends BaseIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class MirrorStubConfiguration {
        @Bean
        @Primary
        OnChainAccountVerifier onChainAccountVerifier() {
            return (network, walletAddress, publicKey) -> {
                // External mirror boundary stubbed; signature verification remains real.
            };
        }
    }

    @Autowired
    private WalletVerificationService walletVerificationService;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID userId;

    @BeforeEach
    void setUp() {
        cleanupRows();
        userId = userRepository.saveAndFlush(User.builder()
                .email("wallet-concurrency-" + UUID.randomUUID() + "@example.test")
                .passwordHash("hash")
                .enabled(true)
                .emailVerified(true)
                .kycStatus(KycStatus.VERIFIED)
                .build()).getId();
    }

    @AfterEach
    void tearDown() {
        cleanupRows();
    }

    @Test
    void concurrentVerifyOnSameChallengeAllowsExactlyOneWinner() throws Exception {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallengeResponse challengeResponse = walletVerificationService.createChallenge(userId,
                new com.javaguy.nhx.model.dto.request.WalletRequest("0.0.12345", "testnet"));
        String signature = HexFormat.of().formatHex(
                key.sign(challengeResponse.message().getBytes(StandardCharsets.UTF_8)));
        VerifyWalletRequest request = new VerifyWalletRequest(
                challengeResponse.challengeId(), signature, key.getPublicKey().toStringDER());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = List.of(
                    executor.submit(() -> attemptVerify(request, ready, start)),
                    executor.submit(() -> attemptVerify(request, ready, start)));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            int successes = 0;
            int conflicts = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(15, TimeUnit.SECONDS)) {
                    successes++;
                } else {
                    conflicts++;
                }
            }

            assertEquals(1, successes);
            assertEquals(1, conflicts);
        } finally {
            executor.shutdownNow();
        }

        Long activeWalletCount = jdbcTemplate.queryForObject(
                "select count(*) from wallets where user_id = ? and status = 'ACTIVE' and verified_at is not null",
                Long.class, userId);
        Long totalWalletCount = jdbcTemplate.queryForObject(
                "select count(*) from wallets where user_id = ?", Long.class, userId);
        assertEquals(1L, activeWalletCount);
        assertEquals(1L, totalWalletCount);

        Long consumedChallengeCount = jdbcTemplate.queryForObject(
                "select count(*) from wallet_challenges where user_id = ? and consumed_at is not null",
                Long.class, userId);
        assertEquals(1L, consumedChallengeCount);
    }

    private boolean attemptVerify(VerifyWalletRequest request, CountDownLatch ready, CountDownLatch start) {
        try {
            ready.countDown();
            start.await(10, TimeUnit.SECONDS);
            walletVerificationService.verifyChallenge(userId, request);
            return true;
        } catch (com.javaguy.nhx.exception.custom.ConflictException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void cleanupRows() {
        if (userId != null) {
            jdbcTemplate.update("delete from wallet_challenges where user_id = ?", userId);
            jdbcTemplate.update("delete from wallets where user_id = ?", userId);
            jdbcTemplate.update("delete from users where id = ?", userId);
            userId = null;
        }
    }
}
