package com.example.policychat;

import org.springframework.http.HttpStatus;

final class ApiFailure extends RuntimeException {
    final HttpStatus status;
    final String code;
    final long retryAfter;

    ApiFailure(HttpStatus status, String code, String message) {
        this(status, code, message, 0);
    }

    ApiFailure(HttpStatus status, String code, String message, long retryAfter) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    static ApiFailure modelUnavailable() {
        return new ApiFailure(HttpStatus.BAD_GATEWAY, "model_unavailable",
                "The answer provider is temporarily unavailable.");
    }
}
