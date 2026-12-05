"""create_demo_users.py: argument/CSV validation (no DB) and the users table on a real PostgreSQL.

DB tests use a throwaway database on the compose server (FEEDRANK_TEST_PG_DSN, default localhost:5434),
built from feed-api's Flyway SQL files, and are skipped when that server is not reachable
(they fail instead with FEEDRANK_REQUIRE_DB=1, as in CI).
"""

import os
import subprocess
import sys
import uuid
from pathlib import Path

import pytest
from conftest import db_unreachable

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import create_demo_users as cdu  # noqa: E402

ADMIN_DSN = os.environ.get("FEEDRANK_TEST_PG_DSN", "postgresql://feedrank:feedrank@localhost:5434/feedrank")
MIGRATIONS = Path(__file__).resolve().parents[2] / "feed-api/src/main/resources/db/migration"
SCRIPT = Path(__file__).resolve().parents[1] / "create_demo_users.py"


# ---- no database ----

def test_token_format_and_hash_match_feed_api():
    token = cdu.new_token()
    assert cdu.TOKEN.fullmatch(token)
    assert cdu.new_token() != token
    # Same vector as FeedIntegrationTestBase.TOKEN_A in feed-api: both sides must hash identically.
    assert cdu.token_sha256("dt_" + "A" * 43) == "1170216f30dc013c90b91c04f16ae2e5949c0a5ac0bbd4e6f9617746757bb9da"


@pytest.mark.parametrize("raw", [["-1"], ["1.0"], ["0x10"], ["+5"], [""], ["abc"]])
def test_malformed_user_ids_abort(raw):
    with pytest.raises(cdu.DemoUserError):
        cdu.parse_user_ids(raw)


def test_repeated_user_ids_abort():
    with pytest.raises(cdu.DemoUserError, match=r"more than once: \[3\]"):
        cdu.parse_user_ids(["3", "4", "3"])


def write_csv(tmp_path: Path, text: str) -> Path:
    p = tmp_path / "user_features_pure.csv"
    p.write_text(text, encoding="utf-8")
    return p


def test_known_user_ids_reads_first_column(tmp_path):
    p = write_csv(tmp_path, "user_id,user_active_degree\n0,full_active\n5,high_active\n")
    assert cdu.known_user_ids(p) == {0, 5}


def test_bad_user_id_in_csv_aborts_with_line_numbers(tmp_path):
    p = write_csv(tmp_path, "user_id,x\n0,a\n,b\n7.5,c\n")
    with pytest.raises(cdu.DemoUserError, match=r"line 3: user_id=''; line 4: user_id='7.5'"):
        cdu.known_user_ids(p)


def test_wrong_header_aborts(tmp_path):
    with pytest.raises(cdu.DemoUserError, match="first column must be user_id"):
        cdu.known_user_ids(write_csv(tmp_path, "video_id,x\n1,a\n"))


def test_real_user_features_file_is_read_unchanged():
    path = Path(__file__).resolve().parents[2] / cdu.DEFAULT_CSV
    if not path.exists():
        pytest.skip(f"raw data not present: {path}")
    before = cdu.sha256_file(path)
    ids = cdu.known_user_ids(path)
    assert len(ids) == 27_285 and 0 in ids  # data_audit.md: 27,285 users, user_id 0 present
    assert cdu.sha256_file(path) == before


# ---- real PostgreSQL ----

psycopg = pytest.importorskip("psycopg")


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
        conn.execute("TRUNCATE users")
        yield conn


def users(conn):
    return conn.execute("SELECT user_id, demo_token_sha256, created_at, token_issued_at FROM users ORDER BY user_id").fetchall()


def test_create_stores_only_the_token_hash(db, dsn):
    results = cdu.create_users(dsn, [5, 3], rotate=False)
    assert [(r[0], r[2]) for r in results] == [(5, "created"), (3, "created")]
    stored = {row[0]: row[1] for row in users(db)}
    for user_id, token, _ in results:
        assert stored[user_id] == cdu.token_sha256(token)
        assert token not in stored[user_id]


def test_rerun_without_rotate_changes_nothing(db, dsn):
    cdu.create_users(dsn, [1, 2], rotate=False)
    before = users(db)
    assert cdu.create_users(dsn, [1, 2], rotate=False) == [(1, None, "unchanged"), (2, None, "unchanged")]
    assert users(db) == before


def test_mixed_new_and_existing(db, dsn):
    cdu.create_users(dsn, [1], rotate=False)
    results = cdu.create_users(dsn, [1, 2], rotate=False)
    assert [(r[0], r[2]) for r in results] == [(1, "unchanged"), (2, "created")]


def test_rotate_replaces_the_hash_of_listed_users_only(db, dsn):
    cdu.create_users(dsn, [1, 2], rotate=False)
    before = {row[0]: row for row in users(db)}
    (user_id, token, status), = cdu.create_users(dsn, [1], rotate=True)
    after = {row[0]: row for row in users(db)}
    assert (user_id, status) == (1, "rotated")
    assert after[1][1] == cdu.token_sha256(token) != before[1][1]
    assert after[1][2] == before[1][2]          # created_at kept
    assert after[1][3] >= before[1][3]          # token_issued_at moved
    assert after[2] == before[2]


def test_failure_mid_run_rolls_back_everything(db, dsn, monkeypatch):
    calls = {"n": 0}
    real = cdu.new_token

    def flaky():
        calls["n"] += 1
        if calls["n"] == 2:
            raise RuntimeError("injected failure after the first insert")
        return real()

    monkeypatch.setattr(cdu, "new_token", flaky)
    with pytest.raises(RuntimeError):
        cdu.create_users(dsn, [1, 2], rotate=False)
    assert users(db) == []


def test_cli_rejects_unknown_users_and_writes_nothing(db, dsn, tmp_path):
    csv_path = write_csv(tmp_path, "user_id,x\n0,a\n1,b\n")
    res = subprocess.run([sys.executable, "-I", str(SCRIPT), "--csv", str(csv_path), "--dsn", dsn,
                          "--user-id", "0", "--user-id", "99"], capture_output=True, text=True)
    assert res.returncode == 1
    assert "[99]" in res.stderr
    assert users(db) == []


def test_cli_prints_tab_separated_tokens(db, dsn, tmp_path):
    csv_path = write_csv(tmp_path, "user_id,x\n0,a\n1,b\n")
    res = subprocess.run([sys.executable, "-I", str(SCRIPT), "--csv", str(csv_path), "--dsn", dsn,
                          "--user-id", "0"], capture_output=True, text=True, check=True)
    user_id, token, status = res.stdout.strip().split("\t")
    assert (user_id, status) == ("0", "created") and cdu.TOKEN.fullmatch(token)
    assert users(db)[0][1] == cdu.token_sha256(token)
