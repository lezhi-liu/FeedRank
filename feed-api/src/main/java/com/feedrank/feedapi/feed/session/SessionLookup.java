package com.feedrank.feedapi.feed.session;

import java.util.Set;

/** Result of looking up the page a cursor names. */
public sealed interface SessionLookup {

    /** The page is already committed; a retry gets it unchanged. */
    record Committed(CommittedPage page) implements SessionLookup {
    }

    /** The page is the next one to generate; {@code seen} holds every video already served in the session. */
    record Next(Set<Long> seen) implements SessionLookup {
    }
}
