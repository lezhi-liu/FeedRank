package com.feedrank.feedapi.feed.session;

/** Redis could not be reached or did not answer within the timeout. */
public class SessionStoreUnavailableException extends RuntimeException {

    public SessionStoreUnavailableException(Throwable cause) {
        super("feed session store unavailable", cause);
    }
}
