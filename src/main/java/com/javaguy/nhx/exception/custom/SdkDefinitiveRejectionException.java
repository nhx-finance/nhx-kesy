package com.javaguy.nhx.exception.custom;

public class SdkDefinitiveRejectionException extends BadRequestException {
    private final int statusCode;

    public SdkDefinitiveRejectionException(int statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
