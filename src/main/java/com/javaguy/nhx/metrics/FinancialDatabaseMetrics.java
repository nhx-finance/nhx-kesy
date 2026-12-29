package com.javaguy.nhx.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class FinancialDatabaseMetrics implements MeterBinder {

    private final JdbcTemplate jdbcTemplate;

    public FinancialDatabaseMetrics(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        gauge(registry, "nhx.mint.pending", "Mint requests awaiting payment or approval",
                "SELECT count(*) FROM mints WHERE status IN ('REQUESTED', 'PAYMENT_PENDING', 'PAYMENT_CONFIRMED', 'APPROVED')");
        gauge(registry, "nhx.mint.in_flight", "Mint requests submitted to chain with pending confirmation",
                "SELECT count(*) FROM mints WHERE status IN ('MINT_SUBMITTED', 'TRANSFER_SUBMITTED')");
        gauge(registry, "nhx.mint.reconciliation_required", "Mint requests held for manual reconciliation",
                "SELECT count(*) FROM mints WHERE status = 'RECONCILIATION_REQUIRED'");
        gauge(registry, "nhx.notification.outbox.pending", "Outbox notifications awaiting delivery",
                "SELECT count(*) FROM notification_outbox WHERE status IN ('PENDING', 'PROCESSING')");
        gauge(registry, "nhx.notification.outbox.dead", "Outbox notifications dead-lettered after max attempts",
                "SELECT count(*) FROM notification_outbox WHERE status = 'DEAD'");
    }

    private void gauge(MeterRegistry registry, String name, String description, String sql) {
        Gauge.builder(name, jdbcTemplate, jt -> count(jt, sql))
                .description(description)
                .register(registry);
    }

    private double count(JdbcTemplate template, String sql) {
        try {
            Long value = template.queryForObject(sql, Long.class);
            return value != null ? value.doubleValue() : 0.0;
        } catch (DataAccessException e) {
            return Double.NaN;
        }
    }
}
