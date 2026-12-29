package com.javaguy.nhx.service.kyc;

public record ValidatedKycFiles(
        String documentType,
        byte[] frontBytes,
        String frontContentType,
        String frontExtension,
        String frontSha256,
        byte[] backBytes,
        String backContentType,
        String backExtension,
        String backSha256
) {
}
