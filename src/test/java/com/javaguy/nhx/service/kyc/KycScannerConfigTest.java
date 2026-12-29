package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KycScannerConfigTest {

    @Test
    void prodWithoutRealScannerFailsStartupUnlessExplicitlyOptedIn() {
        KycScannerConfig config = new KycScannerConfig();
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");

        assertThatThrownBy(() -> config.passThroughMalwareScanner(
                new KycProperties(null, null, null, null, null, false), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MalwareScanner");

        MalwareScanner optedIn = config.passThroughMalwareScanner(
                new KycProperties(null, null, null, null, null, true), prod);
        assertThat(optedIn).isInstanceOf(PassThroughMalwareScanner.class);
    }

    @Test
    void nonProdAllowsDefaultPassThroughForLocalAndTests() {
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        assertThat(new KycScannerConfig().passThroughMalwareScanner(KycTestFixtures.defaultProperties(), dev))
                .isInstanceOf(PassThroughMalwareScanner.class);
    }
}
