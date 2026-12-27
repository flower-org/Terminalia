package com.terminalia.web;

import com.terminalia.api.model.AdminProblem;
import org.springframework.http.HttpStatus;

/** A refused change in the Admin pages, with what the page needs to show next: the current revision, or the impact. */
public class AdminProblemException extends RuntimeException {
  private final HttpStatus status;
  private final AdminProblem problem;

  public AdminProblemException(HttpStatus status, AdminProblem problem) {
    super(problem.getDetail(), null, false, false);
    this.status = status;
    this.problem = problem;
  }

  public HttpStatus status() {
    return status;
  }

  public AdminProblem problem() {
    return problem;
  }
}
