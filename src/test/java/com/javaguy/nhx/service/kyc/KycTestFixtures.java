package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

public final class KycTestFixtures {

    private KycTestFixtures() {
    }

    public static Clock fixedClock() {
        return Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC);
    }

    public static KycProperties defaultProperties() {
        return new KycProperties(null, null, null, null, null);
    }

    public static byte[] png(int rgb) {
        BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 200; y++) {
            for (int x = 0; x < 200; x++) {
                image.setRGB(x, y, rgb);
            }
        }
        return writeImage(image, "png");
    }

    public static byte[] jpeg(int rgb) {
        BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 200; y++) {
            for (int x = 0; x < 200; x++) {
                image.setRGB(x, y, rgb);
            }
        }
        return writeImage(image, "jpg");
    }

    private static byte[] writeImage(BufferedImage image, String format) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, format, out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] pdf() {
        return ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\nstartxref\n9\n%%EOF\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    public static MockMultipartFile frontPng() {
        return new MockMultipartFile("documentFront", "front.png", MediaType.IMAGE_PNG_VALUE, png(0xFF0000));
    }

    public static MockMultipartFile backPng() {
        return new MockMultipartFile("documentBack", "back.png", MediaType.IMAGE_PNG_VALUE, png(0x0000FF));
    }

    public static KycSubmissionRequest nationalIdRequest() {
        KycSubmissionRequest req = new KycSubmissionRequest();
        req.setFullName("Jane Applicant");
        req.setDob(LocalDate.of(1992, 4, 10));
        req.setDocumentType("NATIONAL_ID");
        req.setDocumentNumber("ID-123456");
        return req;
    }

    public static KycSubmissionRequest passportRequest() {
        KycSubmissionRequest req = new KycSubmissionRequest();
        req.setFullName("Jane Applicant");
        req.setDob(LocalDate.of(1992, 4, 10));
        req.setDocumentType("PASSPORT");
        req.setDocumentNumber("P1234567");
        return req;
    }
}
