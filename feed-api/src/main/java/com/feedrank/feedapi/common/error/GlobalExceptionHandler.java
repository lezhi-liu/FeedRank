package com.feedrank.feedapi.common.error;

import com.feedrank.feedapi.feed.PopularListNotLoadedException;
import com.feedrank.feedapi.feed.session.InvalidCursorException;
import com.feedrank.feedapi.feed.session.SessionExpiredException;
import com.feedrank.feedapi.feed.session.SessionForbiddenException;
import com.feedrank.feedapi.user.UnauthenticatedException;
import com.feedrank.feedapi.video.VideoNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Maps every exception to an {@link ApiError} so clients see one error shape. */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(VideoNotFoundException.class)
    ResponseEntity<ApiError> videoNotFound(VideoNotFoundException e, HttpServletRequest req) {
        return respond(ErrorCode.VIDEO_NOT_FOUND, e.getMessage(), req);
    }

    @ExceptionHandler(PopularListNotLoadedException.class)
    ResponseEntity<ApiError> popularListNotLoaded(PopularListNotLoadedException e, HttpServletRequest req) {
        return respond(ErrorCode.POPULAR_LIST_NOT_LOADED, e.getMessage(), req);
    }

    @ExceptionHandler(UnauthenticatedException.class)
    ResponseEntity<ApiError> unauthenticated(UnauthenticatedException e, HttpServletRequest req) {
        return ResponseEntity.status(ErrorCode.UNAUTHENTICATED.status())
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(ApiError.of(ErrorCode.UNAUTHENTICATED, e.getMessage(), req.getRequestURI()));
    }

    @ExceptionHandler(InvalidCursorException.class)
    ResponseEntity<ApiError> invalidCursor(InvalidCursorException e, HttpServletRequest req) {
        return respond(ErrorCode.INVALID_CURSOR, e.getMessage(), req);
    }

    @ExceptionHandler(SessionForbiddenException.class)
    ResponseEntity<ApiError> sessionForbidden(SessionForbiddenException e, HttpServletRequest req) {
        return respond(ErrorCode.SESSION_FORBIDDEN, e.getMessage(), req);
    }

    @ExceptionHandler(SessionExpiredException.class)
    ResponseEntity<ApiError> sessionExpired(SessionExpiredException e, HttpServletRequest req) {
        return respond(ErrorCode.SESSION_EXPIRED, e.getMessage(), req);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ApiError> validation(HandlerMethodValidationException e, HttpServletRequest req) {
        String message = e.getAllErrors().stream()
                .map(err -> err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return respond(ErrorCode.INVALID_ARGUMENT, message, req);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest req) {
        return respond(ErrorCode.INVALID_ARGUMENT, "invalid value for parameter '" + e.getName() + "'", req);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> noRoute(NoResourceFoundException e, HttpServletRequest req) {
        return respond(ErrorCode.NOT_FOUND, "no endpoint " + req.getMethod() + " " + req.getRequestURI(), req);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> methodNotAllowed(HttpRequestMethodNotSupportedException e, HttpServletRequest req) {
        return respond(ErrorCode.METHOD_NOT_ALLOWED, e.getMessage(), req);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception e, HttpServletRequest req) {
        log.error("Unhandled exception for {} {}", req.getMethod(), req.getRequestURI(), e);
        return respond(ErrorCode.INTERNAL_ERROR, "internal error", req);
    }

    private static ResponseEntity<ApiError> respond(ErrorCode code, String message, HttpServletRequest req) {
        return ResponseEntity.status(code.status()).body(ApiError.of(code, message, req.getRequestURI()));
    }
}
