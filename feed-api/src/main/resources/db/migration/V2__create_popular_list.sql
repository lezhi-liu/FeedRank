-- Versioned offline artifacts (design doc §4.4 / §5.3) and the first artifact kind: the popular list.
-- Written by offline/import_popular.py: a new version is loaded with active = false, then
-- activated in the same transaction. feed-api only reads the active version.

CREATE TABLE artifact_versions (
    version      TEXT        PRIMARY KEY,
    kind         TEXT        NOT NULL CHECK (kind IN ('popular', 'itemcf', 'features', 'model')),
    path         TEXT        NOT NULL,
    checksum     TEXT        NOT NULL,
    data_cutoff  TIMESTAMPTZ NOT NULL,
    generator    TEXT        NOT NULL,
    metadata     JSONB       NOT NULL,
    active       BOOLEAN     NOT NULL DEFAULT false,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    activated_at TIMESTAMPTZ
);

-- At most one active version per kind.
CREATE UNIQUE INDEX artifact_versions_one_active_per_kind ON artifact_versions (kind) WHERE active;

COMMENT ON TABLE  artifact_versions             IS 'Immutable offline artifact versions and their activation state';
COMMENT ON COLUMN artifact_versions.version     IS 'Artifact directory name; content-addressed, never reused';
COMMENT ON COLUMN artifact_versions.path        IS 'Artifact directory the version was imported from (informational)';
COMMENT ON COLUMN artifact_versions.checksum    IS 'sha256 of the artifact entries file';
COMMENT ON COLUMN artifact_versions.data_cutoff IS 'Only source data with event time strictly before this instant was used (T0)';
COMMENT ON COLUMN artifact_versions.generator   IS 'Generation rule id, e.g. popular.long_view_count.v1';
COMMENT ON COLUMN artifact_versions.metadata    IS 'Full metadata.json of the artifact: sources, checksums, counts, duplicate policy';

CREATE TABLE popular_videos (
    version  TEXT             NOT NULL REFERENCES artifact_versions (version) ON DELETE CASCADE,
    rank     INTEGER          NOT NULL CHECK (rank >= 1),
    video_id BIGINT           NOT NULL REFERENCES videos (video_id),
    score    DOUBLE PRECISION NOT NULL CHECK (score >= 0),
    PRIMARY KEY (version, rank),
    UNIQUE (version, video_id)
);

COMMENT ON TABLE  popular_videos       IS 'Entries of each popular-list version; non-personalized, shared by all users';
COMMENT ON COLUMN popular_videos.rank  IS '1-based serving order; authoritative (score desc, then video_id asc, fixed offline)';
COMMENT ON COLUMN popular_videos.score IS 'Score under the version''s generator rule; stored for inspection only';
