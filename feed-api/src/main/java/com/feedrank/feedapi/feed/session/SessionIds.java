package com.feedrank.feedapi.feed.session;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Session ids: 128 random bits as 32 lower-case hex digits. Unguessable, so a cursor cannot be forged by id. */
final class SessionIds {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{32}");

    private SessionIds() {
    }

    static String newId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static boolean isValid(String id) {
        return id != null && FORMAT.matcher(id).matches();
    }
}
