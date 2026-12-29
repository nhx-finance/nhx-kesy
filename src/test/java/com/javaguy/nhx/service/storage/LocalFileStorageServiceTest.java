package com.javaguy.nhx.service.storage;

import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LocalFileStorageServiceTest {

    @TempDir
    Path tempDir;

    private LocalFileStorageService service;

    @BeforeEach
    void setUp() {
        service = new LocalFileStorageService(tempDir.resolve("base").toString());
    }

    @Test
    void storeOpenDeleteRoundTripReturnsRelativeKeyAndNotAbsolutePath() throws Exception {
        String key = "kyc/111/222/front-abc.png";
        byte[] content = "private-png-bytes".getBytes(StandardCharsets.UTF_8);

        StoredObject stored = service.store(key, new ByteArrayInputStream(content), content.length, "image/png", "hash");

        assertEquals(key, stored.objectKey());
        assertEquals(content.length, stored.sizeBytes());
        assertFalse(stored.objectKey().startsWith("/"));

        Path written = tempDir.resolve("base").resolve(key);
        assertTrue(Files.exists(written));
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(written);
            assertEquals(PosixFilePermissions.fromString("rw-------"), perms);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem
        }

        StorageObjectContent opened = service.open(key);
        try (var stream = opened.content()) {
            assertArrayEquals(content, stream.readAllBytes());
        }
        assertEquals("image/png", opened.contentType());
        assertEquals(content.length, opened.sizeBytes());

        service.delete(key);
        assertFalse(Files.exists(written));
        assertThrows(ResourceNotFoundException.class, () -> service.open(key));

        assertDoesNotThrow(() -> service.delete(key));
        assertDoesNotThrow(() -> service.delete("kyc/nonexistent/key.png"));
    }

    @Test
    void overwriteOfCommittedKeyRejectedAndOriginalPreserved() throws Exception {
        String key = "kyc/a/b/front-1.png";
        service.store(key, new ByteArrayInputStream("first".getBytes()), 5, "image/png", null);

        assertThrows(StorageException.class, () ->
                service.store(key, new ByteArrayInputStream("second".getBytes()), 6, "image/png", null));

        assertArrayEquals("first".getBytes(), Files.readAllBytes(tempDir.resolve("base").resolve(key)));
    }

    @Test
    void traversalAndAbsoluteKeysRejectedAndNothingWrittenOutsideBase() {
        assertThrows(StorageException.class, () ->
                service.store("../escape.bin", new ByteArrayInputStream("x".getBytes()), 1, "application/octet-stream", null));
        assertFalse(Files.exists(tempDir.resolve("escape.bin")));

        Path outsideAbsolute = tempDir.resolve("outside-absolute.bin");
        assertThrows(StorageException.class, () ->
                service.store(outsideAbsolute.toAbsolutePath().toString(),
                        new ByteArrayInputStream("x".getBytes()), 1, "application/octet-stream", null));
        assertFalse(Files.exists(outsideAbsolute));

        assertThrows(StorageException.class, () ->
                service.store("/tmp/escape-kyc-test.bin", new ByteArrayInputStream("x".getBytes()), 1, "application/octet-stream", null));
        assertFalse(Files.exists(Path.of("/tmp/escape-kyc-test.bin")));

        assertThrows(StorageException.class, () -> service.open("../../etc/passwd"));
        assertThrows(StorageException.class, () -> service.delete(null));
    }
}
