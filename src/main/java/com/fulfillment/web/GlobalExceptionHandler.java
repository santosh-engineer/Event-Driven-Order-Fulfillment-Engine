package com.fulfillment.web;

import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.InvalidStateTransitionException;
import com.fulfillment.domain.LockTimeoutException;
import com.fulfillment.domain.ResourceNotFoundException;
import com.fulfillment.domain.TooManyRequestsException;
import com.fulfillment.domain.UnprocessableEntityException;
import java.net.URI;
import java.sql.SQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String PG_LOCK_NOT_AVAILABLE = "55P03";

    @ExceptionHandler(ResourceNotFoundException.class)
    public ProblemDetail handleNotFound(ResourceNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "Resource not found", ex.getMessage(), "not-found");
    }

    @ExceptionHandler({ConflictException.class, InvalidStateTransitionException.class})
    public ProblemDetail handleConflict(RuntimeException ex) {
        return problem(HttpStatus.CONFLICT, "Conflict", ex.getMessage(), "conflict");
    }

    @ExceptionHandler({LockTimeoutException.class, CannotAcquireLockException.class})
    public ProblemDetail handleLockTimeout(RuntimeException ex) {
        return problem(
            HttpStatus.SERVICE_UNAVAILABLE,
            "Database lock timeout",
            "The resource is currently busy. Please retry.",
            "lock-timeout"
        );
    }

    @ExceptionHandler(DataAccessException.class)
    public ProblemDetail handleDataAccess(DataAccessException ex) {
        if (hasSqlState(ex, PG_LOCK_NOT_AVAILABLE)) {
            return problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Database lock timeout",
                "The resource is currently busy. Please retry.",
                "lock-timeout"
            );
        }
        log.error("Unexpected database error", ex);
        return problem(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "Internal server error",
            "An unexpected database error occurred.",
            "internal-error"
        );
    }

    @ExceptionHandler(UnprocessableEntityException.class)
    public ProblemDetail handleUnprocessable(UnprocessableEntityException ex) {
        return problem(HttpStatus.valueOf(422), "Unprocessable request", ex.getMessage(), ex.getCode());
    }

    @ExceptionHandler(TooManyRequestsException.class)
    public ProblemDetail handleRateLimit(TooManyRequestsException ex) {
        return problem(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded", ex.getMessage(), "rate-limit-exceeded");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        return problem(HttpStatus.BAD_REQUEST, "Bad request", ex.getMessage(), "bad-request");
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return problem(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "Internal server error",
            "An unexpected error occurred.",
            "internal-error"
        );
    }

    private ProblemDetail problem(HttpStatus status, String title, String detail, String code) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        pd.setType(URI.create("https://fulfillment.local/errors/" + code));
        return pd;
    }

    private boolean hasSqlState(Throwable ex, String sqlState) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof SQLException sqlEx && sqlState.equals(sqlEx.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
