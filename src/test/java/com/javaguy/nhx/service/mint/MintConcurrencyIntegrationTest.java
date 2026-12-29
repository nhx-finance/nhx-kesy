package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.BaseIntegrationTest;
import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.exception.custom.BaseException;
import com.javaguy.nhx.model.dto.request.ApproveMintRequest;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.dto.request.MintRequest;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.WalletStatus;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.repository.WalletRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL + Flyway + JPA concurrency integration test. Run by the parent after merging all slices'
 * migrations (V1..V6). External SDK HTTP calls are served by an embedded JDK HttpServer on a random port.
 */
@TestPropertySource(properties = {
        "app.mint.reconciliation-enabled=false",
        "app.outbox.enabled=false",
        "sdk.connect-timeout=500ms",
        "sdk.read-timeout=500ms"
})
class MintConcurrencyIntegrationTest extends BaseIntegrationTest {

    enum FakeMode { NORMAL, DELAY_MINT, TIMEOUT_MINT }

    private static final AtomicInteger txSeq = new AtomicInteger(1);
    private static final AtomicInteger mintPostCount = new AtomicInteger(0);
    private static final AtomicInteger transferPostCount = new AtomicInteger(0);
    private static final ConcurrentLinkedQueue<String> transferBodies = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<String> mintKeys = new ConcurrentLinkedQueue<>();
    private static final AtomicReference<FakeMode> mode = new AtomicReference<>(FakeMode.NORMAL);
    private static final CountDownLatch firstMintArrived = new CountDownLatch(1);
    private static final CountDownLatch releaseFirstMint = new CountDownLatch(1);
    private static volatile String timedOutChainTxId;
    private static volatile CountDownLatch chainFinishedSleeping = new CountDownLatch(1);

