package com.javaguy.nhx.service.storage;

import com.javaguy.nhx.exception.custom.StorageException;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

public interface DocumentStorageService {
    StoredObject store(String objectKey, InputStream content, long sizeBytes, String contentType, String sha256)
            throws StorageException;

    void delete(String objectKey) throws StorageException;

    StorageObjectContent open(String objectKey) throws StorageException;

    Optional<URI> createReadUrl(String objectKey, Duration ttl, String downloadFilename) throws StorageException;
}
