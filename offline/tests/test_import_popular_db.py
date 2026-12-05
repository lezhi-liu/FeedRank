"""import_popular.py against a real PostgreSQL.

Each test run creates a throwaway database on the compose server (FEEDRANK_TEST_PG_DSN, default the
compose superuser on localhost:5434), applies feed-api's Flyway SQL files in order, and drops it after.
Skipped, with the reason shown, when that server is not reachable; with FEEDRANK_REQUIRE_DB=1 (CI)
they fail instead.
"""

import os
import sys
import uuid
from pathlib import Path

import pytest
from conftest import db_unreachable

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_popular as bp  # noqa: E402
import import_popular as ip  # noqa: E402

psycopg = pytest.importorskip("psycopg")

ADMIN_DSN = os.environ.get("FEEDRANK_TEST_PG_DSN", "postgresql://feedrank:feedrank@localhost:5434/feedrank")
MIGRATIONS = Path(__file__).resolve().parents[2] / "feed-api/src/main/resources/db/migration"


@pytest.fixture(scope="module")
def dsn():
    name = f"feedrank_test_{uuid.uuid4().hex[:10]}"
    try:
        admin = psycopg.connect(ADMIN_DSN, autocommit=True, connect_timeout=3)
    except psycopg.OperationalError as e:
        db_unreachable(ADMIN_DSN, e)
    admin.execute(f'CREATE DATABASE "{name}"')
    test_dsn = psycopg.conninfo.make_conninfo(ADMIN_DSN, dbname=name)
    try:
        with psycopg.connect(test_dsn) as conn:
            for sql in sorted(MIGRATIONS.glob("V*__*.sql"), key=lambda p: int(p.name[1:].split("__")[0])):
                conn.execute(sql.read_text(encoding="utf-8"))
        yield test_dsn
    finally:
        admin.execute(f'DROP DATABASE IF EXISTS "{name}" WITH (FORCE)')
        admin.close()


@pytest.fixture
def db(dsn):
    with psycopg.connect(dsn, autocommit=True) as conn:
        conn.execute("TRUNCATE videos, artifact_versions CASCADE")
        for vid in range(1, 11):
            conn.execute("""INSERT INTO videos (video_id, author_id, video_type, upload_date, upload_type,
                                                visible_status, server_width, server_height, music_id, status)
                            VALUES (%s, 1, 'NORMAL', DATE '2022-04-10', 'Web', 0, 720, 1280, 0, %s)""",
                         (vid, "HIDDEN" if vid == 10 else "ACTIVE"))
        yield conn


def make_artifact(tmp_path: Path, scores: dict[int, int]) -> Path:
    """Write an artifact the same way build_popular.py does."""
    import pandas as pd
    entries = pd.DataFrame(sorted(scores.items(), key=lambda kv: (-kv[1], kv[0])), columns=["video_id", "score"])
    entries.insert(0, "rank", range(1, len(entries) + 1))
    csv_bytes = bp.entries_csv_bytes(entries)
    sha = __import__("hashlib").sha256(csv_bytes).hexdigest()
    cutoff = "2022-04-22T00:00:00+08:00"
    version = f"popular-test-{sha[:12]}"
    meta = {"version": version, "kind": "popular", "rule": bp.RULE, "data_cutoff": cutoff,
            "entries_file": bp.ENTRIES_FILE, "entries": len(entries), "entries_sha256": sha}
    path, _ = bp.write_artifact(tmp_path / "artifacts", version, csv_bytes, meta)
    return path


def run_import(dsn, path):
    meta, rows = ip.load_artifact(path)
    return ip.import_artifact(dsn, path, meta, rows)


def state(conn):
    versions = conn.execute("SELECT version, active, activated_at, checksum FROM artifact_versions ORDER BY version").fetchall()
    entries = conn.execute("SELECT version, rank, video_id, score FROM popular_videos ORDER BY version, rank").fetchall()
    videos = conn.execute("SELECT video_id, status, updated_at FROM videos ORDER BY video_id").fetchall()
    return versions, entries, videos


