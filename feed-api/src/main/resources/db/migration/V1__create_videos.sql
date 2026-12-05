-- Video catalog, imported from KuaiRand-Pure video_features_basic_pure.csv
-- by offline/import_videos.py. Column mapping is documented per column below.

CREATE TABLE videos (
    video_id        BIGINT      PRIMARY KEY CHECK (video_id >= 0),
    author_id       BIGINT      NOT NULL,
    video_type      TEXT        NOT NULL,
    upload_date     DATE        NOT NULL,
    upload_type     TEXT        NOT NULL,
    visible_status  SMALLINT    NOT NULL,
    duration_ms     INTEGER     CHECK (duration_ms > 0),
    server_width    INTEGER     NOT NULL CHECK (server_width > 0),
    server_height   INTEGER     NOT NULL CHECK (server_height > 0),
    music_id        BIGINT      NOT NULL,
    music_type      SMALLINT,
    tags            INTEGER[]   NOT NULL DEFAULT '{}',
    status          TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'HIDDEN')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE  videos                IS 'Content catalog (KuaiRand-Pure candidate pool)';
COMMENT ON COLUMN videos.video_id       IS 'CSV video_id';
COMMENT ON COLUMN videos.author_id      IS 'CSV author_id';
COMMENT ON COLUMN videos.video_type     IS 'CSV video_type as-is (NORMAL / AD / UNKNOWN)';
COMMENT ON COLUMN videos.upload_date    IS 'CSV upload_dt';
COMMENT ON COLUMN videos.upload_type    IS 'CSV upload_type as-is (UNKNOWN kept as a literal value)';
COMMENT ON COLUMN videos.visible_status IS 'CSV visible_status (raw; semantics undocumented, all 0 in Pure)';
COMMENT ON COLUMN videos.duration_ms    IS 'CSV video_duration in ms; NULL when blank in CSV';
COMMENT ON COLUMN videos.server_width   IS 'CSV server_width';
COMMENT ON COLUMN videos.server_height  IS 'CSV server_height';
COMMENT ON COLUMN videos.music_id       IS 'CSV music_id as-is (0 kept; meaning undocumented)';
COMMENT ON COLUMN videos.music_type     IS 'CSV music_type; NULL when blank in CSV';
COMMENT ON COLUMN videos.tags           IS 'CSV tag split on commas; empty array when blank in CSV';
COMMENT ON COLUMN videos.status         IS 'Platform-owned display status, not from CSV; only ACTIVE videos are served';
