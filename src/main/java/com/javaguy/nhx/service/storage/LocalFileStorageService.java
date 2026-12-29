package com.javaguy.nhx.service.storage;

import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Optional;

@Service
@Profile({"dev", "local", "test"})
@Slf4j
public class LocalFileStorageService implements DocumentStorageService {

    private final Path baseDir;
    private final Path baseRealPath;

    @org.springframework.beans.factory.annotation.Autowired
    public LocalFileStorageService(com.javaguy.nhx.config.properties.LocalStorageProperties properties) {
        this(properties.basePath());
    }

    public LocalFileStorageService(String basePath) {
        try {
            this.baseDir = Path.of(basePath).toAbsolutePath().normalize();
            Files.createDirectories(this.baseDir);
            this.baseRealPath = this.baseDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new StorageException("Failed to initialize local document storage", e);
        }
    }

    @Override
    public StoredObject store(String objectKey, InputStream content, long sizeBytes, String contentType, String sha256) {
        Path target = resolveContained(objectKey);
        Path temp = null;
        try {
            if (content == null) {
                throw new StorageException("Document content is required");
            }
            Path targetDir = target.getParent();
            ensureRealParentContained(targetDir);
            Files.createDirectories(targetDir);
            ensureRealParentContained(targetDir);

            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new StorageException("Storage object already exists");
            }

            temp = Files.createTempFile(targetDir, ".upload-", ".tmp");
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException e) {
                log.debug("POSIX permissions unavailable for local storage temp file");
            }

            long copied;
            try (InputStream in = content; OutputStream out = Files.newOutputStream(temp)) {
                copied = in.transferTo(out);
            }
            if (sizeBytes >= 0 && copied != sizeBytes) {
                throw new StorageException("Stored object size mismatch");
            }

            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target);
            }
            temp = null;
            return new StoredObject(objectKey, copied, null);
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to store document locally: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to store document", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    log.warn("Failed to clean temporary storage file");
                }
            }
        }
    }

    @Override
    public void delete(String objectKey) {
        Path target = resolveContained(objectKey);
        try {
            ensureRealParentContained(target.getParent());
            Files.deleteIfExists(target);
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to delete local document: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to delete document", e);
        }
    }

    @Override
    public StorageObjectContent open(String objectKey) {
        Path target = resolveContained(objectKey);
        try {
            ensureRealParentContained(target.getParent());
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new ResourceNotFoundException("Document file not found");
            }
            long size = Files.size(target);
            String contentType = contentTypeFor(objectKey);
            return new StorageObjectContent(Files.newInputStream(target), contentType, size);
        } catch (ResourceNotFoundException | StorageException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to open local document: {}", e.getClass().getSimpleName());
            throw new StorageException("Failed to open document", e);
        }
    }

    @Override
    public Optional<URI> createReadUrl(String objectKey, Duration ttl, String downloadFilename) {
        return Optional.empty();
    }

    private Path resolveContained(String objectKey) {
        if (objectKey == null || objectKey.isBlank()
                || objectKey.startsWith("/")
                || objectKey.contains("\\")
                || objectKey.contains("..")) {
            throw new StorageException("Invalid storage object key");
        }
        Path keyPath;
        try {
            keyPath = Path.of(objectKey);
        } catch (Exception e) {
            throw new StorageException("Invalid storage object key");
        }
        if (keyPath.isAbsolute()) {
            throw new StorageException("Invalid storage object key");
        }
        for (Path segment : keyPath) {
            if (segment.toString().isEmpty() || segment.toString().equals(".")) {
                throw new StorageException("Invalid storage object key");
            }
        }
        Path resolved = baseDir.resolve(objectKey).normalize();
        if (!resolved.startsWith(baseDir) || resolved.equals(baseDir)) {
            throw new StorageException("Invalid storage object key");
        }
        return resolved;
    }

    private void ensureRealParentContained(Path parent) {
        Path existing = parent;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new StorageException("Invalid storage object key");
        }
        try {
            if (!existing.toRealPath().startsWith(baseRealPath)) {
                throw new StorageException("Invalid storage object key");
            }
        } catch (IOException e) {
            throw new StorageException("Failed to resolve storage directory", e);
        }
    }

    private String contentTypeFor(String objectKey) {
        String lower = objectKey.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        return "application/octet-stream";
    }
}
