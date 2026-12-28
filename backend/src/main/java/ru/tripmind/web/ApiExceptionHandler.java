package ru.tripmind.web;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ApiProblemException.class)
    ResponseEntity<ApiProblem> problem(ApiProblemException failure) {
        return ResponseEntity.status(failure.getStatus())
                .cacheControl(CacheControl.noStore()).body(failure.getProblem());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiProblem> malformedBody() {
        // Не отдаём исходный JSON или исключение конвертера: в запросе могут быть секреты.
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(new ApiProblem(ApiProblem.Code.VALIDATION_ERROR, "Неверный JSON запроса."));
    }
}
