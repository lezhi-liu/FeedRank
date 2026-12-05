"""Build a versioned popular-list artifact from KuaiRand-Pure standard-exposure logs.

Usage:
    .venv/bin/python -I offline/build_popular.py            # T0 from offline/config/time_split.toml
    .venv/bin/python -I offline/build_popular.py --cutoff 2022-04-15T00:00:00+08:00

Rule `popular.long_view_count.v1` (baseline choice; the design doc does not define popularity):
- Source: standard (normal recommendation) exposure logs only. The random-exposure log is never
  read, and every row must have is_rand == 0 or the build aborts.
- Window: rows with time_ms strictly before the cutoff (T0). `date` and file names are not used.
- score(video) = number of rows with long_view == 1. The provided long_view label is used as-is.
- Order: score desc, then video_id asc. Videos with score 0 are not listed.
- Duplicates: every log row counts as one exposure record. Repeated (user, video) rows and rows
  identical in every column are NOT removed; their counts and their contribution to the
  scores are written to metadata.json so the effect stays visible.

Output: data/artifacts/popular/<version>/{popular.csv, metadata.json}. The version name contains the
cutoff and a hash of popular.csv, so the same inputs always give the same version. An existing
version directory is never rewritten. The raw CSVs are only read.
"""

import argparse
import hashlib
import json
import os
import shutil
import sys
import tempfile
import tomllib
from datetime import datetime, timezone
from pathlib import Path

import pandas as pd

STANDARD_LOGS = ["log_standard_4_08_to_4_21_pure.csv", "log_standard_4_22_to_5_08_pure.csv"]
NOT_USED_LOGS = ["log_random_4_22_to_5_08_pure.csv"]
VIDEO_BASIC = "video_features_basic_pure.csv"
LOG_COLUMNS = [
    "user_id", "video_id", "date", "hourmin", "time_ms", "is_click", "is_like", "is_follow",
    "is_comment", "is_forward", "is_hate", "long_view", "play_time_ms", "duration_ms",
    "profile_stay_time", "comment_stay_time", "is_profile_enter", "is_rand", "tab",
]

RULE = "popular.long_view_count.v1"
RULE_SLUG = "lvcount1"
RULE_DESCRIPTION = ("score = count of standard-log rows with long_view = 1 and time_ms < cutoff; "
                    "order by score desc, video_id asc; score-0 videos omitted")
DUPLICATE_POLICY = ("Each log row counts as one exposure record. Repeated (user_id, video_id) rows and "
                    "rows identical in every column are kept, not deduplicated; see stats.duplicates.")

DEFAULT_DATA_DIR = Path("data/raw/extracted/KuaiRand-Pure/data")
DEFAULT_OUT_DIR = Path("data/artifacts/popular")
DEFAULT_CONFIG = Path("offline/config/time_split.toml")
ENTRIES_FILE = "popular.csv"
METADATA_FILE = "metadata.json"


class BuildError(ValueError):
    pass


def load_cutoff(config_path: Path, override: str | None) -> tuple[datetime, dict]:
    """Return (cutoff, provenance). The cutoff must carry an explicit UTC offset."""
    if override is not None:
        cutoff = datetime.fromisoformat(override)
        source = {"source": "--cutoff", "status": "manual-override"}
    else:
        with open(config_path, "rb") as f:
            t0 = tomllib.load(f)["t0"]
        cutoff = t0["value"]
        source = {"source": str(config_path), "status": t0["status"]}
    if not isinstance(cutoff, datetime) or cutoff.utcoffset() is None:
        raise BuildError(f"cutoff {cutoff!r} must be a datetime with an explicit UTC offset")
    return cutoff, source


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def read_standard_logs(data_dir: Path, files: list[str]) -> pd.DataFrame:
    frames = []
    for name in files:
        df = pd.read_csv(data_dir / name)
        if list(df.columns) != LOG_COLUMNS:
            raise BuildError(f"{name}: unexpected columns {list(df.columns)}")
        df["source_file"] = name
        frames.append(df)
    return pd.concat(frames, ignore_index=True)


