package com.javaguy.nhx.service.storage;

import com.azure.core.http.rest.Response;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobProperties;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.BlockBlobItem;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

@Service
@Profile("prod")
@Slf4j
public class AzureBlobStorageService implements DocumentStorageService {

    private static final Duration MAX_SAS_TTL = Duration.ofMinutes(5);
    private static final Duration DEFAULT_SAS_TTL = Duration.ofMinutes(2);

    private final BlobContainerClient blobContainerClient;
    private final Clock clock;

    public AzureBlobStorageService(BlobContainerClient blobContainerClient, Clock clock) {
        this.blobContainerClient = blobContainerClient;
        this.clock = clock;
    }

    @Override
    public StoredObject store(String objectKey, InputStream content, long sizeBytes, String contentType, String sha256) {
        try {
            BlobClient blobClient = blobContainerClient.getBlobClient(objectKey);
            BlobHttpHeaders headers = new BlobHttpHeaders()
                    .setContentType(contentType)
                    .setContentDisposition("attachment");
            BlobRequestConditions conditions = new BlobRequestConditions().setIfNoneMatch("*");
            BlobParallelUploadOptions options = new BlobParallelUploadOptions(content, sizeBytes)
                    .setHeaders(headers)
                    .setRequestConditions(conditions);
            Response<BlockBlobItem> response = blobClient.uploadWithResponse(options, Context.NONE);
            String etag = response != null && response.getValue() != null
                    ? response.getValue().getETag()
                    : null;
            return new StoredObject(objectKey, sizeBytes, etag);
        } catch (Exception e) {
            log.warn("Azure blob upload failed for key: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to store document in blob storage", e);
        }
    }

    @Override
    public void delete(String objectKey) {
        try {
            BlobClient blobClient = blobContainerClient.getBlobClient(objectKey);
            blobClient.deleteIfExists();
        } catch (Exception e) {
            log.warn("Azure blob delete failed: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to delete document from blob storage", e);
        }
    }

    @Override
    public StorageObjectContent open(String objectKey) {
        BlobClient blobClient = blobContainerClient.getBlobClient(objectKey);
        BlobProperties properties;
        try {
            properties = blobClient.getProperties();
        } catch (Exception e) {
            throw translateOpenFailure("Failed to read blob properties", e);
        }
        try {
            InputStream stream = blobClient.openInputStream();
            String contentType = properties.getContentType() != null
                    ? properties.getContentType() : "application/octet-stream";
            return new StorageObjectContent(stream, contentType, properties.getBlobSize());
        } catch (Exception e) {
            throw translateOpenFailure("Failed to open blob stream", e);
        }
    }

    @Override
    public Optional<URI> createReadUrl(String objectKey, Duration ttl, String downloadFilename) {
        try {
            Duration effective = ttl == null || ttl.isZero() || ttl.isNegative() ? DEFAULT_SAS_TTL : ttl;
            if (effective.compareTo(MAX_SAS_TTL) > 0) {
                effective = MAX_SAS_TTL;
            }
            OffsetDateTime now = OffsetDateTime.now(clock);
            OffsetDateTime expiry = now.plus(effective);

            BlobServiceSasSignatureValues sasValues =
                    new BlobServiceSasSignatureValues(expiry, BlobSasPermission.parse("r"))
                            .setStartTime(now.minusMinutes(5))
                            .setContentDisposition(buildContentDisposition(downloadFilename));

            BlobClient blobClient = blobContainerClient.getBlobClient(objectKey);
            String sasToken = blobClient.generateSas(sasValues);
            String sasUrl = blobClient.getBlobUrl() + "?" + sasToken;
            return Optional.of(URI.create(sasUrl));
        } catch (Exception e) {
            log.warn("Failed to generate blob read SAS: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to create download URL", e);
        }
    }

    private RuntimeException translateOpenFailure(String operation, Exception e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof BlobStorageException bse && bse.getStatusCode() == 404) {
                return new ResourceNotFoundException("Document file not found");
            }
            current = current.getCause();
        }
        log.warn("{}: {}", operation, e.getClass().getSimpleName());
        return new StorageException(operation, e);
    }

    private String buildContentDisposition(String downloadFilename) {
        if (downloadFilename == null || downloadFilename.isBlank()) {
            return "attachment";
        }
        String safe = downloadFilename.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.length() > 120) {
            safe = safe.substring(safe.length() - 120);
        }
        return "attachment; filename=\"" + safe + "\"";
    }
}
