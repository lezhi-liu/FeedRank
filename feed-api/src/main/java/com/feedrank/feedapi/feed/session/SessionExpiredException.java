package com.feedrank.feedapi.feed.session;

/** The session behind a cursor is gone (TTL, never existed, or Redis lost/unreachable): 410, start over. */
public class SessionExpiredException extends RuntimeException {

    public SessionExpiredException(String message) {
        super(message);
    }
}
