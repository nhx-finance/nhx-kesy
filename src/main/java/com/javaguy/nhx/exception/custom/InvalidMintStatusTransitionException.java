package com.javaguy.nhx.exception.custom;

import org.springframework.http.HttpStatus;

public class InvalidMintStatusTransitionException extends BaseException {
    public InvalidMintStatusTransitionException(String message) {
        super(message, HttpStatus.CONFLICT, "MINT_INVALID_TRANSITION");
    }
}
