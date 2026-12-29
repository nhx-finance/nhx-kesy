package com.javaguy.nhx.config;

import com.javaguy.nhx.config.properties.OtpProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
public class OtpPepperProdGuard {

    private static final String DEFAULT_DEV_PEPPER = "local-dev-only-otp-pepper-change-in-production";

    public OtpPepperProdGuard(OtpProperties properties) {
        String pepper = properties.hashPepper();
        if (pepper == null || pepper.length() < 32 || DEFAULT_DEV_PEPPER.equals(pepper)) {
            throw new IllegalStateException(
                    "Production OTP hash pepper must be non-blank, >=32 characters, and not the local dev default");
        }
    }
}
