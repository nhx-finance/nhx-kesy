package com.javaguy.nhx.exception.custom;

import org.springframework.http.HttpStatus;

public class BaseException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public BaseException(String message, HttpStatus status) {
        super(message);
        this.status = status;
        this.code = codeFromType(getClass());
    }

    public BaseException(String message, HttpStatus status, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = codeFromType(getClass());
    }

    protected BaseException(String message, HttpStatus status, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }

    protected BaseException(String message, HttpStatus status, String code, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    private static String codeFromType(Class<?> type) {
        String simple = type.getSimpleName();
        String base = simple.endsWith("Exception") ? simple.substring(0, simple.length() - 9) : simple;
        return base.replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
                .toUpperCase(java.util.Locale.ROOT);
    }
}