def validate_logs(logs: pd.DataFrame) -> None:
    """Fail loudly instead of cleaning: the rule's inputs must be exactly what it assumes."""
    used = ["video_id", "time_ms", "long_view", "is_rand"]
    nulls = {c: int(n) for c, n in logs[used].isna().sum().items() if n}
    if nulls:
        raise BuildError(f"missing values in {nulls}")
    rand = int((logs["is_rand"] != 0).sum())
    if rand:
        raise BuildError(f"{rand} rows with is_rand != 0 in the standard logs; random exposures must not be used")
    bad_label = sorted(set(logs["long_view"].unique()) - {0, 1})
    if bad_label:
        raise BuildError(f"long_view has values other than 0/1: {bad_label}")


def compute_popular(logs: pd.DataFrame, cutoff_ms: int) -> tuple[pd.DataFrame, dict]:
    """Return (entries with columns rank, video_id, score; stats)."""
    validate_logs(logs)
    in_window = logs["time_ms"] < cutoff_ms
    window = logs[in_window]

    scores = window.groupby("video_id")["long_view"].sum()
    scores = scores[scores > 0].rename("score").reset_index()
    entries = scores.sort_values(["score", "video_id"], ascending=[False, True], kind="mergesort")
    entries.insert(0, "rank", range(1, len(entries) + 1))
    entries = entries.astype({"rank": "int64", "video_id": "int64", "score": "int64"}).reset_index(drop=True)

    identical_extra = window.duplicated(subset=LOG_COLUMNS, keep="first")
    pair_counts = window.groupby(["user_id", "video_id"]).size()
    per_file = []
    for name, group in logs.groupby("source_file", sort=False):
        before = group["time_ms"] < cutoff_ms
        per_file.append({"file": name, "rows": int(len(group)), "rows_before_cutoff": int(before.sum()),
                         "rows_at_or_after_cutoff": int((~before).sum())})
    stats = {
        "rows_read": int(len(logs)),
        "rows_before_cutoff": int(in_window.sum()),
        "rows_at_or_after_cutoff_excluded": int((~in_window).sum()),
        "per_file": per_file,
        "window_time_ms_min": int(window["time_ms"].min()) if len(window) else None,
        "window_time_ms_max": int(window["time_ms"].max()) if len(window) else None,
        "long_view_positive_rows": int(window["long_view"].sum()),
        "videos_exposed_in_window": int(window["video_id"].nunique()),
        "videos_ranked": int(len(entries)),
        "videos_exposed_with_score_0_omitted": int(window["video_id"].nunique() - len(entries)),
        "duplicates": {
            "policy": DUPLICATE_POLICY,
            "fully_identical_extra_rows": int(identical_extra.sum()),
            "long_view_positives_from_fully_identical_extra_rows": int(window.loc[identical_extra, "long_view"].sum()),
            "user_video_pairs": int(len(pair_counts)),
            "user_video_pairs_seen_more_than_once": int((pair_counts > 1).sum()),
        },
    }
    return entries, stats


def check_catalog(entries: pd.DataFrame, data_dir: Path) -> None:
    catalog = set(pd.read_csv(data_dir / VIDEO_BASIC, usecols=["video_id"])["video_id"])
    missing = sorted(set(entries["video_id"]) - catalog)
    if missing:
        raise BuildError(f"{len(missing)} ranked video_ids are not in {VIDEO_BASIC}, e.g. {missing[:10]}")


def entries_csv_bytes(entries: pd.DataFrame) -> bytes:
    return entries[["rank", "video_id", "score"]].to_csv(index=False, lineterminator="\n").encode("utf-8")


def version_name(cutoff: datetime, entries_sha: str) -> str:
    """e.g. popular-lvcount1-t0_20220422T0000p0800-<sha12>; 'p'/'m' replace '+'/'-' of the UTC offset."""
    offset = cutoff.strftime("%z").replace("+", "p").replace("-", "m")
    return f"popular-{RULE_SLUG}-t0_{cutoff.strftime('%Y%m%dT%H%M')}{offset}-{entries_sha[:12]}"


