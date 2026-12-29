package com.javaguy.nhx.exception.custom;

import org.springframework.http.HttpStatus;

public class StorageException extends BaseException {
    public StorageException(String message) {
        super(message, HttpStatus.SERVICE_UNAVAILABLE);
    }

    public StorageException(String message, Throwable cause) {
        super(message, HttpStatus.SERVICE_UNAVAILABLE, cause);
    }
}
