"""Import a popular-list artifact (from build_popular.py) into PostgreSQL and make it the active list.

Usage:
    .venv/bin/python -I offline/import_popular.py data/artifacts/popular/<version> \
        [--dsn postgresql://feedrank:feedrank@localhost:5434/feedrank]

- The schema is owned by feed-api's Flyway migrations (V2): start feed-api once before importing.
- All-or-nothing: the artifact is validated first, then one transaction inserts the version
  (inactive), copies its entries, checks them and only then switches `active` to it. Any failure
  rolls everything back, so the previously active list keeps serving.
- Idempotent: re-importing a version that already exists with the same checksum writes nothing
  (if it is not the active version, it is re-activated, which is how to roll back).
- Only artifact_versions / popular_videos are written; the videos table, including the
  platform-owned `status`, is never touched. Every listed video_id must already be in `videos`.
"""

import argparse
import csv
import hashlib
import json
import os
import sys
from pathlib import Path

DEFAULT_DSN = "postgresql://feedrank:feedrank@localhost:5434/feedrank"
KIND = "popular"
ENTRIES_HEADER = ["rank", "video_id", "score"]
REQUIRED_METADATA = ["version", "kind", "rule", "data_cutoff", "entries_file", "entries", "entries_sha256"]


class ArtifactError(ValueError):
    pass


def load_artifact(artifact_dir: Path) -> tuple[dict, list[tuple[int, int, int]]]:
    """Read and validate metadata.json and the entries file. Returns (metadata, [(rank, video_id, score)])."""
    meta = json.loads((artifact_dir / "metadata.json").read_text(encoding="utf-8"))
    missing = [k for k in REQUIRED_METADATA if k not in meta]
    if missing:
        raise ArtifactError(f"metadata.json lacks {missing}")
    if meta["kind"] != KIND:
        raise ArtifactError(f"kind is {meta['kind']!r}, expected {KIND!r}")
    if artifact_dir.name != meta["version"]:
        raise ArtifactError(f"directory name {artifact_dir.name!r} differs from version {meta['version']!r}")

    data = (artifact_dir / meta["entries_file"]).read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if digest != meta["entries_sha256"]:
        raise ArtifactError(f"{meta['entries_file']} sha256 {digest} does not match metadata {meta['entries_sha256']}")

    reader = csv.reader(data.decode("utf-8").splitlines())
    if next(reader, None) != ENTRIES_HEADER:
        raise ArtifactError(f"{meta['entries_file']} header must be {ENTRIES_HEADER}")
    rows = []
    for line, rec in enumerate(reader, start=2):
        try:
            rank, video_id, score = (int(v) for v in rec)
        except ValueError:
            raise ArtifactError(f"line {line}: expected three integers, got {rec}") from None
        rows.append((rank, video_id, score))

    if len(rows) != meta["entries"]:
        raise ArtifactError(f"{len(rows)} entries, metadata says {meta['entries']}")
    if [r[0] for r in rows] != list(range(1, len(rows) + 1)):
        raise ArtifactError("ranks must be exactly 1..N in file order")
    if len({r[1] for r in rows}) != len(rows):
        raise ArtifactError("duplicate video_id in entries")
    if any(r[2] < 0 for r in rows):
        raise ArtifactError("negative score")
    order = [(-r[2], r[1]) for r in rows]
    if order != sorted(order):
        raise ArtifactError("entries are not ordered by score desc, video_id asc")
    return meta, rows


# Kept as module-level statements so tests can make a late step fail and check the rollback.
DEACTIVATE_SQL = "UPDATE artifact_versions SET active = false WHERE kind = %s AND active AND version <> %s"
ACTIVATE_SQL = "UPDATE artifact_versions SET active = true, activated_at = now() WHERE version = %s AND NOT active"


