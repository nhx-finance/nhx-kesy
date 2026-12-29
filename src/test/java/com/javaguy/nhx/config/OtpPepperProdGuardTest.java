package com.javaguy.nhx.config;

import com.javaguy.nhx.config.properties.OtpProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpPepperProdGuardTest {

    @Test
    void prodGuardRejectsDefaultDevPepperAndAcceptsStrongPepper() {
        assertThatThrownBy(() -> new OtpPepperProdGuard(
                new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5, "")))
                .isInstanceOf(IllegalStateException.class);

        assertThatCode(() -> new OtpPepperProdGuard(
                new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5,
                        "prod-pepper-0123456789abcdef0123456789"))).doesNotThrowAnyException();
    }
}
