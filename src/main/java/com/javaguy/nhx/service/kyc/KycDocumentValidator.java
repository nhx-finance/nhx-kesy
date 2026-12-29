package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.KycProperties;
import com.javaguy.nhx.exception.custom.InvalidDocumentException;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

@Component
public class KycDocumentValidator {

    private static final byte[] PNG_MAGIC = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_EOF = "%%EOF".getBytes(StandardCharsets.US_ASCII);
    private static final Set<String> ALLOWED_MIMES = Set.of("image/jpeg", "image/png", "application/pdf");

    private final KycProperties properties;
    private final MalwareScanner malwareScanner;

    public KycDocumentValidator(KycProperties properties, MalwareScanner malwareScanner) {
        this.properties = properties;
        this.malwareScanner = malwareScanner;
    }

    public String normalizeDocumentType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidDocumentException("Document type is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_')
                .replaceAll("\\s+", "_");
        return switch (normalized) {
            case "NATIONAL_ID", "NATIONALID", "ID", "NATIONAL_ID_CARD", "NATIONALIDCARD" -> "NATIONAL_ID";
            case "PASSPORT" -> "PASSPORT";
            case "DRIVERS_LICENSE", "DRIVER_LICENSE", "DRIVERSLICENSE", "DRIVERLICENSE", "DRIVERS_LICENCE",
                 "DRIVER_LICENCE" -> "DRIVERS_LICENSE";
            default -> throw new InvalidDocumentException(
                    "Unsupported document type. Accepted types: NATIONAL_ID, PASSPORT, DRIVERS_LICENSE");
        };
    }

    public ValidatedKycFiles validate(String documentType, MultipartFile front, MultipartFile back) {
        String canonicalType = normalizeDocumentType(documentType);
        boolean backRequired = "NATIONAL_ID".equals(canonicalType) || "DRIVERS_LICENSE".equals(canonicalType);

        CheckedFile frontFile = checkFile(front, true);
        byte[] backBytes = null;
        String backMime = null;
        String backExt = null;
        String backSha = null;

        if (back != null && hasContent(back)) {
            CheckedFile backFile = checkFile(back, true);
            if (frontFile.sha256().equals(backFile.sha256())) {
                throw new InvalidDocumentException("Front and back documents must be different");
            }
            backBytes = backFile.bytes();
            backMime = backFile.mime();
            backExt = backFile.extension();
            backSha = backFile.sha256();
        } else if (backRequired) {
            throw new InvalidDocumentException("Back document is required for this document type");
        }

        return new ValidatedKycFiles(
                canonicalType,
                frontFile.bytes(), frontFile.mime(), frontFile.extension(), frontFile.sha256(),
                backBytes, backMime, backExt, backSha
        );
    }

