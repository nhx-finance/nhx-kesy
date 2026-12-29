package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.exception.custom.BaseException;
import com.javaguy.nhx.exception.custom.InvalidDocumentException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class KycDocumentValidatorTest {

    private MalwareScanner malwareScanner;
    private KycDocumentValidator validator;

    @BeforeEach
    void setUp() {
        malwareScanner = mock(MalwareScanner.class);
        lenient().when(malwareScanner.scan(any(), any())).thenReturn(MalwareScanResult.cleanResult());
        validator = new KycDocumentValidator(KycTestFixtures.defaultProperties(), malwareScanner);
    }

    @Test
    void validPngFrontAndBackAcceptedWithHashesAndCanonicalMetadata() {
        var result = validator.validate("NATIONAL_ID", KycTestFixtures.frontPng(), KycTestFixtures.backPng());

        assertEquals("NATIONAL_ID", result.documentType());
        assertEquals("image/png", result.frontContentType());
        assertEquals("png", result.frontExtension());
        assertEquals(64, result.frontSha256().length());
        assertNotEquals(result.frontSha256(), result.backSha256());
        assertArrayEquals(KycTestFixtures.png(0xFF0000), result.frontBytes());
    }

    @Test
    void validJpegAcceptedForJpgAndJpegExtensions() {
        byte[] jpeg = KycTestFixtures.jpeg(0x123456);
        for (String name : new String[]{"photo.jpg", "photo.jpeg"}) {
            var result = validator.validate("PASSPORT",
                    new MockMultipartFile("documentFront", name, "image/jpeg", jpeg), null);
            assertEquals("jpg", result.frontExtension());
            assertEquals("image/jpeg", result.frontContentType());
        }
    }

    @Test
    void validPdfAcceptedWithPdfMagicAndEof() {
        var result = validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "passport.pdf", "application/pdf", KycTestFixtures.pdf()), null);
        assertEquals("pdf", result.frontExtension());
        assertEquals("application/pdf", result.frontContentType());
        assertNull(result.backBytes());
    }

    @Test
    void passportBackOptionalButIdAndDriversLicenseRequireBack() {
        assertDoesNotThrow(() -> validator.validate("PASSPORT", KycTestFixtures.frontPng(), null));
        assertDoesNotThrow(() -> validator.validate("Passport", KycTestFixtures.frontPng(),
                new MockMultipartFile("documentBack", "", "application/octet-stream", new byte[0])));

        assertThrows(InvalidDocumentException.class,
                () -> validator.validate("NATIONAL_ID", KycTestFixtures.frontPng(), null));
        assertThrows(InvalidDocumentException.class,
                () -> validator.validate("DRIVERS_LICENSE", KycTestFixtures.frontPng(), null));
    }

    @Test
    void spoofedTextBytesNamedJpgRejected() {
        MultipartFileHolder holder = new MultipartFileHolder(new MockMultipartFile(
                "documentFront", "fake.jpg", "image/jpeg", "not an image at all".getBytes()));
        assert400(() -> validator.validate("PASSPORT", holder.file, null));
    }

    @Test
    void jpgExtensionWithPdfMimeMismatchRejected() {
        var file = new MockMultipartFile("documentFront", "photo.jpg", "application/pdf", KycTestFixtures.pdf());
        assert400(() -> validator.validate("PASSPORT", file, null));
    }

    @Test
    void nonCanonicalImageJpgMimeRejected() {
        var file = new MockMultipartFile("documentFront", "photo.jpg", "image/jpg", KycTestFixtures.jpeg(0x222222));
        assert400(() -> validator.validate("PASSPORT", file, null));
    }

    @Test
    void pdfBytesNamedPngRejected() {
        var file = new MockMultipartFile("documentFront", "doc.png", "image/png", KycTestFixtures.pdf());
        assert400(() -> validator.validate("PASSPORT", file, null));
    }

    @Test
    void pngBytesNamedPdfRejected() {
        var file = new MockMultipartFile("documentFront", "doc.pdf", "application/pdf", KycTestFixtures.png(0x11));
        assert400(() -> validator.validate("PASSPORT", file, null));
    }

    @Test
    void truncatedPngAndCorruptJpegRejected() {
        byte[] png = KycTestFixtures.png(0xFF00);
        byte[] truncatedPng = new byte[40];
        System.arraycopy(png, 0, truncatedPng, 0, 40);
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "a.png", "image/png", truncatedPng), null));

        byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x01, (byte) 0xFF, (byte) 0xD9};
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "a.jpg", "image/jpeg", fakeJpeg), null));
    }

    @Test
    void oversizedFileRejectedBeforeScanOrRead() {
        byte[] elevenMiB = new byte[11 * 1024 * 1024];
        var file = new MockMultipartFile("documentFront", "big.png", "image/png", elevenMiB);
        assert400(() -> validator.validate("PASSPORT", file, null));
        verify(malwareScanner, never()).scan(any(), any());
    }

    @Test
    void identicalFrontAndBackHashesRejected() {
        assert400(() -> validator.validate("NATIONAL_ID", KycTestFixtures.frontPng(), KycTestFixtures.frontPng()));
    }

    @Test
    void tinyImageRejectedForDecompressionAndDimensionBounds() throws Exception {
        BufferedImage tiny = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(tiny, "png", out);
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "tiny.png", "image/png", out.toByteArray()), null));
    }

    @Test
    void maliciousScannerVerdictRejected() {
        when(malwareScanner.scan(any(), any())).thenReturn(MalwareScanResult.malicious("EICAR-Test"));
        assert400(() -> validator.validate("PASSPORT", KycTestFixtures.frontPng(), null));
    }

    @Test
    void unsafeOrInvalidFilenamesRejected() {
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "../", "image/png", KycTestFixtures.png(1)), null));
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "bad\u0007name.png", "image/png", KycTestFixtures.png(1)), null));
        assert400(() -> validator.validate("PASSPORT",
                new MockMultipartFile("documentFront", "no-extension", "image/png", KycTestFixtures.png(1)), null));
    }

    @Test
    void browserFakePathBasenameAccepted() {
        var file = new MockMultipartFile("documentFront", "C:\\fakepath\\photo.png", "image/png", KycTestFixtures.png(7));
        assertDoesNotThrow(() -> validator.validate("PASSPORT", file, null));
    }

    @Test
    void unknownDocumentTypeRejected() {
        assert400(() -> validator.normalizeDocumentType("BIRTH_CERTIFICATE"));
        assertEquals("DRIVERS_LICENSE", validator.normalizeDocumentType("Driver's License".replace("'", "").toUpperCase(Locale.ROOT)));
        assertEquals("NATIONAL_ID", validator.normalizeDocumentType("national id"));
    }

    private void assert400(Runnable action) {
        BaseException ex = assertThrows(BaseException.class, action::run);
        assertEquals(400, ex.getStatus().value());
    }

    private record MultipartFileHolder(MockMultipartFile file) {
    }
}
