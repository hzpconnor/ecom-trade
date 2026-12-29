package com.xinxi.ecom.order.web;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.ProblemResponse;
import com.xinxi.ecom.commons.web.ProblemResponses;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Turns malformed request parameters into 400 VALIDATION_ERROR. Without it the shared
 * ApiExceptionHandler of ecom-commons answers 500 for a malformed UUID, a wrong enum value or a
 * missing Idempotency-Key header.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ParameterExceptionHandler {

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ProblemResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
            HttpServletRequest request) {
        String value = ex.getValue() == null ? "" : String.valueOf(ex.getValue());
        return problem(request, ex.getName(), "has the invalid value '" + value + "'");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ProblemResponse> handleMissingHeader(MissingRequestHeaderException ex,
            HttpServletRequest request) {
        return problem(request, ex.getHeaderName(), "is required");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ProblemResponse> handleMissingParameter(MissingServletRequestParameterException ex,
            HttpServletRequest request) {
        return problem(request, ex.getParameterName(), "is required");
    }

    private static ResponseEntity<ProblemResponse> problem(HttpServletRequest request, String field, String message) {
        return ProblemResponses.response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Validation failed",
                "Request validation failed", request, List.of(new ApiException.FieldViolation(field, message)));
    }
}
