package com.eventflow.ingress;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns refusals into the contract documented in docs/api-ingress.md.
 *
 * <p>Unhandled exceptions deliberately collapse into a generic 500 without an internal message:
 * the caller is an external sender and must not learn about SQL or stack details.</p>
 *
 * <p>Scoped to the ingest controller. A global {@code Exception} handler would also swallow faults
 * from the management API and report them with this class's wording, which is how a 500 on the
 * workbench ends up logged as "while ingesting".</p>
 */
@RestControllerAdvice(assignableTypes = IngressController.class)
public class IngestExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(IngestExceptionHandler.class);

    public record ApiError(String code, String message, Instant at) {
    }

    @ExceptionHandler(IngestRejectedException.class)
    public ResponseEntity<ApiError> onRejected(IngestRejectedException rejected) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(rejected.status());
        if (rejected.retryAfter() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(rejected.retryAfter().toSeconds()));
        }
        return builder.body(new ApiError(rejected.code(), rejected.getMessage(), Instant.now()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> onUnreadable(HttpMessageNotReadableException unreadable) {
        return ResponseEntity.badRequest()
                .body(new ApiError("unreadable_body", "Request body could not be read", Instant.now()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> onUnexpected(Exception failure) {
        log.error("Unhandled error while ingesting", failure);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ApiError("internal_error", "The request could not be processed", Instant.now()));
    }
}
