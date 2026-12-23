package com.terminalia.web;

import java.util.List;
import org.springframework.http.HttpStatus;

/** An error the API reports to the caller as problem details. */
public class ApiException extends RuntimeException {
  public record Field(String field, String message) {}

  private final HttpStatus status;
  private final String code;
  private final List<Field> fields;

  public ApiException(HttpStatus status, String code, String detail) {
    this(status, code, detail, List.of());
  }

  private ApiException(HttpStatus status, String code, String detail, List<Field> fields) {
    super(detail);
    this.status = status;
    this.code = code;
    this.fields = fields;
  }

  public static ApiException invalidParameters(List<Field> fields) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_parameter", "Some parameters are not valid", fields);
  }

  public static ApiException denied(String detail) {
    return new ApiException(HttpStatus.FORBIDDEN, "denied", detail);
  }

  public static ApiException notFound() {
    return new ApiException(HttpStatus.NOT_FOUND, "not_found", "Not found");
  }

  public HttpStatus status() {
    return status;
  }

  public String code() {
    return code;
  }

  public List<Field> fields() {
    return fields;
  }
}
