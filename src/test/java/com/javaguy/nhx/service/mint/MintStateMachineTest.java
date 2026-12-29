package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class MintStateMachineTest {

    private final MintStateMachine stateMachine = new MintStateMachine();

    static Stream<Arguments> allowedPairs() {
        return Stream.of(
                "REQUESTED,PAYMENT_PENDING", "REQUESTED,REJECTED", "REQUESTED,FAILED",
                "PAYMENT_PENDING,PAYMENT_CONFIRMED", "PAYMENT_PENDING,REJECTED",
                "PAYMENT_PENDING,FAILED", "PAYMENT_PENDING,RECONCILIATION_REQUIRED",
                "PAYMENT_CONFIRMED,APPROVED", "PAYMENT_CONFIRMED,REJECTED",
                "PAYMENT_CONFIRMED,RECONCILIATION_REQUIRED",
                "APPROVED,MINT_SUBMITTED", "APPROVED,RECONCILIATION_REQUIRED",
                "MINT_SUBMITTED,MINT_CONFIRMED", "MINT_SUBMITTED,RECONCILIATION_REQUIRED",
                "MINT_CONFIRMED,TRANSFER_SUBMITTED", "MINT_CONFIRMED,RECONCILIATION_REQUIRED",
                "TRANSFER_SUBMITTED,COMPLETED", "TRANSFER_SUBMITTED,RECONCILIATION_REQUIRED",
                "RECONCILIATION_REQUIRED,PAYMENT_PENDING", "RECONCILIATION_REQUIRED,PAYMENT_CONFIRMED",
                "RECONCILIATION_REQUIRED,MINT_CONFIRMED",
                "RECONCILIATION_REQUIRED,COMPLETED", "RECONCILIATION_REQUIRED,FAILED"
        ).map(line -> {
            String[] parts = line.split(",");
            return Arguments.of(parts[0], parts[1]);
        });
    }

    @ParameterizedTest
    @MethodSource("allowedPairs")
    void allowsEverySpecifiedTransition(String fromName, String toName) {
        MintStatus from = MintStatus.valueOf(fromName);
        MintStatus to = MintStatus.valueOf(toName);
        assertTrue(stateMachine.canTransition(from, to));
        Mint mint = Mint.builder().status(from).build();
        stateMachine.transition(mint, to);
        assertEquals(to, mint.getStatus());
    }

    @Test
    void coversAllEnumConstants() {
        assertEquals(MintStatus.values().length, 11);
        assertEquals(MintStatus.valueOf("REQUESTED"), MintStatus.REQUESTED);
    }

    @ParameterizedTest
    @CsvSource({
            "COMPLETED,REQUESTED", "COMPLETED,PAYMENT_PENDING", "COMPLETED,MINT_CONFIRMED",
            "FAILED,COMPLETED", "FAILED,TRANSFER_SUBMITTED", "FAILED,PAYMENT_PENDING",
            "REJECTED,PAYMENT_PENDING", "REJECTED,APPROVED",
            "MINT_SUBMITTED,FAILED", "TRANSFER_SUBMITTED,FAILED",
            "PAYMENT_PENDING,APPROVED", "PAYMENT_PENDING,COMPLETED", "PAYMENT_PENDING,MINT_SUBMITTED",
            "PAYMENT_CONFIRMED,COMPLETED", "PAYMENT_CONFIRMED,MINT_SUBMITTED", "PAYMENT_CONFIRMED,MINT_CONFIRMED",
            "REQUESTED,APPROVED", "REQUESTED,MINT_SUBMITTED", "APPROVED,MINT_CONFIRMED",
            "APPROVED,COMPLETED", "MINT_CONFIRMED,COMPLETED"
    })
    void rejectsDangerousIllegalTransitions(MintStatus from, MintStatus to) {
        assertFalse(stateMachine.canTransition(from, to));
        Mint mint = Mint.builder().status(from).build();
        InvalidMintStatusTransitionException ex = assertThrows(InvalidMintStatusTransitionException.class,
                () -> stateMachine.transition(mint, to));
        assertEquals(from, mint.getStatus());
        assertEquals("MINT_INVALID_TRANSITION", ex.getCode());
        assertEquals(409, ex.getStatus().value());
    }

    @ParameterizedTest
    @EnumSource(value = MintStatus.class, names = {"REJECTED", "FAILED", "COMPLETED"})
    void terminalStatesHaveNoOutgoingTransitions(MintStatus terminal) {
        assertTrue(stateMachine.allowedTargets(terminal).isEmpty());
        for (MintStatus target : MintStatus.values()) {
            assertFalse(stateMachine.canTransition(terminal, target));
        }
    }

    @Test
    void reconcileRequiredNeverTargetsItself() {
        Set<MintStatus> targets = stateMachine.allowedTargets(MintStatus.RECONCILIATION_REQUIRED);
        assertFalse(targets.contains(MintStatus.RECONCILIATION_REQUIRED));
        assertFalse(targets.contains(MintStatus.REJECTED));
        assertEquals(5, targets.size());
        assertFalse(targets.contains(MintStatus.APPROVED));
        assertFalse(targets.contains(MintStatus.MINT_SUBMITTED));
        assertFalse(targets.contains(MintStatus.TRANSFER_SUBMITTED));
    }
}
