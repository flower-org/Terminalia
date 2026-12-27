package com.terminalia.web;

import com.terminalia.api.model.FieldError;
import com.terminalia.api.model.Problem;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Reports every error as problem details. */
@RestControllerAdvice
public class Errors {
  private static final Logger LOGGER = LogManager.getLogger(Errors.class);

  @ExceptionHandler
  ResponseEntity<?> handle(Exception thrown) {
    Throwable error = thrown;
    while (error instanceof CompletionException && error.getCause() != null) {
      error = error.getCause();
    }
    if (error instanceof ApiException e) {
      return problem(
          e.status(), e.code(), e.getMessage(),
          e.fields().stream().map(f -> new FieldError(f.field(), f.message())).toList());
    }
    if (error instanceof AdminProblemException e) {
      return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(e.problem());
    }
    if (error instanceof MethodArgumentNotValidException e) {
      return invalid(
          e.getBindingResult().getFieldErrors().stream()
              .map(f -> new FieldError(f.getField(), String.valueOf(f.getDefaultMessage())))
              .toList());
    }
    if (error instanceof HandlerMethodValidationException e && !e.isForReturnValue()) {
      List<FieldError> fields = new ArrayList<>();
      e.getParameterValidationResults()
          .forEach(
              result ->
                  result.getResolvableErrors()
                      .forEach(
                          f ->
                              fields.add(
                                  new FieldError(
                                      String.valueOf(result.getMethodParameter().getParameterName()),
                                      String.valueOf(f.getDefaultMessage())))));
      return invalid(fields);
    }
    if (error instanceof MethodArgumentTypeMismatchException e) {
      return invalid(List.of(new FieldError(e.getName(), "has the wrong format")));
    }
    if (error instanceof HttpMessageNotReadableException) {
      return problem(HttpStatus.BAD_REQUEST, "unreadable_body", "The request body isn't valid", List.of());
    }
    if (error instanceof ErrorResponse e && e.getStatusCode().is4xxClientError()) {
      HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
      return problem(status, status == HttpStatus.NOT_FOUND ? "not_found" : "bad_request", null, List.of());
    }
    LOGGER.error("Request failed", error);
    return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", null, List.of());
  }

  private static ResponseEntity<Problem> invalid(List<FieldError> fields) {
    return problem(HttpStatus.BAD_REQUEST, "invalid_request", "Some values are not valid", fields);
  }

  private static ResponseEntity<Problem> problem(
      HttpStatus status, String code, @Nullable String detail, List<FieldError> fields) {
    Problem problem = new Problem(status.getReasonPhrase(), status.value(), code);
    problem.setDetail(detail);
    problem.setErrors(fields.isEmpty() ? null : fields);
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
  }
}
