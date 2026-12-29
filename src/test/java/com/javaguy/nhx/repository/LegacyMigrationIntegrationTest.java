package com.javaguy.nhx.repository;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyMigrationIntegrationTest {

    @Test
    void flywayBaselinesPopulatedLegacyV1SchemaAndAppliesV2ThroughV7WithInvariants() throws Exception {
        try (PostgreSQLContainer pg = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))) {
            pg.start();
            psql(pg, Files.readString(Path.of("src/main/resources/db/migration/V1__init_schema.sql")));

            String legacySetup = """
                    ALTER TABLE wallets RENAME CONSTRAINT uk_wallets_wallet_address TO uk_wallet_hibernate_4f9a2c;
                    INSERT INTO users (id, email, password_hash, kyc_status, role, email_verified, enabled, created_at)
                    VALUES
                      ('11111111-1111-1111-1111-111111111111', 'verified@legacy.test', 'hash', 'VERIFIED', 'INSTITUTIONAL_USER', true, true, CURRENT_TIMESTAMP),
                      ('22222222-2222-2222-2222-222222222222', 'unverified@legacy.test', 'hash', 'UNVERIFIED', 'INSTITUTIONAL_USER', false, true, CURRENT_TIMESTAMP);
                    INSERT INTO wallets (id, user_id, wallet_address) VALUES
                      ('aaaaaaaa-1111-1111-1111-111111111111', '11111111-1111-1111-1111-111111111111', '0.0.1001'),
                      ('bbbbbbbb-2222-2222-2222-222222222222', '22222222-2222-2222-2222-222222222222', '0.0.1002');
                    INSERT INTO kyc_documents (id, user_id, full_name, dob, document_type, document_number, submitted_at) VALUES
                      ('d1111111-1111-1111-1111-111111111111', '11111111-1111-1111-1111-111111111111', 'Old Doc', '1990-01-01', 'NATIONAL_ID', 'ID001', TIMESTAMP '2025-01-01 10:00:00'),
                      ('d2222222-2222-2222-2222-222222222222', '11111111-1111-1111-1111-111111111111', 'New Doc', '1990-01-01', 'NATIONAL_ID', 'ID001', TIMESTAMP '2025-06-01 10:00:00'),
                      ('d3333333-3333-3333-3333-333333333333', '22222222-2222-2222-2222-222222222222', 'Unv Doc', '1991-01-01', 'NATIONAL_ID', 'ID002', TIMESTAMP '2025-07-01 10:00:00');
                    INSERT INTO mints (id, user_id, wallet_id, amount_kes, status, date_initiated, created_at) VALUES
                      (gen_random_uuid(), '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-1111-1111-1111-111111111111', 1000000, 'PENDING', CURRENT_DATE, CURRENT_TIMESTAMP),
                      (gen_random_uuid(), '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-1111-1111-1111-111111111111', 1000000, 'CONFIRMED', CURRENT_DATE, CURRENT_TIMESTAMP),
                      (gen_random_uuid(), '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-1111-1111-1111-111111111111', 1000000, 'MINTED', CURRENT_DATE, CURRENT_TIMESTAMP),
                      (gen_random_uuid(), '11111111-1111-1111-1111-111111111111', 'aaaaaaaa-1111-1111-1111-111111111111', 1000000, 'TRANSFERRED', CURRENT_DATE, CURRENT_TIMESTAMP);
                    INSERT INTO refresh_tokens (id, user_id, token, expiry_date, created_at) VALUES
                      (gen_random_uuid(), '11111111-1111-1111-1111-111111111111', 'plaintext-jwt-token', CURRENT_TIMESTAMP + interval '1 day', CURRENT_TIMESTAMP);
                    INSERT INTO otps (id, email, otp_code, expiry_time, used, created_at) VALUES
                      (gen_random_uuid(), 'verified@legacy.test', '123456', CURRENT_TIMESTAMP + interval '10 minutes', false, CURRENT_TIMESTAMP);
                    """;
            psql(pg, legacySetup);

            Flyway flyway = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                    .baselineOnMigrate(true)
                    .baselineVersion("1")
                    .load();
            flyway.migrate();
            flyway.validate();

            assertThat(queryLong(pg, "SELECT count(*) FROM refresh_tokens")).isZero();
            assertThat(queryLong(pg, "SELECT count(*) FROM otps")).isZero();
            assertThat(queryLong(pg, "SELECT count(*) FROM flyway_schema_history WHERE version = '7' AND success = true")).isEqualTo(1);

            assertThat(queryLong(pg, "SELECT count(*) FROM mints WHERE status = 'PAYMENT_PENDING'")).isEqualTo(2);
            assertThat(queryLong(pg, "SELECT count(*) FROM mints WHERE status = 'MINT_CONFIRMED'")).isEqualTo(1);
            assertThat(queryLong(pg, "SELECT count(*) FROM mints WHERE status = 'COMPLETED'")).isEqualTo(1);

            assertThat(queryLong(pg, "SELECT count(*) FROM wallets WHERE status <> 'PENDING_VERIFICATION' OR verified_at IS NOT NULL")).isZero();
            assertThat(queryLong(pg, "SELECT count(*) FROM users WHERE token_version <> 0")).isZero();
            assertThat(queryLong(pg, """
                    SELECT count(*) FROM pg_constraint c
                    JOIN pg_class t ON t.oid = c.conrelid
                    WHERE t.relname = 'wallets' AND c.contype = 'u'
                      AND array_length(c.conkey, 1) = 1
                    """)).isZero();

            assertThat(queryLong(pg, "SELECT count(*) FROM kyc_cases")).isEqualTo(2);
            assertThat(queryLong(pg, "SELECT count(*) FROM kyc_documents WHERE kyc_case_id IS NULL")).isZero();
            assertThat(queryLong(pg, "SELECT count(*) FROM kyc_documents d JOIN kyc_cases c ON c.id = d.kyc_case_id WHERE d.is_current AND d.status <> c.status")).isZero();
            assertThat(queryLong(pg, """
                    SELECT count(*) FROM (
                        SELECT kyc_case_id FROM kyc_documents WHERE is_current GROUP BY kyc_case_id HAVING count(*) = 1
                    ) one_current
                    """)).isEqualTo(2);
        }
    }

    private void psql(PostgreSQLContainer pg, String sql) throws Exception {
        Process process = new ProcessBuilder(
                "docker", "exec", "-i", pg.getContainerId(),
                "psql", "-U", pg.getUsername(), "-d", pg.getDatabaseName(),
                "-v", "ON_ERROR_STOP=1", "-q", "-f", "-")
                .redirectErrorStream(true)
                .start();
        process.getOutputStream().write(sql.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        byte[] output = process.getInputStream().readAllBytes();
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished || process.exitValue() != 0) {
            throw new IllegalStateException("psql failed: " + new String(output, StandardCharsets.UTF_8));
        }
    }

    private long queryLong(PostgreSQLContainer pg, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
