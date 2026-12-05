package com.feedrank.feedapi.feed;

import static org.assertj.core.api.Assertions.assertThat;

import com.feedrank.feedapi.TestcontainersConfiguration;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis not running at all (connection refused), as when the feed-api starts before Redis.
 * The app must start and serve degraded first pages; cursors get 410.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class FeedRedisUnreachableIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String TOKEN = "dt_" + "U".repeat(43);

    @DynamicPropertySource
    static void redisPointsAtAClosedPort(DynamicPropertyRegistry registry) throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> closedPort);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("TRUNCATE videos, artifact_versions, users CASCADE");
        jdbc.update("""
                INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type, visible_status,
                                    server_width, server_height, music_id, status)
                VALUES (1, 1, 'NORMAL', DATE '2022-04-10', 'Web', 0, 720, 1280, 0, 'ACTIVE'),
                       (2, 1, 'NORMAL', DATE '2022-04-10', 'Web', 0, 720, 1280, 0, 'ACTIVE')""");
        jdbc.update("""
                INSERT INTO artifact_versions (version, kind, path, checksum, data_cutoff, generator, metadata, active)
                VALUES ('popular-test', 'popular', 'test', 'test', TIMESTAMPTZ '2022-04-22 00:00+08', 'popular.long_view_count.v1', '{}', true)""");
        jdbc.update("INSERT INTO popular_videos (version, rank, video_id, score) VALUES ('popular-test', 1, 2, 9), ('popular-test', 2, 1, 8)");
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TOKEN.getBytes(StandardCharsets.US_ASCII)));
        jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (1, ?)", hash);
    }

    @Test
    void firstPageIsServedDegradedWithoutCursor() throws Exception {
        HttpResponse<String> res = get("/v1/feed?limit=1");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(body.get("items").get(0).get("video_id").asLong()).isEqualTo(2);
        assertThat(body.get("next_cursor").isNull()).isTrue();
        assertThat(body.get("degraded").asBoolean()).isTrue();
        assertThat(body.get("degraded_reason").asString()).isEqualTo("SESSION_STORE_UNAVAILABLE");
    }

    @Test
    void cursorGets410() throws Exception {
        String cursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("v1.0123456789abcdef0123456789abcdef.2".getBytes(StandardCharsets.US_ASCII));
        HttpResponse<String> res = get("/v1/feed?cursor=" + cursor);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(410);
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(body.get("code").asString()).isEqualTo("SESSION_EXPIRED");
        assertThat(body.get("path").asString()).isEqualTo("/v1/feed");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
