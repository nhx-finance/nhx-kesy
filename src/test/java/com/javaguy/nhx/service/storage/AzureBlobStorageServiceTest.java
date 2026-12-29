package com.javaguy.nhx.service.storage;

import com.azure.core.http.rest.Response;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobProperties;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.BlockBlobItem;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.azure.storage.blob.specialized.BlobInputStream;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AzureBlobStorageServiceTest {

    @Mock private BlobContainerClient blobContainerClient;
    @Mock private BlobClient blobClient;

    private Clock clock;
    private AzureBlobStorageService service;
    private final String objectKey = "kyc/case-1/sub-1/front-uuid.png";

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC);
        service = new AzureBlobStorageService(blobContainerClient, clock);
        lenient().when(blobContainerClient.getBlobClient(objectKey)).thenReturn(blobClient);
    }

    @Test
    void storeUploadsOnceWithHeadersAndNoOverwriteConditionAndReturnsObjectKeyNotUrl() {
        byte[] content = "png-bytes".getBytes();
        BlockBlobItem item = mock(BlockBlobItem.class);
        when(item.getETag()).thenReturn("etag-123");
        Response<BlockBlobItem> response = mock(Response.class);
        when(response.getValue()).thenReturn(item);

        when(blobClient.uploadWithResponse(any(BlobParallelUploadOptions.class), eq(Context.NONE)))
                .thenReturn(response);

        StoredObject stored = service.store(objectKey, new ByteArrayInputStream(content), content.length,
                "image/png", "abc123");

        assertEquals(objectKey, stored.objectKey());
        assertEquals(content.length, stored.sizeBytes());
        assertEquals("etag-123", stored.etag());
        assertNotEquals(blobClient.getBlobUrl(), stored.objectKey());

        ArgumentCaptor<BlobParallelUploadOptions> captor = ArgumentCaptor.forClass(BlobParallelUploadOptions.class);
        verify(blobClient, times(1)).uploadWithResponse(captor.capture(), eq(Context.NONE));
        BlobParallelUploadOptions options = captor.getValue();
        assertEquals("image/png", options.getHeaders().getContentType());
        assertEquals("attachment", options.getHeaders().getContentDisposition());
        assertEquals("*", options.getRequestConditions().getIfNoneMatch());
        assertEquals(content.length, options.getLength());

        verify(blobClient, never()).setHttpHeaders(any());
        verify(blobClient, never()).upload(any(java.io.InputStream.class), anyLong(), anyBoolean());
    }

    @Test
    void storeFailureThrowsStorageExceptionWithoutLeakingBlobUrl() {
        when(blobClient.uploadWithResponse(any(BlobParallelUploadOptions.class), any()))
                .thenThrow(new RuntimeException("network down https://secret.blob.core.windows.net/container"));

        StorageException ex = assertThrows(StorageException.class, () -> service.store(
                objectKey, new ByteArrayInputStream(new byte[]{1, 2}), 2, "image/png", "hash"));

        assertEquals(503, ex.getStatus().value());
        assertFalse(ex.getMessage().contains("https://"));
        assertFalse(ex.getMessage().contains("secret"));
    }

    @Test
    void deleteIsIdempotentAndUsesDeleteIfExists() {
        when(blobClient.deleteIfExists()).thenReturn(true, false);

        assertDoesNotThrow(() -> service.delete(objectKey));
        assertDoesNotThrow(() -> service.delete(objectKey));

        verify(blobClient, times(2)).deleteIfExists();
        verify(blobClient, never()).exists();
        verify(blobClient, never()).delete();
    }

    @Test
    void openStreamsInputStreamWithoutBufferingIntoBytes() {
        BlobProperties props = mock(BlobProperties.class);
        when(props.getContentType()).thenReturn("image/png");
        when(props.getBlobSize()).thenReturn(12345L);
        when(blobClient.getProperties()).thenReturn(props);
        BlobInputStream stream = mock(BlobInputStream.class);
        when(blobClient.openInputStream()).thenReturn(stream);

        StorageObjectContent content = service.open(objectKey);

        assertSame(stream, content.content());
        assertEquals("image/png", content.contentType());
        assertEquals(12345L, content.sizeBytes());
        verify(blobClient, never()).downloadStream(any());
    }

    @Test
    void openMissingBlobThrows404ResourceNotFound() {
        BlobStorageException bse = mock(BlobStorageException.class);
        when(bse.getStatusCode()).thenReturn(404);
        when(blobClient.getProperties()).thenThrow(bse);

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class,
                () -> service.open(objectKey));
        assertEquals(404, ex.getStatus().value());
        verify(blobClient, never()).openInputStream();
    }

    @Test
    void createReadUrlGeneratesReadOnlySasWithCappedTtlAndNeverReturnsBareUrl() {
        when(blobClient.getBlobUrl()).thenReturn("https://acct.blob.core.windows.net/container/kyc/key");
        when(blobClient.generateSas(any(BlobServiceSasSignatureValues.class)))
                .thenReturn("sv=2024-08-04&se=mock&sig=signature");

        Optional<URI> shortTtl = service.createReadUrl(objectKey, Duration.ofMinutes(2), "doc.png");
        assertTrue(shortTtl.isPresent());
        assertTrue(shortTtl.get().toString().startsWith("https://acct.blob.core.windows.net/container/kyc/key?"));
        assertTrue(shortTtl.get().toString().contains("sig=signature"));

        ArgumentCaptor<BlobServiceSasSignatureValues> sasCaptor =
                ArgumentCaptor.forClass(BlobServiceSasSignatureValues.class);
        verify(blobClient, times(1)).generateSas(sasCaptor.capture());
        BlobServiceSasSignatureValues values = sasCaptor.getValue();
        assertEquals(OffsetDateTime.of(2026, 6, 15, 12, 2, 0, 0, ZoneOffset.UTC), values.getExpiryTime());
        assertTrue(values.getPermissions().contains("r"));
        assertTrue(values.getContentDisposition().startsWith("attachment"));

        service.createReadUrl(objectKey, Duration.ofHours(1), null);
        ArgumentCaptor<BlobServiceSasSignatureValues> secondCaptor =
                ArgumentCaptor.forClass(BlobServiceSasSignatureValues.class);
        verify(blobClient, times(2)).generateSas(secondCaptor.capture());
        assertEquals(OffsetDateTime.of(2026, 6, 15, 12, 5, 0, 0, ZoneOffset.UTC),
                secondCaptor.getValue().getExpiryTime());
    }
}
