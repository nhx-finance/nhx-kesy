package com.javaguy.nhx.exception.custom;

public class SdkAmbiguousOutcomeException extends RuntimeException {
    private final Integer statusCode;

    public SdkAmbiguousOutcomeException(String message, Throwable cause) {
        this(null, message, cause);
    }

    public SdkAmbiguousOutcomeException(Integer statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public Integer getStatusCode() {
        return statusCode;
    }
}
