package com.feedrank.feedapi.feed;

import static org.assertj.core.api.Assertions.assertThat;

import com.feedrank.feedapi.RedisContainerConfiguration;
import com.feedrank.feedapi.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared fixture for GET /v1/feed tests: real HTTP against real PostgreSQL and Redis (Testcontainers).
 * Subclasses share one Spring context (same annotations), so the containers start once.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@Import({TestcontainersConfiguration.class, RedisContainerConfiguration.class})
abstract class FeedIntegrationTestBase {

    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final String ACTIVE_VERSION = "popular-test-active";
    static final String OLD_VERSION = "popular-test-old";
    static final long HIDDEN_A = 101;
    static final long HIDDEN_B = 102;

    static final long USER_A = 7001;
    static final long USER_B = 7002;
    static final String TOKEN_A = "dt_" + "A".repeat(43);
    static final String TOKEN_B = "dt_" + "B".repeat(43);

    /**
     * Ranks of the active version, as the offline job would write them (score desc, video_id asc).
     * Video ids deliberately do not follow rank order; 3/5/9 share a score and are ordered by id;
     * two hidden videos sit near the top.
     */
    static final List<long[]> ACTIVE_ENTRIES = new ArrayList<>();

    static {
        long[][] head = {{7, 100}, {HIDDEN_A, 90}, {3, 80}, {5, 80}, {9, 80}, {HIDDEN_B, 70}, {1, 60}};
        for (long[] e : head) {
            ACTIVE_ENTRIES.add(e);
        }
        // 20 more active videos (ids 30..11 descending, scores 50..31): 25 displayable in total.
        IntStream.rangeClosed(11, 30).map(i -> 41 - i).forEach(id -> ACTIVE_ENTRIES.add(new long[] {id, 50 - (30 - id)}));
    }

    static final List<Long> DISPLAYABLE_ORDER = ACTIVE_ENTRIES.stream()
            .map(e -> e[0]).filter(id -> id != HIDDEN_A && id != HIDDEN_B).toList();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void seed() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        jdbc.update("TRUNCATE videos, artifact_versions, users CASCADE");
        String video = """
                INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type, visible_status,
                                    duration_ms, server_width, server_height, music_id, music_type, tags, status)
                VALUES (?, ?, 'NORMAL', DATE '2022-04-10', 'Web', 0, ?, 720, 1280, 9, 4, ?::integer[], ?)""";
        for (int id = 1; id <= 40; id++) {
            jdbc.update(video, id, 1000 + id, 10_000 + id, "{" + id + "}", "ACTIVE");
        }
        jdbc.update(video, HIDDEN_A, 1, 5000, "{}", "HIDDEN");
        jdbc.update(video, HIDDEN_B, 2, 5000, "{}", "HIDDEN");

        insertVersion(OLD_VERSION, false);
        insertEntry(OLD_VERSION, 1, 30, 999);
        insertVersion(ACTIVE_VERSION, true);
        for (int i = 0; i < ACTIVE_ENTRIES.size(); i++) {
            insertEntry(ACTIVE_VERSION, i + 1, ACTIVE_ENTRIES.get(i)[0], ACTIVE_ENTRIES.get(i)[1]);
        }
        insertUser(USER_A, TOKEN_A);
        insertUser(USER_B, TOKEN_B);
    }

    void insertVersion(String version, boolean active) {
        jdbc.update("""
                INSERT INTO artifact_versions (version, kind, path, checksum, data_cutoff, generator, metadata, active)
                VALUES (?, 'popular', 'test', 'test', TIMESTAMPTZ '2022-04-22 00:00+08', 'popular.long_view_count.v1', '{}', ?)""",
                version, active);
    }

    void insertEntry(String version, int rank, long videoId, long score) {
        jdbc.update("INSERT INTO popular_videos (version, rank, video_id, score) VALUES (?, ?, ?, ?)",
                version, rank, videoId, score);
    }

    /** Switches the active popular version the way the importer does (two statements; one active per kind). */
    void activate(String version) {
        jdbc.update("UPDATE artifact_versions SET active = false");
        jdbc.update("UPDATE artifact_versions SET active = true WHERE version = ?", version);
    }

    void insertUser(long userId, String token) {
        jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (?, ?)", userId, sha256Hex(token));
    }

    static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    JsonNode okBody(String path) throws Exception {
        return okBody(path, TOKEN_A);
    }

    JsonNode okBody(String path, String token) throws Exception {
        HttpResponse<String> res = get(path, token);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("application/json"));
        return objectMapper.readTree(res.body());
    }

    static List<Long> videoIds(JsonNode body) {
        return body.get("items").valueStream().map(item -> item.get("video_id").asLong()).toList();
    }

    static String nextCursor(JsonNode body) {
        JsonNode next = body.get("next_cursor");
        return next.isNull() ? null : next.asString();
    }

    static List<String> fieldNames(JsonNode node) {
        return new ArrayList<>(node.propertyNames());
    }

    void assertError(HttpResponse<String> res, int status, String code) throws Exception {
        assertThat(res.statusCode()).as(res.body()).isEqualTo(status);
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(List.of("code", "message", "status", "path", "timestamp"))
                .allSatisfy(field -> assertThat(body.has(field)).as("error field %s", field).isTrue());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("message").asString()).isNotBlank();
        assertThat(body.get("path").asString()).isEqualTo("/v1/feed");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
    }

    HttpResponse<String> get(String path) throws Exception {
        return get(path, TOKEN_A);
    }

    HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(uri(path)).GET();
        if (token != null) {
            req.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
