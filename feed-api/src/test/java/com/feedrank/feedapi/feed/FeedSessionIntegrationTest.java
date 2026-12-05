package com.feedrank.feedapi.feed;

import static org.assertj.core.api.Assertions.assertThat;

import com.feedrank.feedapi.feed.session.FeedCursor;
import com.feedrank.feedapi.feed.session.FeedSessionStore;
import jakarta.persistence.EntityManagerFactory;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Session paging on GET /v1/feed: cursors, dedup, retries, concurrency, ownership, expiry. Real Redis + PostgreSQL. */
class FeedSessionIntegrationTest extends FeedIntegrationTestBase {

    private static final Duration SESSION_TTL = Duration.ofMinutes(30);

    @Autowired
    EntityManagerFactory entityManagerFactory;

    // ---- paging and dedup ----

    @Test
    void firstPageStartsASessionAndReturnsACursor() throws Exception {
        JsonNode body = okBody("/v1/feed?limit=5");
        assertThat(videoIds(body)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(0, 5));
        FeedCursor cursor = FeedCursor.parse(nextCursor(body));
        assertThat(cursor.page()).isEqualTo(2);
        assertThat(redis.opsForHash().get(FeedSessionStore.sessionKey(cursor.sessionId()), "owner")).isEqualTo(Long.toString(USER_A));
        assertThat(redis.opsForSet().members(FeedSessionStore.seenKey(cursor.sessionId())))
                .containsExactlyInAnyOrderElementsOf(DISPLAYABLE_ORDER.subList(0, 5).stream().map(String::valueOf).toList());
    }

    @Test
    void walkingAllPagesServesEveryCandidateExactlyOnceInRankOrder() throws Exception {
        // 25 displayable videos, limit 10: pages of 10, 10, 5; the last has no cursor.
        List<JsonNode> pages = walk("/v1/feed?limit=10", 10);
        assertThat(pages).extracting(p -> videoIds(p).size()).containsExactly(10, 10, 5);
        assertThat(pages.stream().flatMap(p -> videoIds(p).stream()).toList()).containsExactlyElementsOf(DISPLAYABLE_ORDER);
        assertThat(nextCursor(pages.get(0))).isNotNull();
        assertThat(nextCursor(pages.get(1))).isNotNull();
        assertThat(nextCursor(pages.get(2))).isNull();
        assertThat(pages).allSatisfy(p -> assertThat(p.get("popular_version").asString()).isEqualTo(ACTIVE_VERSION));
    }

    @Test
    void exactMultipleOfLimitEndsWithoutAnEmptyExtraPage() throws Exception {
        // 25 candidates, limit 5: the fifth page is full and already knows nothing remains.
        List<JsonNode> pages = walk("/v1/feed?limit=5", 10);
        assertThat(pages).hasSize(5).allSatisfy(p -> assertThat(videoIds(p)).hasSize(5));
        assertThat(nextCursor(pages.get(4))).isNull();
    }

    @Test
    void firstPageThatExhaustsCandidatesHasNoCursor() throws Exception {
        JsonNode body = okBody("/v1/feed?limit=50");
        assertThat(videoIds(body)).containsExactlyElementsOf(DISPLAYABLE_ORDER);
        assertThat(nextCursor(body)).isNull();
        assertThat(body.get("degraded").asBoolean()).isFalse();
    }

    @Test
    void limitCanChangeBetweenPages() throws Exception {
        JsonNode p1 = okBody("/v1/feed?limit=3");
        JsonNode p2 = okBody("/v1/feed?limit=7&cursor=" + nextCursor(p1));
        assertThat(videoIds(p2)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(3, 10));
    }

