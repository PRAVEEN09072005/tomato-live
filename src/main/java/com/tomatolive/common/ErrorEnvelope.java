package com.tomatolive.common;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Uniform JSON error envelope used by controllers, security filters and the
 * {@link GlobalExceptionHandler}:
 *
 * <pre>{@code { "error": { "code": "...", "message": "...", "details": ... } }}</pre>
 */
public record ErrorEnvelope(ErrorBody error) {

    public static ErrorEnvelope of(String code, String message, Object details) {
        return new ErrorEnvelope(new ErrorBody(code, message, details));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorBody(String code, String message, Object details) {
    }
}