def test_import_activates_and_stores_metadata(db, dsn, tmp_path):
    path = make_artifact(tmp_path, {3: 5, 1: 5, 2: 9})
    assert run_import(dsn, path) == {"result": "inserted", "previous_active": None}
    row = db.execute("""SELECT active, data_cutoff = TIMESTAMPTZ '2022-04-22 00:00+08', generator, metadata->>'rule'
                        FROM artifact_versions WHERE version = %s""", (path.name,)).fetchone()
    assert row == (True, True, bp.RULE, bp.RULE)
    assert db.execute("SELECT rank, video_id, score FROM popular_videos ORDER BY rank").fetchall() == [
        (1, 2, 9.0), (2, 1, 5.0), (3, 3, 5.0)]


def test_reimport_changes_nothing(db, dsn, tmp_path):
    path = make_artifact(tmp_path, {1: 3, 2: 2})
    run_import(dsn, path)
    before = state(db)
    assert run_import(dsn, path)["result"] == "unchanged"
    assert run_import(dsn, path)["result"] == "unchanged"
    assert state(db) == before


def test_import_does_not_touch_videos_status(db, dsn, tmp_path):
    db.execute("UPDATE videos SET status = 'HIDDEN' WHERE video_id = 1")
    before = state(db)[2]
    run_import(dsn, make_artifact(tmp_path, {1: 3, 10: 2}))
    assert state(db)[2] == before


def test_new_version_replaces_active_and_old_one_can_be_reactivated(db, dsn, tmp_path):
    old = make_artifact(tmp_path, {1: 3})
    new = make_artifact(tmp_path, {2: 4, 1: 3})
    run_import(dsn, old)
    assert run_import(dsn, new) == {"result": "inserted", "previous_active": old.name}
    active = db.execute("SELECT version FROM artifact_versions WHERE active").fetchall()
    assert active == [(new.name,)]
    assert db.execute("SELECT count(*) FROM popular_videos WHERE version = %s", (old.name,)).fetchone() == (1,)
    assert run_import(dsn, old)["result"] == "reactivated"
    assert db.execute("SELECT version FROM artifact_versions WHERE active").fetchall() == [(old.name,)]


def test_unknown_video_aborts_and_keeps_previous_list(db, dsn, tmp_path):
    good = make_artifact(tmp_path, {1: 3})
    run_import(dsn, good)
    before = state(db)
    with pytest.raises(ip.ArtifactError, match="not in the videos table"):
        run_import(dsn, make_artifact(tmp_path, {2: 5, 999: 4}))
    assert state(db) == before


def test_failure_after_entries_are_written_rolls_back_everything(db, dsn, tmp_path, monkeypatch):
    good = make_artifact(tmp_path, {1: 3})
    run_import(dsn, good)
    before = state(db)
    # Make the very last step (activation) fail, after the version row and all entries were inserted.
    monkeypatch.setattr(ip, "ACTIVATE_SQL", "UPDATE artifact_versions SET no_such_column = 1 WHERE version = %s")
    with pytest.raises(psycopg.errors.UndefinedColumn):
        run_import(dsn, make_artifact(tmp_path, {2: 5, 3: 4}))
    assert state(db) == before, "no half-imported version, entries or activation change may remain"


def test_tampered_entries_file_is_rejected_before_touching_the_db(db, dsn, tmp_path):
    path = make_artifact(tmp_path, {1: 3, 2: 2})
    (path / bp.ENTRIES_FILE).write_text("rank,video_id,score\n1,2,9\n2,1,3\n")
    with pytest.raises(ip.ArtifactError, match="sha256"):
        ip.load_artifact(path)
    assert state(db)[0] == []


def test_real_artifact_shape_validates(tmp_path):
    path = make_artifact(tmp_path, {5: 1, 4: 1, 9: 7})
    meta, rows = ip.load_artifact(path)
    assert rows == [(1, 9, 7), (2, 4, 1), (3, 5, 1)]
