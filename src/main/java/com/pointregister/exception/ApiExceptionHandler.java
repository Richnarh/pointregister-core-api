package com.pointregister.exception;

import com.pointregister.utils.ApiResponse;
import jakarta.validation.ConstraintViolationException;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

@NullMarked
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(ApiExceptionHandler.class);

    private static final Map<Class<? extends Exception>, ErrorConfig> ERROR_CONFIGS = Map.of(
            DataIntegrityViolationException.class,
            new ErrorConfig(HttpStatus.CONFLICT, "This record conflicts with existing data or is still in use."),
            ConstraintViolationException.class,
            new ErrorConfig(HttpStatus.BAD_REQUEST, "Validation failed"),
            Exception.class,
            new ErrorConfig(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred. Please try again later.")
    );

    @ExceptionHandler(ApiError.class)
    public ResponseEntity<ApiResponse<Object>> handleApiError(ApiError ex) {
        // some messages name a person ("This invitation is for ..."): addresses masked
        logger.warn("API Error: status={}, message={}, details={}", ex.getStatus(),
                com.pointregister.utils.LogMasks.safe(ex.getMessage()), ex.getDetails());
        ResponseEntity<ApiResponse<Object>> response = buildErrorResponse(ex.getMessage(), ex.getStatus(), ex.getDetails(), ex.getData());
        if (ex instanceof RateLimited limited) {
            return ResponseEntity.status(response.getStatusCode())
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .header(org.springframework.http.HttpHeaders.RETRY_AFTER, Long.toString(limited.getRetryAfterSeconds()))
                    .body(response.getBody());
        }
        return response;
    }

    /** {@code @PreAuthorize} denials: 403 with code {@code FORBIDDEN}, like the service-level checks. */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Object>> handleAccessDenied(org.springframework.security.access.AccessDeniedException ex) {
        logger.warn("Access denied: {}", ex.getMessage());
        return buildErrorResponse("Your role doesn't allow this.", HttpStatus.FORBIDDEN, "FORBIDDEN", null);
    }

    /** A save whose {@code version} is behind the database: 409 {@code VERSION_CONFLICT}, the client reloads and retries. */
    @ExceptionHandler({org.springframework.orm.ObjectOptimisticLockingFailureException.class,
            jakarta.persistence.OptimisticLockException.class})
    public ResponseEntity<ApiResponse<Object>> handleVersionConflict(Exception ex) {
        logger.warn("Version conflict: {}", ex.getMessage());
        return buildErrorResponse("This record was changed by someone else. Reload it and try again.",
                HttpStatus.CONFLICT, "VERSION_CONFLICT", null);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class})
    public ResponseEntity<ApiResponse<Object>> handleValidationErrors(Exception ex) {
        Map<String, String> fieldErrors = extractFieldErrors(ex);
        logger.warn("Validation failed: {}", fieldErrors);
        return buildErrorResponse("Validation failed", HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", fieldErrors);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Object>> handleDatabaseConstraint(DataIntegrityViolationException ex) {
        // the driver's message quotes the conflicting values (personal data): log the constraint only
        logger.warn("Database constraint violation: {}", constraintOf(ex));
        return buildErrorResponse(ERROR_CONFIGS.get(DataIntegrityViolationException.class));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Object>> handleConstraintViolation(ConstraintViolationException ex) {
        logger.error("Constraint violation: {}", ex.getMessage());
        return buildErrorResponse(ERROR_CONFIGS.get(ConstraintViolationException.class));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Object>> handleIllegalArgument(IllegalArgumentException ex) {
        // JPA reports a broken query as an IllegalArgumentException: that is our fault, and its text (the query) must not
        // reach the client
        if (fromPersistence(ex)) {
            logger.error("Query failed", ex);
            return buildErrorResponse(ERROR_CONFIGS.get(Exception.class));
        }
        logger.warn("Bad request: {}", ex.getMessage());
        return buildErrorResponse(ex.getMessage(), HttpStatus.BAD_REQUEST, null, null);
    }

    /** Whether the exception, or one of its causes, comes from Hibernate or JPA. */
    static boolean fromPersistence(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String name = t.getClass().getName();
            if (name.startsWith("org.hibernate.") || name.startsWith("jakarta.persistence.")) return true;
            for (StackTraceElement e : t.getStackTrace()) {
                if (e.getClassName().startsWith("org.hibernate.")) return true;
            }
        }
        return false;
    }

    /** A query or path value of the wrong shape, e.g. {@code ?from=garbage}. */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Object>> handleTypeMismatch(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException ex) {
        logger.warn("Bad parameter {}", ex.getName());
        return buildErrorResponse("'" + ex.getName() + "' is not valid. Dates look like 2026-11-11.", HttpStatus.BAD_REQUEST, null, null);
    }

    /** A body that isn't valid JSON for the endpoint, e.g. a date that can't be read. */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Object>> handleUnreadableBody(org.springframework.http.converter.HttpMessageNotReadableException ex) {
        // the parser's message can quote the body (a password sent as the wrong type): log the cause type only
        logger.warn("Unreadable request body ({})", ex.getMostSpecificCause().getClass().getSimpleName());
        return buildErrorResponse("The request could not be read. Check the values sent (dates look like 2026-11-11).", HttpStatus.BAD_REQUEST, null, null);
    }

    /** A URL with no endpoint or file behind it (e.g. an image that was deleted): 404, not a 500. */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Object>> handleNoResource(org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        logger.debug("Not found: {}", ex.getResourcePath());
        return buildErrorResponse("Not found", HttpStatus.NOT_FOUND, null, null);
    }

    /** A path that exists, called with a method it does not take (a GET on a PATCH-only route): 405, not a 500. */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMethodNotAllowed(org.springframework.web.HttpRequestMethodNotSupportedException ex) {
        logger.debug("Method not allowed: {}", ex.getMethod());
        return buildErrorResponse("This address does not take " + ex.getMethod() + ".", HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", null);
    }

    /** A body sent in a type the endpoint does not read (not JSON): 415, not a 500. */
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMediaType(org.springframework.web.HttpMediaTypeNotSupportedException ex) {
        logger.debug("Unsupported media type: {}", ex.getContentType());
        return buildErrorResponse("Send the request as JSON.", HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleAllExceptions(Exception ex) {
        // a write in a read-only support session: the database refused it (SQLSTATE 25006)
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && "25006".equals(sql.getSQLState())) {
                logger.warn("Write refused in a read-only transaction: {}", sql.getMessage());
                return buildErrorResponse("This support session is read only.", HttpStatus.FORBIDDEN, "SUPPORT_READ_ONLY", null);
            }
        }
        logger.error("Unhandled exception: {}", ex.getMessage(), ex);
        return buildErrorResponse(ERROR_CONFIGS.get(Exception.class));
    }

    /** The violated constraint's name when Hibernate knows it, else the cause's type. */
    static String constraintOf(DataIntegrityViolationException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException cve && cve.getConstraintName() != null) {
                return cve.getConstraintName();
            }
        }
        return ex.getMostSpecificCause().getClass().getSimpleName();
    }

    private Map<String, String> extractFieldErrors(Exception ex) {
        Map<String, String> fieldErrors = new HashMap<>();

        if (ex instanceof MethodArgumentNotValidException manvEx) {
            manvEx.getBindingResult().getFieldErrors()
                    .forEach(error -> fieldErrors.put(error.getField(), error.getDefaultMessage()));
        } else if (ex instanceof BindException bindEx) {
            bindEx.getBindingResult().getFieldErrors()
                    .forEach(error -> fieldErrors.put(error.getField(), error.getDefaultMessage()));
        }

        return fieldErrors;
    }

    /** {@code details} is the stable error code (e.g. BRANCH_CYCLE), sent as {@code error}; {@code data} carries field errors. */
    // Errors are always JSON, set here rather than negotiated: an endpoint that answers a file (POST /labels gives a
    // PDF) is called with Accept: application/pdf, and negotiating the error against that would fail and turn a 400
    // into a 500.
    private ResponseEntity<ApiResponse<Object>> buildErrorResponse(String message, HttpStatus status, String details, Object data) {
        return ResponseEntity.status(status).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(message, status, data, details));
    }

    private ResponseEntity<ApiResponse<Object>> buildErrorResponse(ErrorConfig config) {
        return ResponseEntity.status(config.status).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(config.message, config.status, null));
    }

    private record ErrorConfig(HttpStatus status, String message) {}
}