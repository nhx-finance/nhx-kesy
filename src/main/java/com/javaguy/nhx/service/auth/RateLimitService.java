package com.javaguy.nhx.service.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class RateLimitService {

    private static final int MAX_IP_FAILURES = 30;
    private static final int MAX_EMAIL_IP_FAILURES = 5;
    private static final int MAX_PUBLIC_FLOW_REQUESTS_PER_WINDOW = 30;

    private final Cache<String, AtomicInteger> loginIpFailures = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumSize(100_000)
            .build();
    private final Cache<String, AtomicInteger> loginEmailIpFailures = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10))
            .maximumSize(100_000)
            .build();
    private final Cache<String, AtomicInteger> publicEmailFlowRequests = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumSize(100_000)
            .build();

    public void checkLoginAllowed(String email, String clientIp) {
        String ipKey = normalizeIp(clientIp);
        AtomicInteger ipCount = loginIpFailures.getIfPresent(ipKey);
        AtomicInteger emailIpCount = loginEmailIpFailures.getIfPresent(emailKey(email, ipKey));

        if ((ipCount != null && ipCount.get() >= MAX_IP_FAILURES)
                || (emailIpCount != null && emailIpCount.get() >= MAX_EMAIL_IP_FAILURES)) {
            throw new TooManyRequestsException("Too many login attempts. Please try again later");
        }
    }

    public void recordLoginFailure(String email, String clientIp) {
        String ipKey = normalizeIp(clientIp);
        loginIpFailures.get(ipKey, k -> new AtomicInteger(0)).incrementAndGet();
        loginEmailIpFailures.get(emailKey(email, ipKey), k -> new AtomicInteger(0)).incrementAndGet();
    }

    public void resetLoginAttempts(String email, String clientIp) {
        String ipKey = normalizeIp(clientIp);
        loginEmailIpFailures.invalidate(emailKey(email, ipKey));
    }

    public void checkPublicEmailFlowAllowed(String clientIp) {
        String ipKey = normalizeIp(clientIp);
        int count = publicEmailFlowRequests.get(ipKey, k -> new AtomicInteger(0)).incrementAndGet();
        if (count > MAX_PUBLIC_FLOW_REQUESTS_PER_WINDOW) {
            throw new TooManyRequestsException("Too many requests. Please try again later");
        }
    }

    private String emailKey(String email, String ipKey) {
        String normalizedEmail = email == null ? "" : email.toLowerCase(Locale.ROOT).trim();
        return normalizedEmail + "|" + ipKey;
    }

    private String normalizeIp(String clientIp) {
        return StringUtils.hasText(clientIp) ? clientIp.trim() : "unknown";
    }
}
