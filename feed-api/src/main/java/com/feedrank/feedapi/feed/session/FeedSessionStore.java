package com.feedrank.feedapi.feed.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Feed sessions in Redis (design doc §4.5): {@code sess:{sid}} is a hash with the owner, the number of
 * committed pages and one {@code page:<n>} field per page; {@code seen:{sid}} is the set of video ids
 * served so far. Every read-modify-write runs as one Lua script, so a page and its seen ids are always
 * written together and a page is written at most once. Both keys share one sliding TTL.
 *
 * <p>Any Redis error or timeout becomes {@link SessionStoreUnavailableException}; callers decide how to degrade.
 */
@Component
public class FeedSessionStore {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> CREATE = RedisScript.of(new ClassPathResource("redis/session_create.lua"), List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> LOOKUP = RedisScript.of(new ClassPathResource("redis/session_lookup.lua"), List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> COMMIT = RedisScript.of(new ClassPathResource("redis/session_commit.lua"), List.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration ttl;

    public FeedSessionStore(StringRedisTemplate redis, ObjectMapper objectMapper,
                            @Value("${feedrank.session.ttl:30m}") Duration ttl) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ttl = ttl;
    }

    public static String sessionKey(String sessionId) {
        return "sess:{" + sessionId + "}";
    }

    public static String seenKey(String sessionId) {
        return "seen:{" + sessionId + "}";
    }

    /** Creates a session owned by {@code userId} with {@code firstPage} as page 1; returns the session id. */
    public String create(long userId, CommittedPage firstPage) {
        String sessionId = SessionIds.newId();
        List<String> args = new ArrayList<>();
        args.add(Long.toString(userId));
        args.add(objectMapper.writeValueAsString(firstPage));
        args.add(Long.toString(ttl.toMillis()));
        firstPage.videoIds().forEach(id -> args.add(id.toString()));
        List<String> reply = run(CREATE, sessionId, args);
        if (!"CREATED".equals(reply.getFirst())) {
            throw new IllegalStateException("session id collision: " + sessionId);
        }
        return sessionId;
    }

    /** Looks up the page {@code cursor} names for {@code userId}, sliding the session TTL. */
    public SessionLookup lookup(long userId, FeedCursor cursor) {
        List<String> reply = run(LOOKUP, cursor.sessionId(),
                List.of(Long.toString(userId), Integer.toString(cursor.page()), Long.toString(ttl.toMillis())));
        return switch (reply.getFirst()) {
            case "COMMITTED" -> new SessionLookup.Committed(readPage(reply.get(1)));
            case "NEXT" -> {
                Set<Long> seen = new LinkedHashSet<>();
                reply.subList(1, reply.size()).forEach(id -> seen.add(Long.parseLong(id)));
                yield new SessionLookup.Next(seen);
            }
            default -> throw failure(reply.getFirst());
        };
    }

    /**
     * Commits {@code page} as page {@code cursor.page()} unless that page is already committed. Returns
     * the page that is now committed: {@code page} itself, or the one a concurrent request committed first.
     */
    public CommittedPage commit(long userId, FeedCursor cursor, CommittedPage page) {
        List<String> args = new ArrayList<>();
        args.add(Long.toString(userId));
        args.add(Integer.toString(cursor.page()));
        args.add(objectMapper.writeValueAsString(page));
        args.add(Long.toString(ttl.toMillis()));
        page.videoIds().forEach(id -> args.add(id.toString()));
        List<String> reply = run(COMMIT, cursor.sessionId(), args);
        return switch (reply.getFirst()) {
            case "COMMITTED" -> page;
            case "EXISTS" -> readPage(reply.get(1));
            default -> throw failure(reply.getFirst());
        };
    }

    @SuppressWarnings("unchecked")
    private List<String> run(@SuppressWarnings("rawtypes") RedisScript<List> script, String sessionId, List<String> args) {
        try {
            return redis.execute(script, List.of(sessionKey(sessionId), seenKey(sessionId)), args.toArray());
        } catch (DataAccessException e) {
            throw new SessionStoreUnavailableException(e);
        }
    }

    private CommittedPage readPage(String json) {
        CommittedPage page = objectMapper.readValue(json, CommittedPage.class);
        if (page.format() != CommittedPage.FORMAT_V1) {
            throw new IllegalStateException("unsupported committed page format " + page.format());
        }
        return page;
    }

    private static RuntimeException failure(String status) {
        return switch (status) {
            case "EXPIRED" -> new SessionExpiredException("feed session expired or not found; request the feed without a cursor");
            case "FORBIDDEN" -> new SessionForbiddenException();
            case "OUT_OF_RANGE" -> new InvalidCursorException("cursor names a page that was never issued");
            default -> new IllegalStateException("unexpected session script reply " + status);
        };
    }
}
