package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.metrics.FinancialMetrics;
import com.javaguy.nhx.model.enums.OutboxStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(prefix = "app.outbox", name = "enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class NotificationOutboxRelay {

    private final OutboxRelayTransactions transactions;
    private final OutboxEmailSender emailSender;
    private final FinancialMetrics financialMetrics;

    @Autowired
    public NotificationOutboxRelay(OutboxRelayTransactions transactions, OutboxEmailSender emailSender,
                                   FinancialMetrics financialMetrics) {
        this.transactions = transactions;
        this.emailSender = emailSender;
        this.financialMetrics = financialMetrics;
    }

    public NotificationOutboxRelay(OutboxRelayTransactions transactions, OutboxEmailSender emailSender) {
        this(transactions, emailSender, null);
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval:5s}")
    public void poll() {
        processBatch();
    }

    public void processBatch() {
        List<NotificationOutbox> batch = transactions.claimBatch();
        for (NotificationOutbox item : batch) {
            try {
                emailSender.send(item);
                transactions.markSent(item.getId());
                if (financialMetrics != null) {
                    financialMetrics.recordOutboxDelivery(OutboxStatus.SENT);
                }
            } catch (Exception e) {
                log.warn("Outbox delivery failed id={} type={} reason={}", item.getId(), item.getEventType(),
                        e.getClass().getSimpleName());
                OutboxStatus status = transactions.markFailure(item.getId(), e.getClass().getSimpleName());
                if (financialMetrics != null) {
                    financialMetrics.recordOutboxDelivery(status);
                }
            }
        }
    }
}
