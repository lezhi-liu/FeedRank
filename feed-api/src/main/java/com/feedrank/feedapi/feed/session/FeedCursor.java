package com.feedrank.feedapi.feed.session;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opaque paging cursor (design doc §4.1): unpadded base64url of {@code v1.<session id>.<page>}.
 * Page 1 is the no-cursor request, so a cursor always names page 2 or later. The cursor is not
 * signed: the session id is 128 random bits, ownership is checked against the session in Redis, and
 * a page beyond the next one is rejected by the store.
 */
public record FeedCursor(String sessionId, int page) {

    /** Characters a cursor may contain, checked before decoding; also rejects repeated parameters ("a,b"). */
    public static final String PARAM_PATTERN = "[A-Za-z0-9_-]{1,100}";

    private static final Pattern DECODED = Pattern.compile("v1\\.([0-9a-f]{32})\\.([1-9][0-9]{0,8})");

    public FeedCursor {
        if (!SessionIds.isValid(sessionId) || page < 2) {
            throw new IllegalArgumentException("invalid cursor " + sessionId + "/" + page);
        }
    }

    public String encode() {
        String raw = "v1." + sessionId + "." + page;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    public FeedCursor next() {
        return new FeedCursor(sessionId, page + 1);
    }

    /** Strict parse: only the exact encoding {@link #encode()} produces is accepted. */
    public static FeedCursor parse(String cursor) {
        String raw;
        try {
            raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
        } catch (IllegalArgumentException e) {
            throw new InvalidCursorException("cursor is not valid base64url");
        }
        Matcher m = DECODED.matcher(raw);
        if (!m.matches() || Integer.parseInt(m.group(2)) < 2) {
            throw new InvalidCursorException("cursor is not a feed cursor");
        }
        FeedCursor parsed = new FeedCursor(m.group(1), Integer.parseInt(m.group(2)));
        if (!parsed.encode().equals(cursor)) {
            throw new InvalidCursorException("cursor is not in canonical form");
        }
        return parsed;
    }
}