    public String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest unavailable", e);
        }
    }

    private boolean hasContent(MultipartFile file) {
        if (file.isEmpty()) {
            String original = file.getOriginalFilename();
            return original != null && !original.isBlank();
        }
        return true;
    }

    private CheckedFile checkFile(MultipartFile file, boolean runScan) {
        if (file == null || file.isEmpty()) {
            throw new InvalidDocumentException("Document file is required and must not be empty");
        }
        long maxBytes = properties.maxFileSizeBytes();
        long reportedSize = file.getSize();
        if (reportedSize <= 0 || reportedSize > maxBytes) {
            throw new InvalidDocumentException("Document size must be between 1 byte and 10 MiB");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new InvalidDocumentException("Unable to read uploaded document", e);
        }
        if (bytes.length == 0 || bytes.length > maxBytes) {
            throw new InvalidDocumentException("Document size must be between 1 byte and 10 MiB");
        }

        String basename = validateFilename(file.getOriginalFilename());
        String extension = extractExtension(basename);
        String mime = file.getContentType() == null
                ? "" : file.getContentType().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_MIMES.contains(mime)) {
            throw new InvalidDocumentException("Unsupported file content type. Allowed: image/jpeg, image/png, application/pdf");
        }

        String formatForMime = formatForMime(mime);
        String formatForExtension = formatForExtension(extension);
        if (!formatForMime.equals(formatForExtension)) {
            throw new InvalidDocumentException("File extension does not match declared content type");
        }

        String detected = detectMagicFormat(bytes);
        if (detected == null || !detected.equals(formatForMime)) {
            throw new InvalidDocumentException("File content does not match its declared image/PDF format");
        }

        if ("jpg".equals(detected) || "png".equals(detected)) {
            validateImageStructureAndBounds(bytes, detected);
        }

        String sha256 = sha256Hex(bytes);
        String canonicalExtension = "jpg".equals(formatForMime) ? "jpg" : formatForMime;

        if (runScan) {
            MalwareScanResult scanResult;
            try {
                scanResult = malwareScanner.scan(bytes, mime);
            } catch (InvalidDocumentException e) {
                throw e;
            } catch (Exception e) {
                throw new InvalidDocumentException("Document security scan could not be completed", e);
            }
            if (scanResult == null || !scanResult.clean()) {
                throw new InvalidDocumentException("Document failed security malware screening");
            }
        }

        return new CheckedFile(bytes, mime, canonicalExtension, sha256);
    }

    private String validateFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidDocumentException("Uploaded document must have a filename");
        }
        for (int i = 0; i < raw.length(); i++) {
            if (Character.isISOControl(raw.charAt(i))) {
                throw new InvalidDocumentException("Filename contains invalid control characters");
            }
        }
        String unixStyle = raw.replace('\\', '/');
        String basename = unixStyle.substring(unixStyle.lastIndexOf('/') + 1);
        if (basename.isBlank() || basename.equals(".") || basename.equals("..")
                || basename.contains("..") || basename.length() > 255) {
            throw new InvalidDocumentException("Filename is invalid");
        }
        return basename;
    }

    private String extractExtension(String basename) {
        int dot = basename.lastIndexOf('.');
        if (dot < 0 || dot == basename.length() - 1) {
            throw new InvalidDocumentException("Filename must include a file extension");
        }
        return basename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private String formatForExtension(String extension) {
        return switch (extension) {
            case "jpg", "jpeg" -> "jpg";
            case "png" -> "png";
            case "pdf" -> "pdf";
            default -> throw new InvalidDocumentException("File extension must be .jpg, .jpeg, .png, or .pdf");
        };
    }

    private String formatForMime(String mime) {
        return switch (mime) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "application/pdf" -> "pdf";
            default -> throw new InvalidDocumentException("Unsupported content type");
        };
    }

    private String detectMagicFormat(byte[] bytes) {
        if (bytes.length >= 8) {
            boolean png = true;
            for (int i = 0; i < PNG_MAGIC.length; i++) {
                if (bytes[i] != PNG_MAGIC[i]) {
                    png = false;
                    break;
                }
            }
            if (png) {
                return "png";
            }
        }
        if (bytes.length >= 4
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF
                && (bytes[bytes.length - 2] & 0xFF) == 0xFF && (bytes[bytes.length - 1] & 0xFF) == 0xD9) {
            return "jpg";
        }
        if (bytes.length >= PDF_MAGIC.length
                && indexOf(bytes, PDF_MAGIC, 0, 1024) >= 0
                && indexOf(bytes, PDF_EOF, Math.max(0, bytes.length - 1024), bytes.length) >= 0) {
            return "pdf";
        }
        return null;
    }

    private int indexOf(byte[] source, byte[] needle, int fromIndex, int toIndex) {
        int start = Math.max(0, fromIndex);
        int end = Math.min(source.length, toIndex);
        for (int i = start; i <= end - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (source[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    private void validateImageStructureAndBounds(byte[] bytes, String format) {
        String formatName = "png".equals(format) ? "PNG" : "JPEG";
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(formatName);
        if (!readers.hasNext()) {
            throw new InvalidDocumentException("Image reader is not available");
        }
        ImageReader reader = readers.next();
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) {
                throw new InvalidDocumentException("Unable to decode image stream");
            }
            reader.setInput(input);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            int minDim = properties.minImageDimension();
            int maxDim = properties.maxImageDimension();
            long maxPixels = properties.maxImagePixels();
            if (width < minDim || height < minDim || width > maxDim || height > maxDim
                    || (long) width * (long) height > maxPixels) {
                throw new InvalidDocumentException("Image dimensions are outside allowed limits");
            }
            if (reader.read(0) == null) {
                throw new InvalidDocumentException("Image file is unreadable");
            }
        } catch (InvalidDocumentException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidDocumentException("Image file is corrupt or unreadable", e);
        } finally {
            reader.dispose();
        }
    }

    private record CheckedFile(byte[] bytes, String mime, String extension, String sha256) {
    }
}
