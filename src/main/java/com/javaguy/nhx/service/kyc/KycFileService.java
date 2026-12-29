package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.response.DownloadUrlResponse;
import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import com.javaguy.nhx.repository.KycDocumentRepository;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class KycFileService {

    private final KycDocumentRepository kycDocumentRepository;
    private final KycAuditEventRepository kycAuditEventRepository;
    private final DocumentStorageService storageService;
    private final KycProperties kycProperties;
    private final Clock clock;

    public KycFileService(KycDocumentRepository kycDocumentRepository,
                          KycAuditEventRepository kycAuditEventRepository,
                          DocumentStorageService storageService,
                          KycProperties kycProperties,
                          Clock clock) {
        this.kycDocumentRepository = kycDocumentRepository;
        this.kycAuditEventRepository = kycAuditEventRepository;
        this.storageService = storageService;
        this.kycProperties = kycProperties;
        this.clock = clock;
    }

    @Transactional
    public StorageObjectContent openForAdmin(UUID documentId, String side, UUID reviewerId) {
        KycDocument doc = findDocument(documentId);
        String objectKey = resolveObjectKey(doc, side);
        StorageObjectContent content = storageService.open(objectKey);
        KycAuditSupport.record(kycAuditEventRepository, clock, doc.getKycCase().getId(), doc.getId(), reviewerId,
                "DOCUMENT_DOWNLOADED", doc.getStatus(), doc.getStatus(), null);
        return content;
    }

    @Transactional
    public StorageObjectContent openForOwner(UUID documentId, String side, UUID userId) {
        KycDocument doc = kycDocumentRepository.findById(documentId)
                .orElseThrow(() -> new ResourceNotFoundException("Document not found"));
        if (doc.getUser() == null || !userId.equals(doc.getUser().getId())) {
            throw new ResourceNotFoundException("Document not found");
        }
        String objectKey = resolveObjectKey(doc, side);
        StorageObjectContent content = storageService.open(objectKey);
        KycAuditSupport.record(kycAuditEventRepository, clock, doc.getKycCase().getId(), doc.getId(), userId,
                "DOCUMENT_DOWNLOADED", doc.getStatus(), doc.getStatus(), null);
        return content;
    }

    @Transactional
    public DownloadUrlResponse createAdminDownloadUrl(UUID documentId, String side, UUID reviewerId) {
        KycDocument doc = findDocument(documentId);
        String objectKey = resolveObjectKey(doc, side);

        Duration requestedTtl = kycProperties.downloadUrlTtl();
        Duration effectiveTtl = requestedTtl.compareTo(Duration.ofMinutes(5)) > 0
                ? Duration.ofMinutes(5) : requestedTtl;

        Optional<URI> external = storageService.createReadUrl(
                objectKey, effectiveTtl, downloadFileName(side, extensionForKey(objectKey)));

        KycAuditSupport.record(kycAuditEventRepository, clock, doc.getKycCase().getId(), doc.getId(), reviewerId,
                "DOWNLOAD_URL_ISSUED", doc.getStatus(), doc.getStatus(), null);

        if (external.isPresent()) {
            return DownloadUrlResponse.builder()
                    .url(external.get().toString())
                    .expiresAt(Instant.now(clock).plus(effectiveTtl))
                    .externalUrl(true)
                    .build();
        }

        return DownloadUrlResponse.builder()
                .url(relativeContentPath(documentId, side))
                .expiresAt(null)
                .externalUrl(false)
                .build();
    }

    public static ResponseEntity<Resource> buildStreamResponse(StorageObjectContent content, String side) {
        String contentType = content.contentType() != null ? content.contentType() : "application/octet-stream";
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(contentType);
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        String extension = switch (contentType.toLowerCase(java.util.Locale.ROOT)) {
            case "image/png" -> ".png";
            case "image/jpeg" -> ".jpg";
            case "application/pdf" -> ".pdf";
            default -> ".bin";
        };
        String filename = "kyc-document-" + (side != null && side.equalsIgnoreCase("back") ? "back" : "front") + extension;
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8)
                .build();

        Resource body = new StreamResource(content.content(), content.sizeBytes(), filename);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(Math.max(0L, content.sizeBytes()))
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, private")
                .body(body);
    }

    private KycDocument findDocument(UUID documentId) {
        return kycDocumentRepository.findById(documentId)
                .orElseThrow(() -> new ResourceNotFoundException("Document not found"));
    }

    private String resolveObjectKey(KycDocument doc, String side) {
        String normalizedSide = normalizeSide(side);
        String key = "front".equals(normalizedSide) ? doc.getDocumentFrontPath() : doc.getDocumentBackPath();
        if (key == null || key.isBlank()) {
            throw new ResourceNotFoundException("Document file not found");
        }
        return key;
    }

    private String normalizeSide(String side) {
        if (side == null) {
            return "front";
        }
        String normalized = side.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalized.equals("front") && !normalized.equals("back")) {
            throw new BadRequestException("side must be either front or back");
        }
        return normalized;
    }

    private String relativeContentPath(UUID documentId, String side) {
        return "/api/admin/kyc/files/" + documentId + "/content?side=" + normalizeSide(side);
    }

    private String downloadFileName(String side, String extension) {
        return "kyc-document-" + normalizeSide(side) + "." + extension;
    }

    private String extensionForKey(String objectKey) {
        String lower = objectKey != null ? objectKey.toLowerCase(java.util.Locale.ROOT) : "";
        if (lower.endsWith(".png")) {
            return "png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "jpg";
        }
        if (lower.endsWith(".pdf")) {
            return "pdf";
        }
        return "bin";
    }

    private static final class StreamResource extends org.springframework.core.io.AbstractResource {
        private final java.io.InputStream inputStream;
        private final long knownLength;
        private final String filename;

        StreamResource(java.io.InputStream inputStream, long knownLength, String filename) {
            this.inputStream = inputStream;
            this.knownLength = knownLength;
            this.filename = filename;
        }

        @Override
        public java.io.InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public long contentLength() {
            return knownLength;
        }

        @Override
        public String getFilename() {
            return filename;
        }

        @Override
        public String getDescription() {
            return "KYC private document stream";
        }
    }
}
