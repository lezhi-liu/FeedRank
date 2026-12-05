package com.feedrank.feedapi.feed.session;

public class SessionForbiddenException extends RuntimeException {

    public SessionForbiddenException() {
        super("this feed session belongs to another user");
    }
}
