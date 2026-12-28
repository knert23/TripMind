package ru.tripmind.web;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiProblem(Code code, String message, List<FieldError> fieldErrors) {
    public ApiProblem(Code code, String message) {
        this(code, message, null);
    }

    public enum Code {
        VALIDATION_ERROR, AUTH_REQUIRED, INVALID_CREDENTIALS, INVALID_CSRF, NOT_FOUND,
        DUPLICATE_EMAIL, IDEMPOTENCY_CONFLICT, DEPENDENCY_UNAVAILABLE
    }

    public record FieldError(String field, String code, String message) {
    }
}
