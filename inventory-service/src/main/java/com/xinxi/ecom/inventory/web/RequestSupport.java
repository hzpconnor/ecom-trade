package com.xinxi.ecom.inventory.web;

import com.xinxi.ecom.commons.web.ApiException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;

/**
 * Small helpers shared by the controllers.
 */
public final class RequestSupport {

    private RequestSupport() {
    }

    /**
     * Parses the {@code sort} query parameter ({@code field,asc} or {@code field,desc}).
     */
    public static Sort sort(String sort, Set<String> allowedFields, Sort fallback) {
        if (sort == null || sort.isBlank()) {
            return fallback;
        }
        String[] parts = sort.split(",", -1);
        String field = parts[0].trim();
        if (!allowedFields.contains(field)) {
            throw validation("sort", "cannot be sorted by '" + field + "'");
        }
        if (parts.length == 1) {
            return Sort.by(Sort.Direction.ASC, field);
        }
        if (parts.length > 2) {
            throw validation("sort", "must have the form field,asc or field,desc");
        }
        String direction = parts[1].trim().toLowerCase(Locale.ROOT);
        return switch (direction) {
            case "asc" -> Sort.by(Sort.Direction.ASC, field);
            case "desc" -> Sort.by(Sort.Direction.DESC, field);
            default -> throw validation("sort", "must have the form field,asc or field,desc");
        };
    }

    public static ApiException validation(String field, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Validation failed",
                "Request validation failed", List.of(new ApiException.FieldViolation(field, message)));
    }
}
