package com.feedrank.feedapi.video;

import static org.assertj.core.api.Assertions.assertThat;

import com.feedrank.feedapi.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** GET /v1/videos/{id} over real HTTP against a real PostgreSQL (Testcontainers). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class VideoApiIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void seed() {
        jdbc.update("TRUNCATE videos CASCADE");  // also clears popular_videos, which references videos
        String insert = """
                INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type, visible_status,
                                    duration_ms, server_width, server_height, music_id, music_type, tags, status)
                VALUES (?, ?, ?, ?::date, ?, 0, ?, ?, ?, ?, ?, ?::integer[], ?)""";
        // Values for 0 and 5 are copied from video_features_basic_pure.csv.
        jdbc.update(insert, 0, 7349781, "NORMAL", "2022-04-10", "LongImport", 87433, 720, 1280, 9155697141L, 9, "{39}", "ACTIVE");
        jdbc.update(insert, 5, 8367059, "NORMAL", "2022-04-10", "Web", 358016, 960, 720, 9148581891L, 9, "{20,43}", "ACTIVE");
        // Blank duration / music_type / tag in the CSV are stored as NULL / NULL / {}.
        jdbc.update(insert, 42, 1, "AD", "2022-04-09", "UNKNOWN", null, 720, 1280, 0, null, "{}", "ACTIVE");
        jdbc.update(insert, 77, 2, "NORMAL", "2022-04-11", "Web", 10000, 720, 1280, 1, 4, "{3}", "HIDDEN");
    }

    @Test
    void existingVideoReturns200WithMetadata() throws Exception {
        HttpResponse<String> res = get("/v1/videos/5");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("application/json"));
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(body.get("video_id").asLong()).isEqualTo(5);
        assertThat(body.get("author_id").asLong()).isEqualTo(8367059);
        assertThat(body.get("duration_ms").asInt()).isEqualTo(358016);
        assertThat(body.get("tags").valueStream().map(JsonNode::asInt).toList()).containsExactly(20, 43);
        assertThat(body.get("video_type").asString()).isEqualTo("NORMAL");
        assertThat(body.get("upload_type").asString()).isEqualTo("Web");
        assertThat(body.get("upload_date").asString()).isEqualTo("2022-04-10");
        assertThat(body.get("width").asInt()).isEqualTo(960);
        assertThat(body.get("height").asInt()).isEqualTo(720);
        assertThat(body.get("music_id").asLong()).isEqualTo(9148581891L);
        assertThat(body.get("music_type").asInt()).isEqualTo(9);
        assertThat(body.has("status")).as("internal status is not exposed").isFalse();
        assertThat(body.has("visible_status")).isFalse();
    }

    @Test
    void videoIdZeroIsValid() throws Exception {
        HttpResponse<String> res = get("/v1/videos/0");
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(res.body()).get("video_id").asLong()).isZero();
    }

    @Test
    void missingOptionalFieldsAreNullOrEmpty() throws Exception {
        HttpResponse<String> res = get("/v1/videos/42");

        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(body.get("duration_ms").isNull()).isTrue();
        assertThat(body.get("music_type").isNull()).isTrue();
        assertThat(body.get("tags").isArray()).isTrue();
        assertThat(body.get("tags").size()).isZero();
    }

    @Test
    void unknownVideoReturns404() throws Exception {
        assertError(get("/v1/videos/999999"), 404, "VIDEO_NOT_FOUND", "/v1/videos/999999");
    }

    @Test
    void hiddenVideoReturns404() throws Exception {
        assertError(get("/v1/videos/77"), 404, "VIDEO_NOT_FOUND", "/v1/videos/77");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "-1", "1.5", "0x10", "1e3", "%20", "1234567890123456789", "99999999999999999999"})
    void malformedIdReturns400(String id) throws Exception {
        assertError(get("/v1/videos/" + id), 400, "INVALID_ARGUMENT", null);
    }

    @Test
    void unknownRouteUsesUnifiedErrorShape() throws Exception {
        assertError(get("/v1/nope"), 404, "NOT_FOUND", "/v1/nope");
    }

    @Test
    void wrongMethodUsesUnifiedErrorShape() throws Exception {
        HttpResponse<String> res = HTTP.send(
                HttpRequest.newBuilder(uri("/v1/videos/5")).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertError(res, 405, "METHOD_NOT_ALLOWED", "/v1/videos/5");
    }

    private void assertError(HttpResponse<String> res, int status, String code, String path) throws Exception {
        assertThat(res.statusCode()).isEqualTo(status);
        JsonNode body = objectMapper.readTree(res.body());
        assertThat(List.of("code", "message", "status", "path", "timestamp"))
                .allSatisfy(field -> assertThat(body.has(field)).as("error field %s", field).isTrue());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("message").asString()).isNotBlank();
        if (path != null) {
            assertThat(body.get("path").asString()).isEqualTo(path);
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
