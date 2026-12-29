package com.javaguy.nhx.service.wallet;

import com.javaguy.nhx.exception.custom.BadRequestException;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

final class WalletSignatureCodec {
    private WalletSignatureCodec() {
    }

    static byte[] decode(String signature) {
        if (signature == null || signature.isBlank()) {
            throw new BadRequestException("Signature is required");
        }
        String trimmed = signature.trim();
        try {
            if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
                return HexFormat.of().parseHex(trimmed.substring(2));
            }
            if (trimmed.matches("(?i)^[0-9a-f]+$") && trimmed.length() % 2 == 0) {
                return HexFormat.of().parseHex(trimmed);
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid signature encoding", e);
        }
        try {
            return Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException ignored) {
            try {
                return Base64.getUrlDecoder().decode(trimmed);
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Invalid signature encoding", e);
            }
        }
    }

    static byte[] normalizeEcdsa(byte[] signature) {
        if (signature.length == 64) {
            return signature;
        }
        if (signature.length == 0 || (signature[0] & 0xFF) != 0x30) {
            return signature;
        }
        try {
            return derToRawEcdsa(signature);
        } catch (BadRequestException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid DER ECDSA signature", e);
        }
    }

    static byte[] rawToDerEcdsa(byte[] rawSignature) {
        if (rawSignature.length != 64) {
            throw new IllegalArgumentException("Raw ECDSA signature must be 64 bytes");
        }
        byte[] r = integerDer(Arrays.copyOfRange(rawSignature, 0, 32));
        byte[] s = integerDer(Arrays.copyOfRange(rawSignature, 32, 64));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x02);
        body.write(r.length);
        body.writeBytes(r);
        body.write(0x02);
        body.write(s.length);
        body.writeBytes(s);
        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream der = new ByteArrayOutputStream();
        der.write(0x30);
        der.write(bodyBytes.length);
        der.writeBytes(bodyBytes);
        return der.toByteArray();
    }

    private static byte[] derToRawEcdsa(byte[] der) {
        if (der.length < 8 || (der[0] & 0xFF) != 0x30 || (der[1] & 0x80) != 0) {
            throw new BadRequestException("Invalid DER ECDSA signature");
        }
        int seqLength = der[1] & 0xFF;
        if (seqLength + 2 != der.length) {
            throw new BadRequestException("Invalid DER ECDSA sequence length");
        }
        int[] offset = {2};
        byte[] r = readInteger(der, offset, der.length);
        byte[] s = readInteger(der, offset, der.length);
        if (offset[0] != der.length) {
            throw new BadRequestException("Trailing bytes in DER ECDSA signature");
        }
        byte[] raw = new byte[64];
        System.arraycopy(r, 0, raw, 32 - r.length, r.length);
        System.arraycopy(s, 0, raw, 64 - s.length, s.length);
        return raw;
    }

    private static byte[] readInteger(byte[] der, int[] offset, int limit) {
        if (offset[0] + 2 > limit || (der[offset[0]] & 0xFF) != 0x02) {
            throw new BadRequestException("Invalid DER integer tag");
        }
        int length = der[offset[0] + 1] & 0xFF;
        int start = offset[0] + 2;
        int end = start + length;
        if (length == 0 || length > 33 || end > limit) {
            throw new BadRequestException("Invalid DER integer length");
        }
        int magnitudeStart = start;
        int magnitudeLength = length;
        if ((der[start] & 0x80) != 0) {
            throw new BadRequestException("Negative DER integer in signature");
        }
        if (der[start] == 0) {
            if (length == 1 || (der[start + 1] & 0x80) == 0) {
                throw new BadRequestException("Non-minimal DER integer encoding");
            }
            magnitudeStart++;
            magnitudeLength--;
        }
        if (magnitudeLength > 32) {
            throw new BadRequestException("ECDSA integer exceeds 32 bytes");
        }
        offset[0] = end;
        return Arrays.copyOfRange(der, magnitudeStart, magnitudeStart + magnitudeLength);
    }

    private static byte[] integerDer(byte[] magnitude32) {
        int firstNonZero = 0;
        while (firstNonZero < magnitude32.length - 1 && magnitude32[firstNonZero] == 0) {
            firstNonZero++;
        }
        boolean needsZero = (magnitude32[firstNonZero] & 0x80) != 0;
        int length = magnitude32.length - firstNonZero + (needsZero ? 1 : 0);
        byte[] out = new byte[length];
        if (needsZero) {
            out[0] = 0;
            System.arraycopy(magnitude32, firstNonZero, out, 1, magnitude32.length - firstNonZero);
        } else {
            System.arraycopy(magnitude32, firstNonZero, out, 0, magnitude32.length - firstNonZero);
        }
        return out;
    }
}
