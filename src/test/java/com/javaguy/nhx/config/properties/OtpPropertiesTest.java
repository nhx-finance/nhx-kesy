package com.javaguy.nhx.config.properties;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpPropertiesTest {

    @Test
    void shortNonBlankPepperFailsFastInsteadOfUsingKnownDevDefault() {
        assertThatThrownBy(() -> new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5, "short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 32 characters");
    }

    @Test
    void blankPepperUsesLocalDefaultAndStrongPepperKept() {
        OtpProperties fallback = new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5, "  ");
        assertThat(fallback.hashPepper()).hasSizeGreaterThanOrEqualTo(32);

        String strong = "0123456789abcdef0123456789abcdef";
        assertThat(new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5, strong).hashPepper())
                .isEqualTo(strong);
    }
}
