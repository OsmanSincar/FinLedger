package com.finledger.financial.api;

import java.sql.SQLException;
import java.util.UUID;

import com.finledger.financial.AccountStateConflict;
import com.finledger.financial.FinancialResourceException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = FinancialApi.class)
public class FinancialApiErrors {
    public record ErrorBody(String code, String message, UUID transactionId) {}

    static final class Rejected extends RuntimeException {
        final int status;
        final String code;
        final UUID transactionId;

        Rejected(int status, String code, UUID transactionId) {
            this.status = status;
            this.code = code;
            this.transactionId = transactionId;
        }
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class, ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class, ConstraintViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<ErrorBody> invalid() { return error(400, "INVALID_REQUEST", null); }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ErrorBody> unauthenticated() { return error(401, "AUTHENTICATION_REQUIRED", null); }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorBody> forbidden() { return error(403, "FORBIDDEN", null); }

    @ExceptionHandler(FinancialResourceException.class)
    public ResponseEntity<ErrorBody> missing() { return error(404, "NOT_FOUND", null); }

    @ExceptionHandler(AccountStateConflict.class)
    public ResponseEntity<ErrorBody> state() { return error(409, "ACCOUNT_STATE_CONFLICT", null); }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorBody> media() { return error(415, "UNSUPPORTED_MEDIA_TYPE", null); }

    @ExceptionHandler(Rejected.class)
    public ResponseEntity<ErrorBody> rejected(Rejected failure) {
        return error(failure.status, failure.code, failure.transactionId);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorBody> unexpected(Exception failure) {
        if (failure instanceof TransientDataAccessException || failure instanceof CannotCreateTransactionException) {
            return error(503, "UNAVAILABLE", null);
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("08") || sql.getSQLState().equals("57014"))) {
                return error(503, "UNAVAILABLE", null);
            }
        }
        return error(500, "INTERNAL_ERROR", null);
    }

    private ResponseEntity<ErrorBody> error(int status, String code, UUID id) {
        String message = switch (status) {
            case 400 -> "The request is invalid.";
            case 401 -> "Authentication is required.";
            case 403 -> "This operation is forbidden.";
            case 404 -> "The resource was not found.";
            case 409 -> "The request conflicts with existing state.";
            case 415 -> "The request media type is unsupported.";
            case 422 -> "The financial operation was rejected.";
            case 503 -> "The service is temporarily unavailable.";
            default -> "The request could not be completed.";
        };
        var response = ResponseEntity.status(status);
        if (status == 503) response.header("Retry-After", "1");
        return response.body(new ErrorBody(code, message, id));
    }
}
