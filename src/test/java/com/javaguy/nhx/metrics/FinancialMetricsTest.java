package com.javaguy.nhx.metrics;

import com.javaguy.nhx.model.enums.OutboxStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FinancialMetricsTest {

    @Test
    void recordsTaggedOutboxDeliveryCounters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FinancialMetrics metrics = new FinancialMetrics(registry);

        metrics.recordOutboxDelivery(OutboxStatus.SENT);
        metrics.recordOutboxDelivery(OutboxStatus.DEAD);
        metrics.recordOutboxDelivery(OutboxStatus.SENT);

        assertThat(registry.get("nhx.notification.outbox.deliveries").tag("status", "sent").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("nhx.notification.outbox.deliveries").tag("status", "dead").counter().count())
                .isEqualTo(1.0);
    }
}
