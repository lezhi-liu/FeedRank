"""Import KuaiRand-Pure video metadata into the PostgreSQL `videos` table.

Usage:
    .venv/bin/python -I offline/import_videos.py \
        --csv data/raw/extracted/KuaiRand-Pure/data/video_features_basic_pure.csv \
        --dsn postgresql://feedrank:feedrank@localhost:5434/feedrank

- The schema is owned by feed-api's Flyway migrations: start feed-api once before importing.
- Idempotent: rows are upserted by video_id; re-running with the same CSV changes nothing.
- All-or-nothing: every row is validated first. If any row is invalid, the import aborts and
  lists the offending lines, without writing anything. Rows are never skipped silently.
- Blank optional fields are kept as NULL (video_duration, music_type) or {} (tag) and counted.
- The CSV is opened read-only and never modified. `status` is platform-owned and not overwritten.
"""

import argparse
import csv
import hashlib
import os
import sys
from collections import Counter
from datetime import date
from pathlib import Path

EXPECTED_HEADER = [
    "video_id", "author_id", "video_type", "upload_dt", "upload_type", "visible_status",
    "video_duration", "server_width", "server_height", "music_id", "music_type", "tag",
]

# Columns written by the importer, in order. `status`, `created_at`, `updated_at` use DB defaults.
DB_COLUMNS = [
    "video_id", "author_id", "video_type", "upload_date", "upload_type", "visible_status",
    "duration_ms", "server_width", "server_height", "music_id", "music_type", "tags",
]

DEFAULT_CSV = Path("data/raw/extracted/KuaiRand-Pure/data/video_features_basic_pure.csv")
DEFAULT_DSN = "postgresql://feedrank:feedrank@localhost:5434/feedrank"
INT64_MAX = 2**63 - 1
INT32_MAX = 2**31 - 1
INT16_MAX = 2**15 - 1


class RowError(ValueError):
    pass


def parse_int(raw: str, field: str, *, required: bool, min_value: int | None = None,
              max_value: int = INT64_MAX) -> int | None:
    """Parse an integer that pandas may have written as a float ("720.0"). Rejects real fractions."""
    s = raw.strip()
    if s == "":
        if required:
            raise RowError(f"{field} is blank")
        return None
    try:
        value = int(s)
    except ValueError:
        try:
            f = float(s)
        except ValueError:
            raise RowError(f"{field}={raw!r} is not a number") from None
        if not f.is_integer():
            raise RowError(f"{field}={raw!r} is not an integer")
        value = int(f)
    if min_value is not None and value < min_value:
        raise RowError(f"{field}={value} is below {min_value}")
    if value > max_value:
        raise RowError(f"{field}={value} is above {max_value}")
    return value


def parse_text(raw: str, field: str) -> str:
    s = raw.strip()
    if s == "":
        raise RowError(f"{field} is blank")
    return s


def parse_tags(raw: str) -> list[int]:
    s = raw.strip()
    if s == "":
        return []
    tags = []
    for part in s.split(","):
        tags.append(parse_int(part, "tag", required=True, min_value=0, max_value=INT32_MAX))
    return tags


def parse_row(rec: dict[str, str]) -> tuple:
    """Map one CSV record to a tuple in DB_COLUMNS order. Raises RowError if invalid."""
    try:
        upload_date = date.fromisoformat(rec["upload_dt"].strip())
    except ValueError:
        raise RowError(f"upload_dt={rec['upload_dt']!r} is not an ISO date") from None
    return (
        parse_int(rec["video_id"], "video_id", required=True, min_value=0),
        parse_int(rec["author_id"], "author_id", required=True, min_value=0),
        parse_text(rec["video_type"], "video_type"),
        upload_date,
        parse_text(rec["upload_type"], "upload_type"),
        parse_int(rec["visible_status"], "visible_status", required=True, max_value=INT16_MAX),
        parse_int(rec["video_duration"], "video_duration", required=False, min_value=1, max_value=INT32_MAX),
        parse_int(rec["server_width"], "server_width", required=True, min_value=1, max_value=INT32_MAX),
        parse_int(rec["server_height"], "server_height", required=True, min_value=1, max_value=INT32_MAX),
        parse_int(rec["music_id"], "music_id", required=True, min_value=0),
        parse_int(rec["music_type"], "music_type", required=False, max_value=INT16_MAX),
        parse_tags(rec["tag"]),
    )


