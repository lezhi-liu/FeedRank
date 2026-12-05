package com.feedrank.feedapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Verifies Flyway applied all migrations to a fresh PostgreSQL and the resulting schema matches the design. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FlywayMigrationIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void allMigrationsAreApplied() {
        List<Map<String, Object>> history = jdbc.queryForList(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
        assertThat(history).extracting(r -> r.get("version")).containsExactly("1", "2", "3");
        assertThat(history).allMatch(r -> Boolean.TRUE.equals(r.get("success")));
    }

    @Test
    void videosTableHasExpectedColumnsTypesAndNullability() {
        Map<String, String> columns = jdbc.queryForList("""
                SELECT column_name, udt_name, is_nullable FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'videos'""").stream()
                .collect(Collectors.toMap(
                        r -> (String) r.get("column_name"),
                        r -> r.get("udt_name") + (r.get("is_nullable").equals("YES") ? " null" : " not null")));

        assertThat(columns).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("video_id", "int8 not null"),
                Map.entry("author_id", "int8 not null"),
                Map.entry("video_type", "text not null"),
                Map.entry("upload_date", "date not null"),
                Map.entry("upload_type", "text not null"),
                Map.entry("visible_status", "int2 not null"),
                Map.entry("duration_ms", "int4 null"),
                Map.entry("server_width", "int4 not null"),
                Map.entry("server_height", "int4 not null"),
                Map.entry("music_id", "int8 not null"),
                Map.entry("music_type", "int2 null"),
                Map.entry("tags", "_int4 not null"),
                Map.entry("status", "text not null"),
                Map.entry("created_at", "timestamptz not null"),
                Map.entry("updated_at", "timestamptz not null")));
    }

    @Test
    void videoIdIsPrimaryKey() {
        String pk = jdbc.queryForObject("""
                SELECT a.attname FROM pg_index i
                JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)
                WHERE i.indrelid = 'videos'::regclass AND i.indisprimary""", String.class);
        assertThat(pk).isEqualTo("video_id");
    }

    @Test
    void checkConstraintsRejectInvalidRows() {
        String insert = """
                INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type, visible_status,
                                    duration_ms, server_width, server_height, music_id, status)
                VALUES (?, 1, 'NORMAL', DATE '2022-04-10', 'Web', 0, ?, 720, 1280, 0, ?)""";
        assertThatThrownBy(() -> jdbc.update(insert, 900_001, 0, "ACTIVE"))
                .as("duration_ms must be > 0").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, 900_002, 1000, "DELETED"))
                .as("status must be ACTIVE or HIDDEN").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, -1, 1000, "ACTIVE"))
                .as("video_id must be >= 0").isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void usersTableHasExpectedColumnsAndConstraints() {
        assertThat(columnsOf("users")).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("user_id", "int8 not null"),
                Map.entry("demo_token_sha256", "text not null"),
                Map.entry("created_at", "timestamptz not null"),
                Map.entry("token_issued_at", "timestamptz not null")));
        jdbc.update("TRUNCATE users");
        String hash = "a".repeat(64);
        jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (1, ?)", hash);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (2, ?)", hash))
                .as("token hash is unique").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (3, 'plain-token')"))
                .as("only a sha256 hex digest is stored").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO users (user_id, demo_token_sha256) VALUES (-1, ?)", "b".repeat(64)))
                .as("user_id >= 0").isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("TRUNCATE users");
    }

    @Test
    void popularListTablesHaveExpectedColumns() {
        assertThat(columnsOf("artifact_versions")).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("version", "text not null"),
                Map.entry("kind", "text not null"),
                Map.entry("path", "text not null"),
                Map.entry("checksum", "text not null"),
                Map.entry("data_cutoff", "timestamptz not null"),
                Map.entry("generator", "text not null"),
                Map.entry("metadata", "jsonb not null"),
                Map.entry("active", "bool not null"),
                Map.entry("created_at", "timestamptz not null"),
                Map.entry("activated_at", "timestamptz null")));
        assertThat(columnsOf("popular_videos")).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("version", "text not null"),
                Map.entry("rank", "int4 not null"),
                Map.entry("video_id", "int8 not null"),
                Map.entry("score", "float8 not null")));
    }

    @Test
    void popularListConstraintsRejectInvalidRows() {
        jdbc.update("TRUNCATE videos, artifact_versions CASCADE");
        jdbc.update("""
                INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type, visible_status,
                                    server_width, server_height, music_id)
                VALUES (1, 1, 'NORMAL', DATE '2022-04-10', 'Web', 0, 720, 1280, 0)""");
        String version = """
                INSERT INTO artifact_versions (version, kind, path, checksum, data_cutoff, generator, metadata, active)
                VALUES (?, ?, 'p', 'c', TIMESTAMPTZ '2022-04-22 00:00+08', 'g', '{}', ?)""";
        jdbc.update(version, "a", "popular", true);
        assertThatThrownBy(() -> jdbc.update(version, "b", "popular", true))
                .as("one active version per kind").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(version, "c", "trending", false))
                .as("kind is from a fixed set").isInstanceOf(DataIntegrityViolationException.class);

        String entry = "INSERT INTO popular_videos (version, rank, video_id, score) VALUES (?, ?, ?, ?)";
        jdbc.update(entry, "a", 1, 1, 10);
        assertThatThrownBy(() -> jdbc.update(entry, "a", 2, 1, 5))
                .as("a video appears once per version").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(entry, "a", 2, 999, 5))
                .as("video must exist in the catalog").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(entry, "zzz", 1, 1, 5))
                .as("version must exist").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(entry, "a", 0, 1, 5))
                .as("rank is 1-based").isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("TRUNCATE videos, artifact_versions CASCADE");
    }

    private Map<String, String> columnsOf(String table) {
        return jdbc.queryForList("""
                SELECT column_name, udt_name, is_nullable FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ?""", table).stream()
                .collect(Collectors.toMap(
                        r -> (String) r.get("column_name"),
                        r -> r.get("udt_name") + (r.get("is_nullable").equals("YES") ? " null" : " not null")));
    }
}
