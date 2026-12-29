package com.javaguy.nhx.metrics;

import com.javaguy.nhx.model.enums.OutboxStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Component
public class FinancialMetrics {

    private final MeterRegistry registry;

    public FinancialMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordOutboxDelivery(OutboxStatus status) {
        registry.counter("nhx.notification.outbox.deliveries", "status",
                status.name().toLowerCase(Locale.ROOT)).increment();
    }
}
