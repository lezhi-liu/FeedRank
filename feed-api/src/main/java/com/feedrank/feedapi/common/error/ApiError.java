package com.feedrank.feedapi.common.error;

import java.time.Instant;

/** Body of every error response: {"code", "message", "status", "path", "timestamp"}. */
public record ApiError(String code, String message, int status, String path, Instant timestamp) {

    public static ApiError of(ErrorCode code, String message, String path) {
        return new ApiError(code.name(), message, code.status().value(), path, Instant.now());
    }
}
