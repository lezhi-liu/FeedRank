package com.feedrank.feedapi.feed;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.net.http.HttpResponse;
import java.util.List;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * GET /v1/feed, first page: popular order, filtering, limits, response shape, not-loaded states.
 * Paging, retries, ownership, expiry and Redis failures are in {@link FeedSessionIntegrationTest} and
 * {@link FeedRedisFailureIntegrationTest}.
 */
class FeedApiIntegrationTest extends FeedIntegrationTestBase {

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @Test
    void defaultLimitReturns20InPopularOrder() throws Exception {
        JsonNode body = okBody("/v1/feed");
        assertThat(videoIds(body)).containsExactlyElementsOf(DISPLAYABLE_ORDER.subList(0, 20));
        assertThat(body.get("popular_version").asString()).isEqualTo(ACTIVE_VERSION);
    }

    @Test
    void explicitLimitIsRespected() throws Exception {
        assertThat(videoIds(okBody("/v1/feed?limit=1"))).containsExactly(7L);
        assertThat(videoIds(okBody("/v1/feed?limit=50"))).hasSize(25);
    }

    @Test
    void orderFollowsRankAndTiesAreByVideoId() throws Exception {
        // 7 (score 100) before 3/5/9 (score 80, by id) before 1 (score 60), although 1 < 3 < 7.
        assertThat(videoIds(okBody("/v1/feed?limit=5"))).containsExactly(7L, 3L, 5L, 9L, 1L);
    }

    @Test
    void hiddenVideosAreFilteredBeforeTheLimit() throws Exception {
        // Ranks 1-7 hold 5 displayable and 2 hidden videos; limit=5 still yields 5 items.
        List<Long> ids = videoIds(okBody("/v1/feed?limit=5"));
        assertThat(ids).hasSize(5).doesNotContain(HIDDEN_A, HIDDEN_B);
        assertThat(videoIds(okBody("/v1/feed?limit=50"))).doesNotContain(HIDDEN_A, HIDDEN_B);
    }

    @Test
    void fewerCandidatesThanLimitReturnsWhatExists() throws Exception {
        assertThat(videoIds(okBody("/v1/feed?limit=50"))).containsExactlyElementsOf(DISPLAYABLE_ORDER);
    }

    @Test
    void videoHiddenAfterImportDisappearsWithoutReimport() throws Exception {
        jdbc.update("UPDATE videos SET status = 'HIDDEN' WHERE video_id = 7");
        assertThat(videoIds(okBody("/v1/feed?limit=3"))).containsExactly(3L, 5L, 9L);
    }

    @Test
    void itemsUseTheVideoDtoAndNoFakeFields() throws Exception {
        JsonNode body = okBody("/v1/feed?limit=1");
        assertThat(fieldNames(body)).containsExactlyInAnyOrder(
                "request_id", "popular_version", "items", "next_cursor", "degraded", "degraded_reason");
        assertThat(body.get("degraded").asBoolean()).isFalse();
        assertThat(body.get("degraded_reason").isNull()).isTrue();
        JsonNode item = body.get("items").get(0);
        assertThat(fieldNames(item)).containsExactlyInAnyOrder("video_id", "author_id", "duration_ms", "tags",
                "video_type", "upload_type", "upload_date", "width", "height", "music_id", "music_type");
        assertThat(item.get("author_id").asLong()).isEqualTo(1007);
        assertThat(item.get("duration_ms").asInt()).isEqualTo(10_007);
        assertThat(item.get("tags").valueStream().map(JsonNode::asInt).toList()).containsExactly(7);
    }

    @Test
    void requestIdIsInBodyAndHeaderAndUniquePerRequest() throws Exception {
        HttpResponse<String> first = get("/v1/feed?limit=1");
        HttpResponse<String> second = get("/v1/feed?limit=1");
        String id = objectMapper.readTree(first.body()).get("request_id").asString();
        assertThat(id).matches("req_[0-9a-f]{32}");
        assertThat(first.headers().firstValue("X-Request-Id")).hasValue(id);
        assertThat(objectMapper.readTree(second.body()).get("request_id").asString()).isNotEqualTo(id);
    }

    @Test
    void inactiveVersionsAreNotServed() throws Exception {
        assertThat(videoIds(okBody("/v1/feed?limit=50"))).first().isEqualTo(7L);
        activate(OLD_VERSION);
        JsonNode body = okBody("/v1/feed");
        assertThat(body.get("popular_version").asString()).isEqualTo(OLD_VERSION);
        assertThat(videoIds(body)).containsExactly(30L);
    }

