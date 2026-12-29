package com.javaguy.nhx.repository;

import com.javaguy.nhx.BaseIntegrationTest;
import com.javaguy.nhx.model.entity.NewsletterSubscriber;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class NewsletterSubscriberRepositoryTest extends BaseIntegrationTest {

    @Autowired
    private NewsletterSubscriberRepository newsletterSubscriberRepository;

    @BeforeEach
    void clean() {
        newsletterSubscriberRepository.deleteAll();
    }

    @Test
    void findByEmail_ExistingEmail_ReturnsSubscriber() {
        NewsletterSubscriber subscriber = new NewsletterSubscriber();
        subscriber.setEmail("test@example.com");
        newsletterSubscriberRepository.save(subscriber);

        Optional<NewsletterSubscriber> foundSubscriber = newsletterSubscriberRepository.findByEmail("test@example.com");

        assertTrue(foundSubscriber.isPresent());
        assertEquals("test@example.com", foundSubscriber.get().getEmail());
    }

    @Test
    void findByEmail_NonExistingEmail_ReturnsEmpty() {
        Optional<NewsletterSubscriber> foundSubscriber = newsletterSubscriberRepository
                .findByEmail("nonexistent@example.com");

        assertFalse(foundSubscriber.isPresent());
    }

    @Test
    void save_NewSubscriber_PersistsSuccessfully() {
        NewsletterSubscriber newSubscriber = new NewsletterSubscriber();
        newSubscriber.setEmail("new@example.com");

        NewsletterSubscriber savedSubscriber = newsletterSubscriberRepository.save(newSubscriber);

        assertNotNull(savedSubscriber.getId());
        assertEquals("new@example.com", savedSubscriber.getEmail());
        assertNotNull(savedSubscriber.getSubscribedAt());
    }
}
