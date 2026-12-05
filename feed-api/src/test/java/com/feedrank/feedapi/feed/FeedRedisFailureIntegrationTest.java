package com.feedrank.feedapi.feed;

import static org.assertj.core.api.Assertions.assertThat;

import com.feedrank.feedapi.feed.session.FeedCursor;
import com.feedrank.feedapi.feed.session.FeedSessionStore;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;

/**
 * Redis outage drill (design doc §6, §8.1): the real Redis container is paused, so commands time out
 * exactly as they would against a hung server. New sessions degrade to a cursor-less popular page;
 * existing cursors get 410; after recovery the sessions that survived continue.
 */
class FeedRedisFailureIntegrationTest extends FeedIntegrationTestBase {

    @Autowired
    @Qualifier("redis")
    GenericContainer<?> redisContainer;

    private boolean paused;

    @AfterEach
    void resumeRedis() {
        if (paused) {
            unpause();
        }
    }

    @Test
    void newSessionDegradesToAPopularPageWithoutCursor() throws Exception {
        pause();
        long start = System.nanoTime();
        JsonNode body = okBody("/v1/feed?limit=5");
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(videoIds(body)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(0, 5));
        assertThat(nextCursor(body)).isNull();
        assertThat(body.get("degraded").asBoolean()).isTrue();
        assertThat(body.get("degraded_reason").asString()).isEqualTo(FeedResponse.SESSION_STORE_UNAVAILABLE);
        assertThat(body.get("popular_version").asString()).isEqualTo(ACTIVE_VERSION);
        // Bounded by the 500 ms Redis timeout, not hanging.
        assertThat(took).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void existingCursorGets410WhileRedisIsDownAndWorksAfterRecovery() throws Exception {
        String cursor = nextCursor(okBody("/v1/feed?limit=5"));
        pause();
        assertError(get("/v1/feed?limit=5&cursor=" + cursor), 410, "SESSION_EXPIRED");
        unpause();
        // The session data survived the outage, so the same cursor now continues without repeats.
        JsonNode page2 = okBody("/v1/feed?limit=5&cursor=" + cursor);
        assertThat(videoIds(page2)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(5, 10));
        assertThat(page2.get("degraded").asBoolean()).isFalse();
    }

    @Test
    void newSessionsWorkAgainAfterRecovery() throws Exception {
        pause();
        assertThat(okBody("/v1/feed?limit=5").get("degraded").asBoolean()).isTrue();
        unpause();
        JsonNode body = okBody("/v1/feed?limit=5");
        assertThat(body.get("degraded").asBoolean()).isFalse();
        assertThat(nextCursor(body)).isNotNull();
    }

    /**
     * A create that timed out on the client may still run once Redis resumes (the command was already
     * sent). The orphan is harmless: its cursor was never returned, and it expires with the normal TTL.
     */
    @Test
    void sessionCreatedAfterAClientTimeoutIsAnUnreachableOrphanWithATtl() throws Exception {
        pause();
        okBody("/v1/feed?limit=5");
        unpause();
        Thread.sleep(200);
        for (String key : redis.keys("*")) {
            assertThat(key).matches("(sess|seen):\\{[0-9a-f]{32}}");
            assertThat(redis.getExpire(key)).as("TTL of %s", key).isPositive();
        }
    }

    @Test
    void popularListNotLoadedIsStill503WhenRedisIsDown() throws Exception {
        jdbc.update("UPDATE artifact_versions SET active = false");
        pause();
        assertError(get("/v1/feed"), 503, "POPULAR_LIST_NOT_LOADED");
    }

    @Test
    void sessionKeysAreHashTaggedForAtomicScripts() throws Exception {
        String sessionId = FeedCursor.parse(nextCursor(okBody("/v1/feed?limit=5"))).sessionId();
        assertThat(FeedSessionStore.sessionKey(sessionId)).isEqualTo("sess:{" + sessionId + "}");
        assertThat(FeedSessionStore.seenKey(sessionId)).isEqualTo("seen:{" + sessionId + "}");
    }

    private void pause() {
        redisContainer.getDockerClient().pauseContainerCmd(redisContainer.getContainerId()).exec();
        paused = true;
    }

    private void unpause() {
        redisContainer.getDockerClient().unpauseContainerCmd(redisContainer.getContainerId()).exec();
        paused = false;
    }
}
