package com.fulfillment.domain;

public class LockTimeoutException extends RuntimeException {

    public LockTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
