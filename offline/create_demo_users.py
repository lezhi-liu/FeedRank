"""Create demo users (real KuaiRand user ids) and issue the bearer tokens feed-api accepts.

Usage:
    .venv/bin/python -I offline/create_demo_users.py --user-id 0 --user-id 1
    .venv/bin/python -I offline/create_demo_users.py --user-id 0 --rotate     # issue a new token for user 0
    TOKEN=$(.venv/bin/python -I offline/create_demo_users.py --user-id 0 --rotate | cut -f2)

Output: one tab-separated line per requested user on stdout: `<user_id>\t<token or ->\t<status>`,
status `created` | `rotated` | `unchanged`. A token is printed only when it is issued; the database
stores only its sha256 (design doc §3.2/§4.4 `users`, V3 migration), so a lost token can only be rotated.

- Every id must exist in user_features_pure.csv (read-only; its sha256 is checked before and after
  reading). Unknown, malformed or repeated ids abort the run with the offending values; nothing is written.
- One transaction under an advisory lock: either every requested user is created/rotated, or nothing is.
- Idempotent: re-running without --rotate for existing users changes nothing.
- Tokens are dev-only demo credentials: "dt_" + 32 random bytes as unpadded base64url.
"""

import argparse
import base64
import csv
import hashlib
import os
import re
import secrets
import sys
from pathlib import Path

DEFAULT_CSV = Path("data/raw/extracted/KuaiRand-Pure/data/user_features_pure.csv")
DEFAULT_DSN = "postgresql://feedrank:feedrank@localhost:5434/feedrank"
USER_ID = re.compile(r"\d{1,18}")
TOKEN = re.compile(r"dt_[A-Za-z0-9_-]{43}")


class DemoUserError(ValueError):
    pass


def new_token() -> str:
    token = "dt_" + base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")
    assert TOKEN.fullmatch(token)
    return token


def token_sha256(token: str) -> str:
    """Same digest feed-api's DemoTokenAuthenticator computes: lower-case hex sha256 of the ASCII token."""
    return hashlib.sha256(token.encode("ascii")).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_user_ids(raw: list[str]) -> list[int]:
    bad = [r for r in raw if not USER_ID.fullmatch(r)]
    if bad:
        raise DemoUserError(f"user ids must be non-negative decimal integers: {bad}")
    ids = [int(r) for r in raw]
    repeated = sorted({i for i in ids if ids.count(i) > 1})
    if repeated:
        raise DemoUserError(f"user ids given more than once: {repeated}")
    return ids


def known_user_ids(csv_path: Path) -> set[int]:
    """All user_id values of user_features_pure.csv. Aborts on a bad header or an unparsable id (with line numbers)."""
    digest_before = sha256_file(csv_path)
    ids: set[int] = set()
    errors: list[str] = []
    with csv_path.open(newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        header = next(reader, None)
        if not header or header[0] != "user_id":
            raise DemoUserError(f"{csv_path}: first column must be user_id, got {header[:1] if header else None}")
        for line_no, row in enumerate(reader, start=2):
            value = row[0].strip() if row else ""
            if not USER_ID.fullmatch(value):
                errors.append(f"line {line_no}: user_id={value!r}")
                continue
            ids.add(int(value))
    if errors:
        raise DemoUserError(f"{csv_path}: {len(errors)} invalid user_id values: " + "; ".join(errors[:20]))
    if sha256_file(csv_path) != digest_before:
        raise DemoUserError(f"{csv_path} changed while it was being read")
    return ids


def create_users(dsn: str, user_ids: list[int], rotate: bool) -> list[tuple[int, str | None, str]]:
    """Returns (user_id, token or None, status) per requested id, in request order. All-or-nothing."""
    import psycopg

    results: list[tuple[int, str | None, str]] = []
    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute("SELECT to_regclass('public.users')")
        if cur.fetchone()[0] is None:
            raise SystemExit("Table users does not exist. Start feed-api once so Flyway runs the migrations.")
        cur.execute("SELECT pg_advisory_xact_lock(hashtext('users:demo'))")
        cur.execute("SELECT user_id FROM users WHERE user_id = ANY(%s)", (user_ids,))
        existing = {row[0] for row in cur.fetchall()}
        for user_id in user_ids:
            if user_id in existing and not rotate:
                results.append((user_id, None, "unchanged"))
                continue
            token = new_token()
            if user_id in existing:
                cur.execute("UPDATE users SET demo_token_sha256 = %s, token_issued_at = now() WHERE user_id = %s",
                            (token_sha256(token), user_id))
                results.append((user_id, token, "rotated"))
            else:
                cur.execute("INSERT INTO users (user_id, demo_token_sha256) VALUES (%s, %s)",
                            (user_id, token_sha256(token)))
                results.append((user_id, token, "created"))
        # Connection context manager commits here; any exception above rolls everything back.
    return results


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--user-id", action="append", required=True, help="KuaiRand user_id; repeat for several users")
    ap.add_argument("--rotate", action="store_true", help="issue a new token for users that already exist")
    ap.add_argument("--csv", type=Path, default=DEFAULT_CSV)
    ap.add_argument("--dsn", default=os.environ.get("FEEDRANK_PG_DSN", DEFAULT_DSN))
    args = ap.parse_args()

    try:
        user_ids = parse_user_ids(args.user_id)
        unknown = sorted(set(user_ids) - known_user_ids(args.csv))
        if unknown:
            raise DemoUserError(f"not KuaiRand users (absent from {args.csv.name}): {unknown}")
        results = create_users(args.dsn, user_ids, args.rotate)
    except DemoUserError as e:
        print(f"Aborted; nothing was changed: {e}", file=sys.stderr)
        return 1
    for user_id, token, status in results:
        print(f"{user_id}\t{token or '-'}\t{status}")
    counts = {s: sum(1 for r in results if r[2] == s) for s in ("created", "rotated", "unchanged")}
    print(f"Committed: {counts}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
