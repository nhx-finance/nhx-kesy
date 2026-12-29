package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.Arrays;

@Configuration
public class KycScannerConfig {

    @Bean
    @ConditionalOnMissingBean(MalwareScanner.class)
    public MalwareScanner passThroughMalwareScanner(KycProperties properties, Environment environment) {
        boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        if (prod && !properties.allowUnscanned()) {
            throw new IllegalStateException(
                    "Production requires a MalwareScanner bean (ClamAV/Defender); "
                            + "pass-through requires explicit app.kyc.allow-unscanned=true opt-in");
        }
        return new PassThroughMalwareScanner();
    }
}
