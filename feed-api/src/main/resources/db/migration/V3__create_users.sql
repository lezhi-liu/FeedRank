-- Demo users (design doc §3.2 / §4.4): real KuaiRand user ids that may call the feed with a demo token.
-- Written by offline/create_demo_users.py. feed-api only reads it to resolve the caller.
-- Minimal for Slice 1: attributes and pre-T0 history come with the event pipeline (Slice 2).

CREATE TABLE users (
    user_id           BIGINT      PRIMARY KEY CHECK (user_id >= 0),
    demo_token_sha256 TEXT        NOT NULL UNIQUE CHECK (demo_token_sha256 ~ '^[0-9a-f]{64}$'),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    token_issued_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE  users                   IS 'Demo users allowed to call the feed; ids are KuaiRand user_features_pure.csv user_id values';
COMMENT ON COLUMN users.user_id           IS 'KuaiRand user_id (checked against user_features_pure.csv by the creating script)';
COMMENT ON COLUMN users.demo_token_sha256 IS 'Lower-case hex sha256 of the demo bearer token; the token itself is never stored';
COMMENT ON COLUMN users.created_at        IS 'When the demo user was created';
COMMENT ON COLUMN users.token_issued_at   IS 'When the current token was issued (changes on --rotate)';
