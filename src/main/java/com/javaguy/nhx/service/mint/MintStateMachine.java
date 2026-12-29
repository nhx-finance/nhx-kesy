package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

@Component
public class MintStateMachine {

    private static final Map<MintStatus, Set<MintStatus>> TRANSITIONS = new EnumMap<>(MintStatus.class);

    static {
        TRANSITIONS.put(MintStatus.REQUESTED, EnumSet.of(
                MintStatus.PAYMENT_PENDING, MintStatus.REJECTED, MintStatus.FAILED));
        TRANSITIONS.put(MintStatus.PAYMENT_PENDING, EnumSet.of(
                MintStatus.PAYMENT_CONFIRMED, MintStatus.REJECTED, MintStatus.FAILED,
                MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.PAYMENT_CONFIRMED, EnumSet.of(
                MintStatus.APPROVED, MintStatus.REJECTED, MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.APPROVED, EnumSet.of(
                MintStatus.MINT_SUBMITTED, MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.MINT_SUBMITTED, EnumSet.of(
                MintStatus.MINT_CONFIRMED, MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.MINT_CONFIRMED, EnumSet.of(
                MintStatus.TRANSFER_SUBMITTED, MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.TRANSFER_SUBMITTED, EnumSet.of(
                MintStatus.COMPLETED, MintStatus.RECONCILIATION_REQUIRED));
        TRANSITIONS.put(MintStatus.RECONCILIATION_REQUIRED, EnumSet.of(
                MintStatus.PAYMENT_PENDING, MintStatus.PAYMENT_CONFIRMED, MintStatus.MINT_CONFIRMED,
                MintStatus.COMPLETED, MintStatus.FAILED));
        TRANSITIONS.put(MintStatus.REJECTED, EnumSet.noneOf(MintStatus.class));
        TRANSITIONS.put(MintStatus.FAILED, EnumSet.noneOf(MintStatus.class));
        TRANSITIONS.put(MintStatus.COMPLETED, EnumSet.noneOf(MintStatus.class));
    }

    public boolean canTransition(MintStatus from, MintStatus to) {
        if (from == null || to == null) {
            return false;
        }
        return TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public Set<MintStatus> allowedTargets(MintStatus from) {
        return from == null ? Set.of() : Set.copyOf(TRANSITIONS.getOrDefault(from, Set.of()));
    }

    public void validate(MintStatus from, MintStatus to) {
        if (!canTransition(from, to)) {
            throw new InvalidMintStatusTransitionException(
                    "Mint status transition not allowed: " + from + " -> " + to);
        }
    }

    public Mint transition(Mint mint, MintStatus target) {
        MintStatus from = mint.getStatus();
        validate(from, target);
        mint.setStatus(target);
        return mint;
    }
}
