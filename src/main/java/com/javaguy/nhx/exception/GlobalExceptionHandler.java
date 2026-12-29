package com.javaguy.nhx.exception;

import com.javaguy.nhx.exception.custom.BaseException;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ProblemDetailWriter problemWriter;

    @org.springframework.beans.factory.annotation.Autowired
    public GlobalExceptionHandler(org.springframework.beans.factory.ObjectProvider<ProblemDetailWriter> provider) {
        this.problemWriter = provider.getIfAvailable(() -> new ProblemDetailWriter(null, java.time.Clock.systemUTC()));
    }

    public GlobalExceptionHandler(ProblemDetailWriter problemWriter) {
        this.problemWriter = problemWriter;
    }

    @ExceptionHandler(BaseException.class)
    public ResponseEntity<ProblemDetail> handleBaseException(BaseException ex, HttpServletRequest request) {
        HttpStatus status = ex.getStatus();
        String detail = status.is5xxServerError() ? defaultDetail(status) : safeMessage(ex, defaultDetail(status));
        if (status.is5xxServerError()) {
            log.error("Server exception code={} path={}", ex.getCode(), path(request), ex);
        } else {
            log.warn("Request rejected code={} status={} path={}", ex.getCode(), status.value(), path(request));
        }
        return respond(status, ex.getCode(), status.getReasonPhrase(), detail, request, null);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class})
    public ResponseEntity<ProblemDetail> handleBindingException(Exception ex, HttpServletRequest request) {
        List<FieldError> fieldErrors = ex instanceof MethodArgumentNotValidException manve
                ? manve.getBindingResult().getFieldErrors()
                : ((BindException) ex).getBindingResult().getFieldErrors();
        List<Map<String, String>> errors = fieldErrors.stream()
                .map(error -> Map.of(
                        "field", error.getField(),
                        "code", error.getCode() != null ? error.getCode() : "INVALID",
                        "message", error.getDefaultMessage() != null ? error.getDefaultMessage() : "Invalid value"))
                .toList();
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Validation failed",
                "One or more fields have validation errors", request, errors);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ProblemDetail> handleConstraintViolation(ConstraintViolationException ex,
                                                                    HttpServletRequest request) {
        List<Map<String, String>> errors = ex.getConstraintViolations().stream()
                .map(v -> Map.of(
                        "field", v.getPropertyPath().toString(),
                        "code", v.getConstraintDescriptor() != null
                                ? v.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName() : "INVALID",
                        "message", v.getMessage()))
                .toList();
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Validation failed",
                "One or more parameters failed validation", request, errors);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ProblemDetail> handleMethodValidation(HandlerMethodValidationException ex,
                                                                HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Validation failed",
                "One or more request parameters failed validation", request, null);
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ProblemDetail> handleMissingPart(MissingServletRequestPartException ex,
                                                           HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "MISSING_REQUEST_PART", "Missing request part",
                "Missing required request part: " + ex.getRequestPartName(), request, null);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ProblemDetail> handleMissingParameter(MissingServletRequestParameterException ex,
                                                                HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "MISSING_PARAMETER", "Missing parameter",
                "Required parameter '" + ex.getParameterName() + "' is missing", request, null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException ex,
                                                          HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Malformed request",
                "Request body is missing or malformed", request, null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ProblemDetail> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                            HttpServletRequest request) {
        String expected = ex.getRequiredType() != null ? ex.getRequiredType().getSimpleName() : "valid value";
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Invalid parameter",
                "Parameter '" + ex.getName() + "' must be a " + expected, request, null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> handleMaxUploadSize(MaxUploadSizeExceededException ex,
                                                             HttpServletRequest request) {
        return respond(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Payload too large",
                "Uploaded file or request exceeds the maximum allowed size", request, null);
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ProblemDetail> handleMultipart(MultipartException ex, HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_MULTIPART", "Invalid multipart request",
                "The multipart upload could not be processed", request, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex,
                                                                  HttpServletRequest request) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "Method not allowed",
                "HTTP method " + ex.getMethod() + " is not supported for this endpoint", request, null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMediaType(HttpMediaTypeNotSupportedException ex,
                                                         HttpServletRequest request) {
        return respond(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "Unsupported media type",
                "Request content type is not supported", request, null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNoResource(NoResourceFoundException ex, HttpServletRequest request) {
        return respond(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Resource not found",
                "The requested resource was not found", request, null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> handleDataIntegrity(DataIntegrityViolationException ex,
                                                             HttpServletRequest request) {
        String sqlState = findSqlState(ex);
        HttpStatus status = "23502".equals(sqlState) ? HttpStatus.BAD_REQUEST : HttpStatus.CONFLICT;
        String code = switch (sqlState == null ? "" : sqlState) {
            case "23505" -> "DUPLICATE_RESOURCE";
            case "23503" -> "FOREIGN_KEY_VIOLATION";
            case "23502" -> "MISSING_REQUIRED_FIELD";
            default -> "DATA_INTEGRITY_VIOLATION";
        };
        log.warn("Database constraint violation sqlState={} path={}", sqlState, path(request));
        return respond(status, code, status.getReasonPhrase(), "The request conflicts with existing data constraints",
                request, null);
    }

    @ExceptionHandler({OptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<ProblemDetail> handleOptimisticLock(Exception ex, HttpServletRequest request) {
        log.warn("Concurrent modification conflict path={}", path(request));
        return respond(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "Concurrent update",
                "The resource was modified by another request; reload and retry", request, null);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return respond(HttpStatus.FORBIDDEN, "FORBIDDEN", "Forbidden",
                "You do not have permission to access this resource", request, null);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleAuthentication(AuthenticationException ex, HttpServletRequest request) {
        return respond(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unauthorized",
                "Authentication credentials are missing or invalid", request, null);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(IllegalArgumentException ex,
                                                               HttpServletRequest request) {
        return respond(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "Invalid request",
                "A request parameter or value is invalid", request, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleAllUncaughtException(Exception ex, HttpServletRequest request) {
        log.error("Unhandled exception path={} type={}", path(request), ex.getClass().getName(), ex);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Internal server error",
                defaultDetail(HttpStatus.INTERNAL_SERVER_ERROR), request, null);
    }

    private ResponseEntity<ProblemDetail> respond(HttpStatus status, String code, String title, String detail,
                                                   HttpServletRequest request, Object errors) {
        ProblemDetail problem = problemWriter.build(status, code, detail, path(request));
        problem.setTitle(title);
        if (errors != null) {
            problem.setProperty("errors", errors);
        }
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .header(ProblemDetailWriter.TRACE_HEADER, problemWriter.currentTraceId())
                .body(problem);
    }

    private String defaultDetail(HttpStatus status) {
        return status.is5xxServerError()
                ? "An unexpected error occurred. Please try again later."
                : status.getReasonPhrase();
    }

    private String safeMessage(Exception ex, String fallback) {
        return ex.getMessage() != null && !ex.getMessage().isBlank() ? ex.getMessage() : fallback;
    }

    private String path(HttpServletRequest request) {
        return request.getRequestURI();
    }

    private String findSqlState(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SQLException sqlException) {
                return sqlException.getSQLState();
            }
            current = current.getCause();
        }
        return null;
    }
}
