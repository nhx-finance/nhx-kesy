package com.javaguy.nhx.exception.custom;

import org.springframework.http.HttpStatus;

public class WalletNotVerifiedException extends BaseException {
    public WalletNotVerifiedException(String message) {
        super(message, HttpStatus.FORBIDDEN, "WALLET_NOT_VERIFIED");
    }
}
