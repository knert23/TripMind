package ru.tripmind.web;

import org.springframework.http.HttpStatus;

import java.util.List;

public final class ApiProblemException extends RuntimeException {
    private final HttpStatus status;
    private final ApiProblem problem;

    public ApiProblemException(HttpStatus status, ApiProblem problem) {
        super(problem.message());
        this.status = status;
        this.problem = problem;
    }

    public static ApiProblemException notFound() {
        return new ApiProblemException(HttpStatus.NOT_FOUND,
                new ApiProblem(ApiProblem.Code.NOT_FOUND, "Объект не найден."));
    }

    public static ApiProblemException validation(String field, String code, String message) {
        return new ApiProblemException(HttpStatus.BAD_REQUEST,
                new ApiProblem(ApiProblem.Code.VALIDATION_ERROR, "Проверьте данные запроса.",
                        List.of(new ApiProblem.FieldError(field, code, message))));
    }

    public HttpStatus getStatus() {
        return status;
    }

    public ApiProblem getProblem() {
        return problem;
    }
}
