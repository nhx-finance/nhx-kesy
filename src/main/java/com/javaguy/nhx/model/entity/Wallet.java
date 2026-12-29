package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.WalletStatus;
import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "wallets", uniqueConstraints = {
        @UniqueConstraint(name = "uk_wallets_address_network", columnNames = {"wallet_address", "network"})
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class Wallet {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "wallet_address", nullable = false, length = 64)
    private String walletAddress;

    @Column(nullable = false, length = 40)
    private String network;

    @Column(name = "public_key", length = 256)
    private String publicKey;

    @Column(name = "key_type", length = 16)
    private String keyType;

    @Enumerated(EnumType.STRING)
    @Builder.Default
    @Column(nullable = false, length = 32)
    private WalletStatus status = WalletStatus.PENDING_VERIFICATION;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Version
    @Builder.Default
    @Column(nullable = false)
    private long version = 0L;

    public boolean isVerified() {
        return status == WalletStatus.ACTIVE && verifiedAt != null;
    }
}