    @Test
    void videoHiddenMidSessionIsSkippedOnLaterPages() throws Exception {
        JsonNode p1 = okBody("/v1/feed?limit=5");
        long nextInLine = DISPLAYABLE_ORDER.get(5);
        jdbc.update("UPDATE videos SET status = 'HIDDEN' WHERE video_id = ?", nextInLine);
        JsonNode p2 = okBody("/v1/feed?limit=5&cursor=" + nextCursor(p1));
        assertThat(videoIds(p2)).doesNotContain(nextInLine).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(6, 11));
    }

    @Test
    void newPopularVersionMidSessionStillNeverRepeatsSeenVideos() throws Exception {
        JsonNode p1 = okBody("/v1/feed?limit=5");
        List<Long> seen = videoIds(p1);
        // New list: the 5 seen videos at the top, then 31..35 (not in the old list).
        String v2 = "popular-test-v2";
        insertVersion(v2, false);
        int rank = 1;
        for (long id : seen) {
            insertEntry(v2, rank++, id, 1000 - rank);
        }
        for (long id = 31; id <= 35; id++) {
            insertEntry(v2, rank++, id, 1000 - rank);
        }
        activate(v2);
        JsonNode p2 = okBody("/v1/feed?limit=5&cursor=" + nextCursor(p1));
        assertThat(videoIds(p2)).containsExactly(31L, 32L, 33L, 34L, 35L);
        assertThat(p2.get("popular_version").asString()).isEqualTo(v2);
        assertThat(nextCursor(p2)).isNull();
    }

    @Test
    void separateSessionsOfOneUserAreIndependent() throws Exception {
        JsonNode s1 = okBody("/v1/feed?limit=5");
        JsonNode s2 = okBody("/v1/feed?limit=5");
        assertThat(videoIds(s2)).isEqualTo(videoIds(s1));
        assertThat(FeedCursor.parse(nextCursor(s1)).sessionId()).isNotEqualTo(FeedCursor.parse(nextCursor(s2)).sessionId());
        okBody("/v1/feed?limit=5&cursor=" + nextCursor(s1));
        assertThat(videoIds(okBody("/v1/feed?limit=5&cursor=" + nextCursor(s2))))
                .containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 10));
    }

    // ---- retries ----

    @Test
    void retryingACursorReturnsTheSamePageAndCursor() throws Exception {
        JsonNode p1 = okBody("/v1/feed?limit=5");
        String cursor = nextCursor(p1);
        JsonNode first = okBody("/v1/feed?limit=5&cursor=" + cursor);
        JsonNode retry = okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(videoIds(retry)).isEqualTo(videoIds(first)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 10));
        assertThat(nextCursor(retry)).isEqualTo(nextCursor(first));
        assertThat(retry.get("items")).isEqualTo(first.get("items"));
        assertThat(retry.get("request_id").asString()).isNotEqualTo(first.get("request_id").asString());
        // The retry did not advance the session: page 3 continues right after page 2.
        assertThat(videoIds(okBody("/v1/feed?limit=5&cursor=" + nextCursor(retry))))
                .containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(10, 15));
    }

    @Test
    void retryIgnoresADifferentLimit() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        JsonNode first = okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(videoIds(okBody("/v1/feed?limit=2&cursor=" + cursor))).isEqualTo(videoIds(first));
        assertThat(videoIds(okBody("/v1/feed?cursor=" + cursor))).isEqualTo(videoIds(first));
    }

    @Test
    void retryOfAnEarlierPageAfterMovingOnStillReturnsIt() throws Exception {
        List<JsonNode> pages = walk("/v1/feed?limit=10", 10);
        String page2Cursor = nextCursor(pages.get(0));
        assertThat(videoIds(okBody("/v1/feed?limit=10&cursor=" + page2Cursor))).isEqualTo(videoIds(pages.get(1)));
    }

    @Test
    void retryDropsVideosHiddenSinceTheCommitButKeepsOrder() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        List<Long> page2 = videoIds(okBody("/v1/feed?limit=5&cursor=" + cursor));
        jdbc.update("UPDATE videos SET status = 'HIDDEN' WHERE video_id = ?", page2.get(2));
        List<Long> expected = new ArrayList<>(page2);
        expected.remove(2);
        assertThat(videoIds(okBody("/v1/feed?limit=5&cursor=" + cursor))).containsExactlyElementsOf(expected);
    }

    @Test
    void retryOfACommittedPageWorksEvenIfThePopularListIsUnloaded() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        List<Long> page2 = videoIds(okBody("/v1/feed?limit=5&cursor=" + cursor));
        jdbc.update("UPDATE artifact_versions SET active = false");
        JsonNode retry = okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(videoIds(retry)).isEqualTo(page2);
        assertThat(retry.get("popular_version").asString()).isEqualTo(ACTIVE_VERSION);
        // A page not yet generated needs the list: 503, and nothing is committed.
        assertError(get("/v1/feed?limit=5&cursor=" + nextCursor(retry)), 503, "POPULAR_LIST_NOT_LOADED");
        assertThat(redis.opsForHash().get(FeedSessionStore.sessionKey(FeedCursor.parse(cursor).sessionId()), "pages")).isEqualTo("2");
    }

    @Test
    void retryCostsTwoStatementsAndANewPageThree() throws Exception {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        String cursor = nextCursor(okBody("/v1/feed?limit=10"));
        stats.clear();
        okBody("/v1/feed?limit=10&cursor=" + cursor);
        // Token + active version + page query.
        assertThat(stats.getPrepareStatementCount()).as("new page").isEqualTo(3);
        stats.clear();
        okBody("/v1/feed?limit=10&cursor=" + cursor);
        // Token + one IN-list read of the committed ids.
        assertThat(stats.getPrepareStatementCount()).as("retry").isEqualTo(2);
    }

    // ---- concurrency ----

    @Test
    void concurrentRequestsForTheSameCursorAllGetOneCommittedPage() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        List<JsonNode> results = concurrently(16, () -> okBody("/v1/feed?limit=5&cursor=" + cursor));
        JsonNode reference = results.getFirst();
        assertThat(results).allSatisfy(r -> {
            assertThat(r.get("items")).isEqualTo(reference.get("items"));
            assertThat(nextCursor(r)).isEqualTo(nextCursor(reference));
        });
        assertThat(videoIds(reference)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 10));
        String sessionId = FeedCursor.parse(cursor).sessionId();
        assertThat(redis.opsForHash().get(FeedSessionStore.sessionKey(sessionId), "pages")).isEqualTo("2");
        assertThat(redis.opsForSet().size(FeedSessionStore.seenKey(sessionId))).isEqualTo(10);
    }

    @Test
    void concurrentRequestsWithDifferentLimitsStillAgreeOnOnePage() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        int[] limits = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        List<Callable<JsonNode>> calls = new ArrayList<>();
        for (int limit : limits) {
            calls.add(() -> okBody("/v1/feed?limit=" + limit + "&cursor=" + cursor));
        }
        List<JsonNode> results = concurrently(calls);
        Set<List<Long>> distinctPages = new HashSet<>();
        results.forEach(r -> distinctPages.add(videoIds(r)));
        assertThat(distinctPages).hasSize(1);
        List<Long> page = distinctPages.iterator().next();
        assertThat(page).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 5 + page.size()));
        // Page 3 starts exactly after whatever page 2 turned out to be.
        assertThat(videoIds(okBody("/v1/feed?limit=3&cursor=" + nextCursor(results.getFirst()))))
                .containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5 + page.size(), 8 + page.size()));
    }

    @Test
    void concurrentPagingInManySessionsNeverRepeatsWithinASession() throws Exception {
        List<Callable<List<Long>>> sessions = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            sessions.add(() -> walk("/v1/feed?limit=4", 20).stream().flatMap(p -> videoIds(p).stream()).toList());
        }
        assertThat(concurrently(sessions)).allSatisfy(all -> assertThat(all).containsExactlyElementsOf(DISPLAYABLE_ORDER));
    }

    // ---- ownership ----

    @Test
    void anotherUsersCursorIsForbiddenAndLeavesTheSessionUntouched() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        String sessionKey = FeedSessionStore.sessionKey(FeedCursor.parse(cursor).sessionId());
        redis.expire(sessionKey, Duration.ofMinutes(5));
        assertError(get("/v1/feed?limit=5&cursor=" + cursor, TOKEN_B), 403, "SESSION_FORBIDDEN");
        assertThat(redis.getExpire(sessionKey)).isLessThanOrEqualTo(300);  // TTL not renewed by the intruder
        assertThat(redis.opsForHash().get(sessionKey, "pages")).isEqualTo("1");
        // Also after the page is committed: a retry by B is still forbidden.
        okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertError(get("/v1/feed?limit=5&cursor=" + cursor, TOKEN_B), 403, "SESSION_FORBIDDEN");
        assertThat(videoIds(okBody("/v1/feed?limit=5&cursor=" + cursor))).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 10));
    }

    @Test
    void sessionsOfDifferentUsersDoNotShareTheSeenSet() throws Exception {
        String a = nextCursor(okBody("/v1/feed?limit=5", TOKEN_A));
        okBody("/v1/feed?limit=5&cursor=" + a, TOKEN_A);
        JsonNode b1 = okBody("/v1/feed?limit=5", TOKEN_B);
        assertThat(videoIds(b1)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(0, 5));
    }

    // ---- expiry ----

    @Test
    void sessionKeysGetASlidingTtl() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        String sessionId = FeedCursor.parse(cursor).sessionId();
        String sessionKey = FeedSessionStore.sessionKey(sessionId);
        String seenKey = FeedSessionStore.seenKey(sessionId);
        assertThat(redis.getExpire(sessionKey)).isBetween(SESSION_TTL.toSeconds() - 5, SESSION_TTL.toSeconds());
        assertThat(redis.getExpire(seenKey)).isBetween(SESSION_TTL.toSeconds() - 5, SESSION_TTL.toSeconds());
        redis.expire(sessionKey, Duration.ofSeconds(60));
        redis.expire(seenKey, Duration.ofSeconds(60));
        okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(redis.getExpire(sessionKey)).isGreaterThan(SESSION_TTL.toSeconds() - 5);
        // A retry renews it too.
        redis.expire(sessionKey, Duration.ofSeconds(60));
        okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(redis.getExpire(sessionKey)).isGreaterThan(SESSION_TTL.toSeconds() - 5);
        assertThat(redis.getExpire(seenKey)).isGreaterThan(SESSION_TTL.toSeconds() - 5);
    }

    @Test
    void expiredSessionReturns410() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        String sessionId = FeedCursor.parse(cursor).sessionId();
        // Let Redis expire the keys for real.
        redis.expire(FeedSessionStore.sessionKey(sessionId), Duration.ofMillis(50));
        redis.expire(FeedSessionStore.seenKey(sessionId), Duration.ofMillis(50));
        Thread.sleep(200);
        assertError(get("/v1/feed?limit=5&cursor=" + cursor), 410, "SESSION_EXPIRED");
        // The client refreshes: a request without a cursor starts over.
        assertThat(videoIds(okBody("/v1/feed?limit=5"))).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(0, 5));
    }

    @Test
    void sessionLostWithRedisDataReturns410() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        assertError(get("/v1/feed?limit=5&cursor=" + cursor), 410, "SESSION_EXPIRED");
    }

    @Test
    void wellFormedCursorForAnUnknownSessionReturns410() throws Exception {
        String cursor = new FeedCursor("0123456789abcdef0123456789abcdef", 2).encode();
        assertError(get("/v1/feed?cursor=" + cursor), 410, "SESSION_EXPIRED");
    }

    // ---- cursor validation ----

    @Test
    void cursorBeyondTheNextPageIsRejected() throws Exception {
        String sessionId = FeedCursor.parse(nextCursor(okBody("/v1/feed?limit=5"))).sessionId();
        assertError(get("/v1/feed?cursor=" + new FeedCursor(sessionId, 3).encode()), 400, "INVALID_CURSOR");
        assertThat(redis.opsForHash().get(FeedSessionStore.sessionKey(sessionId), "pages")).isEqualTo("1");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "v1.0123456789abcdef0123456789abcdef.1",       // page 1 is never a cursor
            "v1.0123456789abcdef0123456789abcdef.0",
            "v1.0123456789abcdef0123456789abcdef.02",
            "v2.0123456789abcdef0123456789abcdef.2",
            "v1.0123456789ABCDEF0123456789ABCDEF.2",       // upper-case hex
            "v1.0123456789abcdef.2",
            "v1.0123456789abcdef0123456789abcdef.2.",
            "v1.0123456789abcdef0123456789abcdef.9999999999",
            "hello"})
    void decodedButInvalidCursorsAreRejected(String raw) throws Exception {
        String cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
        assertError(get("/v1/feed?cursor=" + cursor), 400, "INVALID_CURSOR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"%20", "abc%3D", "a%2Bb", "a%2Fb", "x"})
    void undecodableCursorsAreRejected(String cursor) throws Exception {
        HttpResponse<String> res = get("/v1/feed?cursor=" + cursor);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(400);
        assertThat(objectMapper.readTree(res.body()).get("code").asString()).isIn("INVALID_ARGUMENT", "INVALID_CURSOR");
    }

    @Test
    void nonCanonicalBase64IsRejected() throws Exception {
        String canonical = new FeedCursor("0123456789abcdef0123456789abcdef", 2).encode();
        // Same bytes, padded: '=' is outside the cursor alphabet.
        assertError(get("/v1/feed?cursor=" + canonical + "%3D"), 400, "INVALID_ARGUMENT");
        // 37 bytes leave 4 unused bits in the last character; setting one decodes to the same bytes.
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        char last = canonical.charAt(canonical.length() - 1);
        String tweaked = canonical.substring(0, canonical.length() - 1) + alphabet.charAt(alphabet.indexOf(last) | 1);
        assertThat(tweaked).isNotEqualTo(canonical);
        assertThat(Base64.getUrlDecoder().decode(tweaked)).isEqualTo(Base64.getUrlDecoder().decode(canonical));
        assertError(get("/v1/feed?cursor=" + tweaked), 400, "INVALID_CURSOR");
    }

    @Test
    void emptyOrRepeatedCursorIsRejected() throws Exception {
        assertError(get("/v1/feed?cursor="), 400, "INVALID_ARGUMENT");
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        assertError(get("/v1/feed?cursor=" + cursor + "&cursor=" + cursor), 400, "INVALID_ARGUMENT");
    }

    @Test
    void invalidLimitWithAValidCursorIsRejectedBeforeTouchingTheSession() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        assertError(get("/v1/feed?limit=0&cursor=" + cursor), 400, "INVALID_ARGUMENT");
        assertThat(redis.opsForHash().get(FeedSessionStore.sessionKey(FeedCursor.parse(cursor).sessionId()), "pages")).isEqualTo("1");
    }

    // ---- helpers ----

    /** Follows next_cursor from {@code firstPath} until it is null; fails if that takes more than {@code maxPages}. */
    private List<JsonNode> walk(String firstPath, int maxPages) throws Exception {
        String limitQuery = firstPath.substring(firstPath.indexOf('?') + 1);
        List<JsonNode> pages = new ArrayList<>();
        JsonNode page = okBody(firstPath);
        pages.add(page);
        while (nextCursor(page) != null) {
            assertThat(pages).as("pages before exhaustion").hasSizeLessThan(maxPages);
            page = okBody("/v1/feed?" + limitQuery + "&cursor=" + nextCursor(page));
            pages.add(page);
        }
        return pages;
    }

    private static <T> List<T> concurrently(int n, Callable<T> call) throws Exception {
        List<Callable<T>> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            calls.add(call);
        }
        return concurrently(calls);
    }

    /** Runs all calls on their own threads, released together by a latch to maximize overlap. */
    private static <T> List<T> concurrently(List<Callable<T>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }
}