def import_artifact(dsn: str, artifact_dir: Path, meta: dict, rows: list[tuple[int, int, int]]) -> dict:
    """Returns {"result": "inserted" | "reactivated" | "unchanged", "previous_active": version or None}."""
    import psycopg
    from psycopg.types.json import Jsonb

    version = meta["version"]
    with psycopg.connect(dsn) as conn, conn.cursor() as cur:
        cur.execute("SELECT to_regclass('public.artifact_versions'), to_regclass('public.popular_videos')")
        if None in cur.fetchone():
            raise SystemExit("Tables artifact_versions / popular_videos do not exist. "
                             "Start feed-api once so Flyway runs the migrations.")
        # Serialize concurrent imports of this kind; released at commit/rollback.
        cur.execute("SELECT pg_advisory_xact_lock(hashtext('artifact_versions:' || %s))", (KIND,))
        cur.execute("SELECT version FROM artifact_versions WHERE kind = %s AND active", (KIND,))
        row = cur.fetchone()
        previous_active = row[0] if row else None

        cur.execute("SELECT kind, checksum FROM artifact_versions WHERE version = %s", (version,))
        existing = cur.fetchone()
        if existing is not None:
            if existing != (KIND, meta["entries_sha256"]):
                raise ArtifactError(f"version {version} already exists with different content {existing}")
            cur.execute("SELECT count(*) FROM popular_videos WHERE version = %s", (version,))
            if cur.fetchone()[0] != len(rows):
                raise ArtifactError(f"version {version} exists but its stored entry count differs")
            result = "unchanged" if previous_active == version else "reactivated"
        else:
            video_ids = [r[1] for r in rows]
            cur.execute("SELECT count(*) FROM unnest(%s::bigint[]) AS e(id) "
                        "WHERE NOT EXISTS (SELECT 1 FROM videos v WHERE v.video_id = e.id)", (video_ids,))
            unknown = cur.fetchone()[0]
            if unknown:
                raise ArtifactError(f"{unknown} video_ids are not in the videos table; run import_videos.py first")
            cur.execute(
                """INSERT INTO artifact_versions (version, kind, path, checksum, data_cutoff, generator, metadata)
                   VALUES (%s, %s, %s, %s, %s::timestamptz, %s, %s)""",
                (version, KIND, str(artifact_dir), meta["entries_sha256"], meta["data_cutoff"], meta["rule"], Jsonb(meta)))
            with cur.copy("COPY popular_videos (version, rank, video_id, score) FROM STDIN") as copy:
                for rank, video_id, score in rows:
                    copy.write_row((version, rank, video_id, score))
            cur.execute("SELECT count(*), min(rank), max(rank) FROM popular_videos WHERE version = %s", (version,))
            if cur.fetchone() != (len(rows), 1, len(rows)):
                raise ArtifactError("stored entries do not match the artifact")
            result = "inserted"

        if result != "unchanged":
            cur.execute(DEACTIVATE_SQL, (KIND, version))
            cur.execute(ACTIVATE_SQL, (version,))
        cur.execute("SELECT count(*) FROM artifact_versions WHERE kind = %s AND active AND version = %s", (KIND, version))
        if cur.fetchone()[0] != 1:
            raise ArtifactError(f"version {version} is not active after import")
        if result == "inserted":
            cur.execute("ANALYZE popular_videos")  # fresh planner stats after the bulk COPY
        # Connection context manager commits here; any exception above rolls everything back.
    return {"result": result, "previous_active": previous_active}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("artifact_dir", type=Path, help="data/artifacts/popular/<version>")
    ap.add_argument("--dsn", default=os.environ.get("FEEDRANK_PG_DSN", DEFAULT_DSN))
    ap.add_argument("--dry-run", action="store_true", help="validate the artifact only; do not touch the database")
    args = ap.parse_args()

    try:
        meta, rows = load_artifact(args.artifact_dir)
        print(f"Artifact {meta['version']}: {len(rows)} entries, rule {meta['rule']}, cutoff {meta['data_cutoff']}")
        if args.dry_run:
            print("Dry run: database not touched.")
            return 0
        outcome = import_artifact(args.dsn, args.artifact_dir, meta, rows)
    except ArtifactError as e:
        print(f"Import aborted; nothing was changed: {e}", file=sys.stderr)
        return 1
    print(f"Import committed: {outcome['result']}; active popular version is now {meta['version']} "
          f"(previous: {outcome['previous_active']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
