package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.config.properties.OtpProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxCipherTest {

    private final OutboxCipher cipher = new OutboxCipher(
            new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5,
                    "test-pepper-at-least-32-characters-long"));

    @Test
    void encryptThenDecryptReturnsOriginalSecret() {
        String encrypted = cipher.encrypt("123456");
        assertThat(encrypted).doesNotContain("123456");
        assertThat(cipher.decrypt(encrypted)).isEqualTo("123456");
    }

    @Test
    void randomIvProducesDifferentCiphertextsForSamePlaintext() {
        assertThat(cipher.encrypt("123456")).isNotEqualTo(cipher.encrypt("123456"));
    }

    @Test
    void tamperedCiphertextFailsAuthentication() {
        String encrypted = cipher.encrypt("123456");
        char replacement = encrypted.charAt(encrypted.length() - 1) == 'A' ? 'B' : 'A';
        String tampered = encrypted.substring(0, encrypted.length() - 1) + replacement;
        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
    }
}