def write_artifact(out_dir: Path, version: str, csv_bytes: bytes, metadata: dict) -> tuple[Path, bool]:
    """Write <out_dir>/<version>/ atomically. Returns (path, created). Never rewrites a version."""
    final = out_dir / version
    if final.exists():
        existing = json.loads((final / METADATA_FILE).read_text(encoding="utf-8"))
        if existing.get("entries_sha256") != metadata["entries_sha256"] or sha256(final / ENTRIES_FILE) != metadata["entries_sha256"]:
            raise BuildError(f"{final} exists with different content; refusing to overwrite an artifact version")
        return final, False
    out_dir.mkdir(parents=True, exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix=f".{version}.", dir=out_dir))
    try:
        (tmp / ENTRIES_FILE).write_bytes(csv_bytes)
        (tmp / METADATA_FILE).write_text(json.dumps(metadata, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        os.rename(tmp, final)
    except BaseException:
        shutil.rmtree(tmp, ignore_errors=True)
        raise
    return final, True


def build(data_dir: Path, out_dir: Path, cutoff: datetime, cutoff_source: dict,
          log_files: list[str] = STANDARD_LOGS) -> tuple[Path, bool, dict]:
    digests_before = {name: sha256(data_dir / name) for name in log_files}
    cutoff_ms = int(cutoff.timestamp() * 1000)
    entries, stats = compute_popular(read_standard_logs(data_dir, log_files), cutoff_ms)
    if entries.empty:
        raise BuildError("no video has a long_view positive before the cutoff; refusing to build an empty list")
    check_catalog(entries, data_dir)
    if {name: sha256(data_dir / name) for name in log_files} != digests_before:
        raise BuildError("a source CSV changed during the build")

    csv_bytes = entries_csv_bytes(entries)
    entries_sha = hashlib.sha256(csv_bytes).hexdigest()
    version = version_name(cutoff, entries_sha)
    metadata = {
        "version": version,
        "kind": "popular",
        "rule": RULE,
        "rule_description": RULE_DESCRIPTION,
        "data_cutoff": cutoff.isoformat(),
        "data_cutoff_ms": cutoff_ms,
        "data_cutoff_utc": cutoff.astimezone(timezone.utc).isoformat(),
        "cutoff_config": cutoff_source,
        "cutoff_comparison": "time_ms < data_cutoff_ms",
        "source_logs": [{"file": name, "sha256": digests_before[name]} for name in log_files],
        "logs_not_used": NOT_USED_LOGS,
        "entries_file": ENTRIES_FILE,
        "entries": int(len(entries)),
        "entries_sha256": entries_sha,
        "stats": stats,
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "generated_by": "offline/build_popular.py",
    }
    path, created = write_artifact(out_dir, version, csv_bytes, metadata)
    return path, created, metadata


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data-dir", type=Path, default=DEFAULT_DATA_DIR)
    ap.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    ap.add_argument("--config", type=Path, default=DEFAULT_CONFIG)
    ap.add_argument("--cutoff", help="ISO datetime with offset; overrides the config's T0")
    args = ap.parse_args()

    try:
        cutoff, source = load_cutoff(args.config, args.cutoff)
        print(f"Cutoff (T0): {cutoff.isoformat()} [{source['status']}, from {source['source']}]")
        path, created, meta = build(args.data_dir, args.out_dir, cutoff, source)
    except BuildError as e:
        print(f"Build aborted: {e}", file=sys.stderr)
        return 1
    s = meta["stats"]
    print(f"Rows read: {s['rows_read']:,}; before cutoff: {s['rows_before_cutoff']:,}; "
          f"excluded (at/after cutoff): {s['rows_at_or_after_cutoff_excluded']:,}")
    print(f"Long-view positives: {s['long_view_positive_rows']:,}; videos ranked: {meta['entries']:,} "
          f"(omitted with score 0: {s['videos_exposed_with_score_0_omitted']:,})")
    d = s["duplicates"]
    print(f"Duplicates kept: {d['fully_identical_extra_rows']:,} fully identical extra rows "
          f"(contributing {d['long_view_positives_from_fully_identical_extra_rows']:,} positives)")
    print(("Created " if created else "Already exists, unchanged: ") + str(path))
    return 0


if __name__ == "__main__":
    sys.exit(main())