def read_and_validate(csv_path: Path) -> tuple[list[tuple], list[str], Counter]:
    """Return (rows, errors, blank_counts). Errors are 'line N: message' strings."""
    rows, errors, blanks = [], [], Counter()
    seen: dict[int, int] = {}
    with open(csv_path, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        if reader.fieldnames != EXPECTED_HEADER:
            raise SystemExit(f"Unexpected CSV header.\n  expected: {EXPECTED_HEADER}\n  got:      {reader.fieldnames}")
        for rec in reader:
            line = reader.line_num
            if None in rec or any(v is None for v in rec.values()):
                errors.append(f"line {line}: wrong number of fields")
                continue
            try:
                row = parse_row(rec)
            except RowError as e:
                errors.append(f"line {line}: {e}")
                continue
            vid = row[0]
            if vid in seen:
                errors.append(f"line {line}: duplicate video_id {vid} (first at line {seen[vid]})")
                continue
            seen[vid] = line
            for field in ("video_duration", "music_type", "tag"):
                if rec[field].strip() == "":
                    blanks[field] += 1
            rows.append(row)
    return rows, errors, blanks


UPSERT_SQL = f"""
INSERT INTO videos ({", ".join(DB_COLUMNS)})
SELECT {", ".join(DB_COLUMNS)} FROM staging_videos
ON CONFLICT (video_id) DO UPDATE SET
    {", ".join(f"{c} = EXCLUDED.{c}" for c in DB_COLUMNS[1:])},
    updated_at = now()
WHERE ({", ".join(f"videos.{c}" for c in DB_COLUMNS[1:])})
      IS DISTINCT FROM ({", ".join(f"EXCLUDED.{c}" for c in DB_COLUMNS[1:])})
RETURNING (xmax = 0) AS inserted
"""


def write_rows(dsn: str, rows: list[tuple]) -> dict[str, int]:
    import psycopg

    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute("SELECT to_regclass('public.videos')")
        if cur.fetchone()[0] is None:
            raise SystemExit("Table 'videos' does not exist. Start feed-api once so Flyway runs the migrations.")
        cur.execute("CREATE TEMP TABLE staging_videos (LIKE videos INCLUDING DEFAULTS) ON COMMIT DROP")
        with cur.copy(f"COPY staging_videos ({', '.join(DB_COLUMNS)}) FROM STDIN") as copy:
            for row in rows:
                copy.write_row(row)
        cur.execute(UPSERT_SQL)
        flags = [r[0] for r in cur.fetchall()]
        cur.execute("SELECT count(*) FROM videos WHERE video_id <> ALL(%s)", ([r[0] for r in rows],))
        not_in_csv = cur.fetchone()[0]
        cur.execute("SELECT count(*) FROM videos")
        total = cur.fetchone()[0]
        # Connection context manager commits here; any exception above rolls everything back.
    inserted = sum(flags)
    updated = len(flags) - inserted
    return {"inserted": inserted, "updated": updated, "unchanged": len(rows) - len(flags),
            "db_rows_not_in_csv": not_in_csv, "db_total": total}


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--csv", type=Path, default=DEFAULT_CSV)
    ap.add_argument("--dsn", default=os.environ.get("FEEDRANK_PG_DSN", DEFAULT_DSN))
    ap.add_argument("--dry-run", action="store_true", help="validate only; do not touch the database")
    args = ap.parse_args()

    digest_before = sha256(args.csv)
    rows, errors, blanks = read_and_validate(args.csv)
    print(f"CSV: {args.csv} (sha256 {digest_before[:16]}...)")
    print(f"Valid rows: {len(rows)}; invalid rows: {len(errors)}")
    print(f"Blank optional fields kept (not dropped): video_duration->NULL {blanks['video_duration']}, "
          f"music_type->NULL {blanks['music_type']}, tag->{{}} {blanks['tag']}")
    if errors:
        print("Import aborted; nothing was written. Invalid rows:", file=sys.stderr)
        for e in errors[:50]:
            print("  " + e, file=sys.stderr)
        if len(errors) > 50:
            print(f"  ... and {len(errors) - 50} more", file=sys.stderr)
        return 1
    if args.dry_run:
        print("Dry run: database not touched.")
        return 0

    stats = write_rows(args.dsn, rows)
    assert sha256(args.csv) == digest_before, "CSV changed during import"
    print("Import committed: " + ", ".join(f"{k}={v}" for k, v in stats.items()))
    if stats["db_rows_not_in_csv"]:
        print(f"Note: {stats['db_rows_not_in_csv']} rows in the DB are not in this CSV; they were left untouched.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
