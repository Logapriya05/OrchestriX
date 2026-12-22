package com.orchestrix.common.api;

import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * Base for errors we raise on purpose. GlobalExceptionHandler turns each one into an
 * RFC 7807 Problem Details response with the given status, title and optional error list.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String title;
    private final List<?> errors;
    private Long retryAfterSeconds;

    public ApiException(HttpStatus status, String title, String detail) {
        this(status, title, detail, List.of());
    }

    public ApiException(HttpStatus status, String title, String detail, List<?> errors) {
        super(detail);
        this.status = status;
        this.title = title;
        this.errors = errors;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    public List<?> errors() {
        return errors;
    }

    /** Seconds the client should wait before retrying (sent as the Retry-After header), or null. */
    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public ApiException retryAfter(long seconds) {
        this.retryAfterSeconds = Math.max(1, seconds);
        return this;
    }

    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, "Resource not found", what + " not found");
    }

    public static ApiException forbidden(String detail) {
        return new ApiException(HttpStatus.FORBIDDEN, "Forbidden", detail);
    }

    public static ApiException conflict(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "Conflict", detail);
    }

    public static ApiException badRequest(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "Invalid request", detail);
    }

    public static ApiException tooManyRequests(String detail) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Too many requests", detail);
    }

    public static ApiException unprocessable(String detail, List<?> errors) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Validation failed", detail, errors);
    }
}
