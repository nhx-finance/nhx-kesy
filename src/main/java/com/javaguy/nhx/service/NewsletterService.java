package com.javaguy.nhx.service;

import com.javaguy.nhx.model.entity.NewsletterSubscriber;
import com.javaguy.nhx.repository.NewsletterSubscriberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import com.javaguy.nhx.exception.custom.ConflictException;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
@RequiredArgsConstructor
@Slf4j
public class NewsletterService {

    private final NewsletterSubscriberRepository newsletterSubscriberRepository;

    @Transactional
    public void subscribe(String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (newsletterSubscriberRepository.findByEmail(normalized).isPresent()) {
            log.warn("Duplicate newsletter subscription attempt");
            throw new ConflictException("Email is already subscribed to the newsletter.");
        }

        NewsletterSubscriber subscriber = new NewsletterSubscriber();
        subscriber.setEmail(normalized);
        newsletterSubscriberRepository.save(subscriber);
        log.info("Newsletter subscription created");
    }
}