    @Test
    void listWithOnlyHiddenVideosReturnsEmptyItems() throws Exception {
        String version = "popular-test-all-hidden";
        jdbc.update("UPDATE artifact_versions SET active = false");
        insertVersion(version, true);
        insertEntry(version, 1, HIDDEN_A, 5);
        insertEntry(version, 2, HIDDEN_B, 4);

        JsonNode body = okBody("/v1/feed");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("popular_version").asString()).isEqualTo(version);
    }

    @Test
    void listWithNoEntriesReturnsEmptyItems() throws Exception {
        jdbc.update("DELETE FROM popular_videos WHERE version = ?", ACTIVE_VERSION);
        JsonNode body = okBody("/v1/feed");
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("popular_version").asString()).isEqualTo(ACTIVE_VERSION);
    }

    @Test
    void noActiveListReturns503AndNoSubstituteVideos() throws Exception {
        jdbc.update("UPDATE artifact_versions SET active = false");
        HttpResponse<String> res = get("/v1/feed");
        assertError(res, 503, "POPULAR_LIST_NOT_LOADED");
        assertThat(objectMapper.readTree(res.body()).has("items")).isFalse();
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
    }

    @Test
    void noArtifactAtAllReturns503() throws Exception {
        jdbc.update("TRUNCATE artifact_versions CASCADE");
        assertError(get("/v1/feed"), 503, "POPULAR_LIST_NOT_LOADED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "51", "100", "-1", "abc", "1.5", "0x10", "+5", "05", "%20", "", "99999999999"})
    void invalidLimitReturns400(String limit) throws Exception {
        assertError(get("/v1/feed?limit=" + limit), 400, "INVALID_ARGUMENT");
    }

    @Test
    void repeatedLimitParameterReturns400() throws Exception {
        assertError(get("/v1/feed?limit=5&limit=6"), 400, "INVALID_ARGUMENT");
    }

    @Test
    void firstPageCostsThreeStatementsRegardlessOfLimit() throws Exception {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        for (String limit : List.of("1", "50")) {
            stats.clear();
            okBody("/v1/feed?limit=" + limit);
            // Token lookup + active-version lookup + one joined page query; no per-item video lookups.
            assertThat(stats.getPrepareStatementCount()).as("statements for limit=%s", limit).isEqualTo(3);
        }
    }

    // ---- demo-token authentication ----

    @Test
    void missingTokenReturns401WithChallenge() throws Exception {
        HttpResponse<String> res = get("/v1/feed", null);
        assertError(res, 401, "UNAUTHENTICATED");
        assertThat(res.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Bearer dt_CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC",   // well-formed, unknown
            "Bearer dt_AAAA",                                          // too short
            "Bearer dt_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",  // wrong alphabet
            "bearer dt_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",   // scheme is case-sensitive here
            "Basic dXNlcjpwYXNz",
            "Bearer  dt_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "dt_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void badTokensReturn401(String authorization) throws Exception {
        HttpResponse<String> res = HTTP.send(java.net.http.HttpRequest.newBuilder(uri("/v1/feed"))
                .header("Authorization", authorization).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertError(res, 401, "UNAUTHENTICATED");
    }

    @Test
    void twoAuthorizationHeadersReturn401() throws Exception {
        HttpResponse<String> res = HTTP.send(java.net.http.HttpRequest.newBuilder(uri("/v1/feed"))
                .header("Authorization", "Bearer " + TOKEN_A)
                .header("Authorization", "Bearer " + TOKEN_B).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertError(res, 401, "UNAUTHENTICATED");
    }

    @Test
    void authenticationIsCheckedBeforeParameters() throws Exception {
        assertError(get("/v1/feed?limit=0", null), 401, "UNAUTHENTICATED");
        assertError(get("/v1/feed?cursor=%20", null), 401, "UNAUTHENTICATED");
    }

    @Test
    void tokenHashMatchesTheOfflineScript() {
        // Same vector as offline/tests/test_create_demo_users.py: both sides must hash a token identically.
        assertThat(sha256Hex(TOKEN_A)).isEqualTo("1170216f30dc013c90b91c04f16ae2e5949c0a5ac0bbd4e6f9617746757bb9da");
        assertThat(jdbc.queryForObject("SELECT demo_token_sha256 FROM users WHERE user_id = ?", String.class, USER_A))
                .isEqualTo("1170216f30dc013c90b91c04f16ae2e5949c0a5ac0bbd4e6f9617746757bb9da");
    }

    @Test
    void bothDemoUsersCanReadTheFeed() throws Exception {
        assertThat(videoIds(okBody("/v1/feed?limit=3", TOKEN_B))).containsExactly(7L, 3L, 5L);
    }

    @Test
    void videoEndpointStaysPublic() throws Exception {
        HttpResponse<String> res = HTTP.send(java.net.http.HttpRequest.newBuilder(uri("/v1/videos/7")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
    }
}
