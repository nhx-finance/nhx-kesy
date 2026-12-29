package com.javaguy.nhx.config;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobContainerClientBuilder;
import com.azure.storage.common.StorageSharedKeyCredential;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AzureBlobConfigTest {

    @Test
    void blobContainerClientBuildsPrivateClientWithoutStartupNetworkCalls() {
        try (MockedConstruction<StorageSharedKeyCredential> credentials = mockConstruction(StorageSharedKeyCredential.class);
             MockedConstruction<BlobContainerClientBuilder> builders = mockConstruction(BlobContainerClientBuilder.class,
                     (mock, context) -> {
                         when(mock.endpoint(anyString())).thenReturn(mock);
                         when(mock.credential(any(StorageSharedKeyCredential.class))).thenReturn(mock);
                         when(mock.containerName(anyString())).thenReturn(mock);
                         when(mock.buildClient()).thenReturn(mock(BlobContainerClient.class));
                     })) {
            BlobContainerClient result = new AzureBlobConfig("testAccount", "dGVzdA==", "private-kyc").blobContainerClient();

            assertNotNull(result);
            BlobContainerClientBuilder builder = builders.constructed().get(0);
            verify(builder).endpoint("https://testAccount.blob.core.windows.net");
            verify(builder).containerName("private-kyc");
            verify(builder).buildClient();
            verifyNoMoreInteractions(result);
            verify(result, never()).exists();
            verify(result, never()).create();
        }
    }
}
