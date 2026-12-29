package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.response.DownloadUrlResponse;
import com.javaguy.nhx.model.entity.KycCase;
import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import com.javaguy.nhx.repository.KycDocumentRepository;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KycFileServiceTest {

    @Mock private KycDocumentRepository kycDocumentRepository;
    @Mock private KycAuditEventRepository kycAuditEventRepository;
    @Mock private DocumentStorageService storageService;

    private Clock clock;
    private KycFileService fileService;
    private KycDocument doc;
    private UUID ownerId;
    private UUID reviewerId;

    @BeforeEach
    void setUp() {
        clock = KycTestFixtures.fixedClock();
        KycProperties properties = new KycProperties(null, null, null, null, Duration.ofMinutes(2));
        fileService = new KycFileService(kycDocumentRepository, kycAuditEventRepository,
                storageService, properties, clock);

        ownerId = UUID.randomUUID();
        reviewerId = UUID.randomUUID();
        UUID caseId = UUID.randomUUID();
        User user = User.builder().id(ownerId).build();
        KycCase kc = KycCase.builder().id(caseId).user(user).build();
        doc = KycDocument.builder()
                .id(UUID.randomUUID()).user(user).kycCase(kc)
                .documentFrontPath("kyc/c/s/front.png")
                .documentBackPath("kyc/c/s/back.png")
                .status(KycStatus.SUBMITTED)
                .build();
    }

    @Test
    void adminContentOpensStreamWithAuditAndSafeHeaders() throws Exception {
        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.of(doc));
        byte[] payload = KycTestFixtures.png(5);
        when(storageService.open("kyc/c/s/front.png")).thenReturn(
                new StorageObjectContent(new ByteArrayInputStream(payload), "image/png", payload.length));

        StorageObjectContent content = fileService.openForAdmin(doc.getId(), "front", reviewerId);
        ResponseEntity<Resource> response = KycFileService.buildStreamResponse(content, "front");

        assertEquals(200, response.getStatusCode().value());
        assertEquals("image/png", response.getHeaders().getContentType().toString());
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
        assertEquals("no-store, private", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        assertTrue(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).startsWith("attachment"));
        assertEquals(payload.length, response.getHeaders().getContentLength());
        assertArrayEquals(payload, response.getBody().getInputStream().readAllBytes());

        verify(kycAuditEventRepository).save(argThat(e -> e.getAction().equals("DOCUMENT_DOWNLOADED")
                && e.getActorUserId().equals(reviewerId) && e.getKycDocumentId().equals(doc.getId())));
    }

    @Test
    void ownerDownloadForNonOwnerReturns404WithoutOpeningStorage() {
        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.of(doc));

        assertThrows(ResourceNotFoundException.class, () ->
                fileService.openForOwner(doc.getId(), "front", UUID.randomUUID()));

        verify(storageService, never()).open(anyString());
        verifyNoInteractions(kycAuditEventRepository);
    }

    @Test
    void missingFileOrInvalidSideRejected() {
        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () ->
                fileService.openForAdmin(doc.getId(), "front", reviewerId));

        KycDocument passportOnly = KycDocument.builder().id(UUID.randomUUID())
                .kycCase(doc.getKycCase()).user(doc.getUser())
                .documentFrontPath("kyc/c/s/front.png").documentBackPath(null).build();
        when(kycDocumentRepository.findById(passportOnly.getId())).thenReturn(Optional.of(passportOnly));
        assertThrows(ResourceNotFoundException.class, () ->
                fileService.openForAdmin(passportOnly.getId(), "back", reviewerId));

        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.of(doc));
        assertThrows(BadRequestException.class, () ->
                fileService.openForAdmin(doc.getId(), "../../etc/passwd", reviewerId));
    }

    @Test
    void azureStyleExternalReadUrlReturnsExpiryAndUrl() {
        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.of(doc));
        URI sas = URI.create("https://acct.blob.core.windows.net/c/key?sig=mock");
        when(storageService.createReadUrl(eq("kyc/c/s/front.png"), eq(Duration.ofMinutes(2)), anyString()))
                .thenReturn(Optional.of(sas));

        DownloadUrlResponse response = fileService.createAdminDownloadUrl(doc.getId(), "front", reviewerId);

        assertTrue(response.externalUrl());
        assertEquals(sas.toString(), response.url());
        assertEquals(Instant.parse("2026-06-15T12:02:00Z"), response.expiresAt());
        verify(kycAuditEventRepository).save(argThat(e -> e.getAction().equals("DOWNLOAD_URL_ISSUED")));
    }

    @Test
    void localStorageFallsBackToAuthenticatedRelativeContentUrl() {
        when(kycDocumentRepository.findById(doc.getId())).thenReturn(Optional.of(doc));
        when(storageService.createReadUrl(anyString(), any(), anyString())).thenReturn(Optional.empty());

        DownloadUrlResponse response = fileService.createAdminDownloadUrl(doc.getId(), "back", reviewerId);

        assertFalse(response.externalUrl());
        assertNull(response.expiresAt());
        assertEquals("/api/admin/kyc/files/" + doc.getId() + "/content?side=back", response.url());
        assertFalse(response.url().startsWith("http"));
    }
}
