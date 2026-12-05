package com.feedrank.feedapi.user;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Authenticates the demo bearer token before the handler runs, so an unauthenticated request gets 401
 * before any parameter validation, and stores the caller's id as request attribute {@value #USER_ID_ATTRIBUTE}.
 */
@Component
public class DemoAuthInterceptor implements HandlerInterceptor {

    public static final String USER_ID_ATTRIBUTE = "feedrank.userId";

    private final DemoTokenAuthenticator authenticator;

    public DemoAuthInterceptor(DemoTokenAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        String authorization = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements()) {
            throw new UnauthenticatedException("more than one Authorization header");
        }
        request.setAttribute(USER_ID_ATTRIBUTE, authenticator.authenticate(authorization));
        return true;
    }
}
