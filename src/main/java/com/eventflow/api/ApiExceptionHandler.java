package com.eventflow.api;

import com.eventflow.common.NotFoundException;
import com.eventflow.security.ForbiddenException;
import com.eventflow.security.UnauthorizedException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns authentication and authorisation failures into the JSON the workbench expects.
 *
 * <p>Only these two are handled here. Everything else keeps its normal handling, so this advice
 * cannot accidentally turn a genuine fault into a tidy 4xx.</p>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<Map<String, String>> unauthorized(UnauthorizedException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "unauthorized", "detail", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<Map<String, String>> forbidden(ForbiddenException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("error", "forbidden", "detail", String.valueOf(e.getMessage())));
    }

    /** Deliberately not a 403: see {@link NotFoundException}. */
    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "not_found", "detail", String.valueOf(e.getMessage())));
    }
}