    private static final HttpServer SDK_FAKE = startFakeServer();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> SDK_FAKE.stop(0)));
    }

    @DynamicPropertySource
    static void registerSdkProperties(DynamicPropertyRegistry registry) {
        registry.add("sdk.url", () -> "http://127.0.0.1:" + SDK_FAKE.getAddress().getPort());
        registry.add("sdk.idempotency-guaranteed", () -> "false");
    }

    private static HttpServer startFakeServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-sdk-http");
                t.setDaemon(true);
                return t;
            }));
            server.createContext("/api/mint", exchange -> {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, "{\"error\":\"method\"}");
                    return;
                }
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
                mintKeys.add(key);
                int postIndex = mintPostCount.incrementAndGet();
                String txId = "0.0.555@" + (1700000000L + txSeq.getAndIncrement()) + "." + postIndex;

                FakeMode currentMode = mode.get();
                if (currentMode == FakeMode.DELAY_MINT && postIndex == 1) {
                    firstMintArrived.countDown();
                    try {
                        releaseFirstMint.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else if (currentMode == FakeMode.TIMEOUT_MINT && postIndex == 1) {
                    try {
                        Thread.sleep(1400);
                        timedOutChainTxId = txId;
                        chainFinishedSleeping.countDown();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                sendJsonSafely(exchange, 200,
                        "{\"status\":\"CONFIRMED\",\"transactionId\":\"" + txId + "\",\"amount\":\"1000000\"}");
            });
            server.createContext("/api/token/transfer", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                transferBodies.add(body);
                int idx = transferPostCount.incrementAndGet();
                String txId = "0.0.666@" + (1700000000L + txSeq.getAndIncrement()) + "." + idx;
                sendJsonSafely(exchange, 200,
                        "{\"status\":\"CONFIRMED\",\"transactionId\":\"" + txId + "\",\"amount\":\"1000000\"}");
            });
            server.createContext("/api/operations/", exchange -> {
                String key = exchange.getRequestURI().getPath().substring("/api/operations/".length());
                String completedTx = timedOutChainTxId;
                if (completedTx != null && mintKeys.contains(key)) {
                    sendJsonSafely(exchange, 200, "{\"status\":\"CONFIRMED\",\"transactionId\":\"" + completedTx + "\",\"amount\":\"1000000\"}");
                } else {
                    sendJsonSafely(exchange, 404, "{\"status\":\"NOT_FOUND\"}");
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendJsonSafely(HttpExchange exchange, int status, String json) {
        try {
            sendJson(exchange, status, json);
        } catch (IOException ignored) {
            // client read timeout closed the socket; server-side chain state already recorded above
        }
    }

    @Autowired private MintRequestService mintRequestService;
    @Autowired private PaymentConfirmationService paymentConfirmationService;
    @Autowired private MintWorkflowService workflowService;
    @Autowired private MintExecutionService executionService;
    @Autowired private MintExecutionTransactions executionTransactions;
    @Autowired private AdminMintService adminMintService;
    @Autowired private PaymentConfirmationService paymentService;
    @Autowired private SdkProperties sdkProperties;
    @Autowired private MintRepository mintRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WalletRepository walletRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    private ExecutorService executorPool;

    @BeforeEach
    void resetState() {
        mode.set(FakeMode.NORMAL);
        mintPostCount.set(0);
        transferPostCount.set(0);
        transferBodies.clear();
        mintKeys.clear();
        timedOutChainTxId = null;
        chainFinishedSleeping = new CountDownLatch(1);

        jdbcTemplate.execute("TRUNCATE TABLE mint_audit_events, mint_execution_attempts, notification_outbox, mints, wallets, users CASCADE");
        executorPool = Executors.newFixedThreadPool(24);
    }

    @AfterEach
    void shutdownPool() throws Exception {
        executorPool.shutdownNow();
        executorPool.awaitTermination(5, TimeUnit.SECONDS);
    }

    private record SeededUser(UUID userId, UUID walletId) {
    }

    private SeededUser seedVerifiedUserAndWallet(String email, String address) {
        User user = userRepository.save(User.builder()
                .email(email).passwordHash("hash").firstName("Test")
                .kycStatus(KycStatus.VERIFIED).enabled(true).emailVerified(true)
                .build());
        Wallet wallet = walletRepository.save(Wallet.builder()
                .user(user).walletAddress(address).network("hedera-testnet")
                .status(WalletStatus.ACTIVE).verifiedAt(Instant.now())
                .build());
        return new SeededUser(user.getId(), wallet.getId());
    }

    private Mint seedApprovedMint(SeededUser owner, UUID approverId, String clientKey) {
        MintRequest req = new MintRequest();
        req.setAmountKes(new BigDecimal("1000000.00"));
        req.setWalletId(owner.walletId());
        mintRequestService.requestMintWithResult(owner.userId(), req, clientKey);
        Mint mint = mintRepository.findByUserIdAndClientIdempotencyKey(owner.userId(), clientKey).orElseThrow();
        paymentConfirmationService.confirmPayment(mint.getId(), approverId, new ConfirmMintPaymentRequest(
                mint.getPaymentReference(), "RCPT-" + clientKey, new BigDecimal("1000000.00"), null));
        MintWorkflowResponse approved = workflowService.approve(mint.getId(), approverId,
                new ApproveMintRequest("verified payment", null));
        assertEquals(MintStatus.APPROVED, approved.status());
        return mintRepository.findById(mint.getId()).orElseThrow();
    }

    @Test
    void twentyConcurrentMintSubmissionsWithSameIdempotencyKeyCreateExactlyOneMintRow() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("concurrent20@test.com", "0.0.12345");
        int concurrency = 20;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MintSubmissionResult>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    MintRequest req = new MintRequest();
                    req.setAmountKes(new BigDecimal("1000000.00"));
                    req.setWalletId(owner.walletId());
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return mintRequestService.requestMintWithResult(owner.userId(), req, "shared-key-20");
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            int createdCount = 0;
            for (Future<MintSubmissionResult> f : futures) {
                MintSubmissionResult result = f.get(30, TimeUnit.SECONDS);
                assertNotNull(result.response().getRequestId());
                assertEquals(MintStatus.PAYMENT_PENDING, result.response().getStatus());
                if (result.created()) createdCount++;
            }
            assertEquals(1, createdCount, "only one caller may create a new mint");
            assertEquals(1L, mintRepository.count());
            Long createdAudits = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM mint_audit_events WHERE event_type = 'CREATED'", Long.class);
            assertEquals(1L, createdAudits);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentExecuteOnApprovedMintSendsOnlyOneMintHttpPost() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("twoexec@test.com", "0.0.23456");
        UUID approverId = UUID.randomUUID();
        UUID executor1 = UUID.randomUUID();
        UUID executor2 = UUID.randomUUID();
        Mint approved = seedApprovedMint(owner, approverId, "exec-concurrency");

        mode.set(FakeMode.DELAY_MINT);
        Future<MintWorkflowResponse> firstFuture = executorPool.submit(
                () -> executionService.execute(approved.getId(), executor1, null));
        assertTrue(firstMintArrived.await(5, TimeUnit.SECONDS), "first SDK POST must have reached fake HTTP server");

        // Second execute arrives while first HTTP call is still blocked: must return MINT_SUBMITTED without HTTP
        MintWorkflowResponse secondResponse = executionService.execute(approved.getId(), executor2, null);
        assertEquals(MintStatus.MINT_SUBMITTED, secondResponse.status());
        assertEquals(1, mintPostCount.get(), "overlapping execute must not send a second mint POST");

        releaseFirstMint.countDown();
        MintWorkflowResponse firstResponse = firstFuture.get(10, TimeUnit.SECONDS);
        assertEquals(MintStatus.MINT_CONFIRMED, firstResponse.status());
        assertNotNull(firstResponse.mintTransactionId());
        assertEquals(1, mintPostCount.get());
        assertEquals(1, mintKeys.size());
        assertEquals("kesy-mint-" + approved.getId(), mintKeys.iterator().next());
    }

    @Test
    void sdkReadTimeoutStaysSubmittedNeverFailedAndReconcilesWithoutBlindRemintThenTransfersToDbWallet() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("timeout@test.com", "0.0.34567");
        UUID approverId = UUID.randomUUID();
        UUID executorId = UUID.randomUUID();
        Mint approved = seedApprovedMint(owner, approverId, "timeout-flow");

        mode.set(FakeMode.TIMEOUT_MINT);
        MintWorkflowResponse afterTimeout = executionService.execute(approved.getId(), executorId, null);

        assertEquals(MintStatus.MINT_SUBMITTED, afterTimeout.status(), "timeout must never mark mint FAILED");
        Mint storedAfterTimeout = mintRepository.findById(approved.getId()).orElseThrow();
        assertEquals(MintStatus.MINT_SUBMITTED, storedAfterTimeout.getStatus());
        assertNull(storedAfterTimeout.getMintTransactionId());
        assertNull(storedAfterTimeout.getTokensMinted());
        String attemptStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM mint_execution_attempts WHERE mint_id = ? AND step = 'MINT'",
                String.class, approved.getId());
        assertEquals(ExecutionAttemptStatus.UNKNOWN.name(), attemptStatus);
        assertEquals(1, mintPostCount.get());

        assertTrue(chainFinishedSleeping.await(5, TimeUnit.SECONDS),
                "fake chain must have completed the mint after client timeout");
        jdbcTemplate.update("UPDATE mint_execution_attempts SET next_poll_at = now() - interval '10 seconds' WHERE mint_id = ?",
                approved.getId());

        new MintReconciliationScheduler(adminMintService, executionTransactions,
                paymentConfirmationService, sdkProperties).reconcileBatch();

        Mint afterReconcile = mintRepository.findById(approved.getId()).orElseThrow();
        assertEquals(MintStatus.MINT_CONFIRMED, afterReconcile.getStatus());
        assertEquals(timedOutChainTxId, afterReconcile.getMintTransactionId());
        assertEquals(0, afterReconcile.getTokensAmount().compareTo(afterReconcile.getTokensMinted()));
        assertEquals(1, mintPostCount.get(), "reconciliation must confirm via status lookup without a second mint POST");

        MintWorkflowResponse transferred = executionService.execute(approved.getId(), UUID.randomUUID(), null);
        assertEquals(MintStatus.COMPLETED, transferred.status());
        assertNotNull(transferred.transferTransactionId());
        assertNotNull(transferred.completedAt());
        assertEquals(1, transferPostCount.get());
        String transferBody = transferBodies.iterator().next();
        assertTrue(transferBody.contains("\"targetAccountId\":\"0.0.34567\""),
                "transfer destination must be DB wallet address; body was " + transferBody);
        assertTrue(transferBody.contains("\"amount\":\"1000000\""), "unexpected transfer amount: " + transferBody);
    }

    @Test
    void concurrentRepeatedPaymentConfirmationCreditsOnceWithOneAuditEvent() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("payreplay@test.com", "0.0.45678");
        MintRequest req = new MintRequest();
        req.setAmountKes(new BigDecimal("1000000.00"));
        req.setWalletId(owner.walletId());
        Mint pending = mintRepository.findByPaymentReference(
                mintRequestService.requestMint(owner.userId(), req).getPaymentReference()).orElseThrow();

        ConfirmMintPaymentRequest payReq = new ConfirmMintPaymentRequest(
                pending.getPaymentReference(), "RCPT-SAME-ONCE", new BigDecimal("1000000.00"), null);
        List<Future<MintStatus>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(executorPool.submit(() ->
                    paymentConfirmationService.confirmPayment(pending.getId(), UUID.randomUUID(), payReq).getStatus()));
        }
        for (Future<MintStatus> f : futures) {
            assertEquals(MintStatus.PAYMENT_CONFIRMED, f.get(15, TimeUnit.SECONDS));
        }

        Long confirmAudits = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mint_audit_events WHERE mint_id = ? AND event_type = 'PAYMENT_CONFIRMED'",
                Long.class, pending.getId());
        assertEquals(1L, confirmAudits, "payment confirmation must only transition and audit once");
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mints WHERE provider_receipt = 'RCPT-SAME-ONCE'", Long.class));
    }

    @Test
    void twoConcurrentMintsSharingOneReceiptResultInAtMostOneCreditedMint() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("receiptdup@test.com", "0.0.56789");
        List<Mint> pendingMints = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            MintRequest req = new MintRequest();
            req.setAmountKes(new BigDecimal("1000000.00"));
            req.setWalletId(owner.walletId());
            String ref = mintRequestService.requestMint(owner.userId(), req).getPaymentReference();
            pendingMints.add(mintRepository.findByPaymentReference(ref).orElseThrow());
        }

        List<Future<Object>> futures = new ArrayList<>();
        for (Mint m : pendingMints) {
            futures.add(executorPool.submit(() -> {
                try {
                    return paymentService.confirmPayment(m.getId(), UUID.randomUUID(),
                            new ConfirmMintPaymentRequest(m.getPaymentReference(), "SHARED-RECEIPT",
                                    new BigDecimal("1000000.00"), null)).getStatus();
                } catch (DataAccessException | BaseException e) {
                    return e.getClass().getSimpleName();
                }
            }));
        }
        for (Future<Object> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }

        Long creditedRows = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mints WHERE provider_receipt = 'SHARED-RECEIPT' AND status = 'PAYMENT_CONFIRMED'",
                Long.class);
        Long receiptHolders = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mints WHERE provider_receipt = 'SHARED-RECEIPT'", Long.class);
        assertEquals(1L, receiptHolders, "unique index must ensure only one mint holds the provider receipt");
        assertEquals(1L, creditedRows);
    }

    @Test
    void postgresTriggerRejectsAuditUpdateAndDelete() throws Exception {
        SeededUser owner = seedVerifiedUserAndWallet("auditimmut@test.com", "0.0.67890");
        MintRequest req = new MintRequest();
        req.setAmountKes(new BigDecimal("1000000.00"));
        req.setWalletId(owner.walletId());
        UUID mintId = mintRequestService.requestMint(owner.userId(), req).getRequestId();

        assertThrows(DataAccessException.class, () ->
                jdbcTemplate.update("UPDATE mint_audit_events SET reason = 'tampered' WHERE mint_id = ?", mintId));
        assertThrows(DataAccessException.class, () ->
                jdbcTemplate.update("DELETE FROM mint_audit_events WHERE mint_id = ?", mintId));
    }
}
