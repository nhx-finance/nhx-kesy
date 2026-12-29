package com.javaguy.nhx.exception.custom;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CustomExceptionsTest {

    @ParameterizedTest
    @MethodSource("exceptions")
    void everyDomainExceptionCarriesExpectedStatusAndStableCode(BaseException ex, HttpStatus expectedStatus) {
        assertThat(ex.getStatus()).isEqualTo(expectedStatus);
        assertThat(ex.getMessage()).isEqualTo("test failure");
        assertThat(ex.getCode()).matches("^[A-Z][A-Z0-9_]+$");
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> exceptions() {
        List<BaseException> all = List.of(
                new AccountDisabledException("test failure"),
                new BadRequestException("test failure"),
                new ConflictException("test failure"),
                new EmailNotVerifiedException("test failure"),
                new ForbiddenException("test failure"),
                new InternalServerException("test failure"),
                new InvalidDocumentException("test failure"),
                new InvalidMintAmountException("test failure"),
                new InvalidMintStatusTransitionException("test failure"),
                new KycNotVerifiedException("test failure"),
                new ResourceNotFoundException("test failure"),
                new ServiceUnavailableException("test failure"),
                new StorageException("test failure"),
                new TooManyRequestsException("test failure"),
                new UnauthorizedException("test failure"),
                new ValidationException("test failure"),
                new WalletAlreadyWhitelistedException("test failure"),
                new WalletMismatchException("test failure"),
                new WalletNotVerifiedException("test failure"),
                new BaseException("test failure", HttpStatus.UNPROCESSABLE_ENTITY));
        return all.stream().map(ex -> org.junit.jupiter.params.provider.Arguments.of(ex, ex.getStatus()));
    }

    @org.junit.jupiter.api.Test
    void causeConstructorsPreserveCause() {
        RuntimeException cause = new RuntimeException("root");
        assertThat(new BadRequestException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new StorageException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new InternalServerException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new UnauthorizedException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new ForbiddenException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new ValidationException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new ResourceNotFoundException("test failure", cause).getCause()).isSameAs(cause);
        assertThat(new ConflictException("test failure", cause).getCause()).isSameAs(cause);
    }

    @org.junit.jupiter.api.Test
    void kycNotVerifiedAndValidationCodesAreExplicit() {
        assertThat(new KycNotVerifiedException("x").getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(new ValidationException("x").getCode()).isEqualTo("VALIDATION_FAILED");
        assertThat(new ValidationException("x", new RuntimeException()).getCode()).isEqualTo("VALIDATION_FAILED");
        RuntimeException cause = new RuntimeException("io");
        assertThat(new SdkAmbiguousOutcomeException("unknown", cause).getCause()).isSameAs(cause);
        assertThat(new SdkDefinitiveRejectionException(400, "rejected", cause).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(new StorageException("x").getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
