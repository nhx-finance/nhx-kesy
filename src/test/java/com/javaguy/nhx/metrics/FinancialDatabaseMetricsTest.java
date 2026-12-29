package com.javaguy.nhx.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class FinancialDatabaseMetricsTest {

    @Test
    void gaugesExposeCountsAndReturnNaNOnDatabaseFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(2L);
        when(jdbc.queryForObject(contains("notification_outbox WHERE status = 'DEAD'"), eq(Long.class))).thenReturn(3L);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new FinancialDatabaseMetrics(jdbc).bindTo(registry);

        assertThat(registry.get("nhx.notification.outbox.dead").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("nhx.mint.pending").gauge().value()).isEqualTo(2.0);

        SimpleMeterRegistry failingRegistry = new SimpleMeterRegistry();
        JdbcTemplate failingJdbc = mock(JdbcTemplate.class);
        when(failingJdbc.queryForObject(anyString(), eq(Long.class)))
                .thenThrow(new DataAccessResourceFailureException("down"));
        new FinancialDatabaseMetrics(failingJdbc).bindTo(failingRegistry);

        assertThat(failingRegistry.get("nhx.mint.pending").gauge().value()).isNaN();
    }
}
