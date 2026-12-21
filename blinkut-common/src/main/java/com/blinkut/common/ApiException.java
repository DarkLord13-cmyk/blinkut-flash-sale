package com.blinkut.common;

import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String message, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public ApiException(int statusCode, String message, String code) {
        this(HttpStatus.valueOf(statusCode), message, code);
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
}
