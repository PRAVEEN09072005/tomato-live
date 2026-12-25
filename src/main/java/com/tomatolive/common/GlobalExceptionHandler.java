package com.tomatolive.common;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts every uncaught controller failure into the single documented error envelope.
 * Security-filter failures use the same envelope (see SecurityConfig).
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorEnvelope> handleApi(ApiException ex) {
        return ResponseEntity.status(ex.getStatus())
                .body(ErrorEnvelope.of(ex.getCode(), ex.getMessage(), ex.getDetails()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorEnvelope> handleValidation(MethodArgumentNotValidException ex) {
        List<Map<String, Object>> fields = new ArrayList<>();
        ex.getBindingResult().getFieldErrors().forEach(error -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("field", error.getField());
            detail.put("message", error.getDefaultMessage());
            fields.add(detail);
        });
        ex.getBindingResult().getGlobalErrors().forEach(error -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("field", error.getObjectName());
            detail.put("message", error.getDefaultMessage());
            fields.add(detail);
        });
        return badRequest(ErrorCode.VALIDATION_ERROR, "Request validation failed", fields);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorEnvelope> handleMethodValidation(HandlerMethodValidationException ex) {
        List<Map<String, Object>> fields = new ArrayList<>();
        ex.getParameterValidationResults().forEach(result -> result.getResolvableErrors().forEach(error -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("field", result.getMethodParameter().getParameterName());
            detail.put("message", error.getDefaultMessage());
            fields.add(detail);
        }));
        return badRequest(ErrorCode.VALIDATION_ERROR, "Request validation failed", fields);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorEnvelope> handleConstraint(ConstraintViolationException ex) {
        List<Map<String, Object>> fields = new ArrayList<>();
        ex.getConstraintViolations().forEach(violation -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("field", violation.getPropertyPath().toString());
            detail.put("message", violation.getMessage());
            fields.add(detail);
        });
        return badRequest(ErrorCode.VALIDATION_ERROR, "Request validation failed", fields);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorEnvelope> handleUnreadable(HttpMessageNotReadableException ex) {
        return badRequest(ErrorCode.INVALID_REQUEST, "Malformed JSON body or invalid field type", null);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorEnvelope> handleMissingParam(MissingServletRequestParameterException ex) {
        return badRequest(ErrorCode.VALIDATION_ERROR, "Missing required query parameter: " + ex.getParameterName(), null);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorEnvelope> handleMissingHeader(MissingRequestHeaderException ex) {
        return badRequest(ErrorCode.VALIDATION_ERROR, "Missing required header: " + ex.getHeaderName(), null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorEnvelope> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return badRequest(ErrorCode.INVALID_PARAMETER, "Invalid value for parameter: " + ex.getName(), null);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ErrorEnvelope> handleNotFound(Exception ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorEnvelope.of(ErrorCode.NOT_FOUND, "Resource not found", null));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorEnvelope> handleMethod(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ErrorEnvelope.of(ErrorCode.METHOD_NOT_ALLOWED, "HTTP method not supported for this resource", null));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorEnvelope> handleMediaType(HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(ErrorEnvelope.of(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Content-Type is not supported", null));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorEnvelope> handleIntegrity(DataIntegrityViolationException ex) {
        log.warn("Database integrity constraint rejected a request: {}", ex.getMostSpecificCause().getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ErrorEnvelope.of(ErrorCode.DATA_CONFLICT, "The request conflicts with current data", null));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorEnvelope> handleUnexpected(Exception ex) {
        log.error("Unhandled request failure", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorEnvelope.of(ErrorCode.INTERNAL_ERROR, "An unexpected error occurred", null));
    }

    private ResponseEntity<ErrorEnvelope> badRequest(String code, String message, Object details) {
        return ResponseEntity.badRequest().body(ErrorEnvelope.of(code, message, details));
    }
}
