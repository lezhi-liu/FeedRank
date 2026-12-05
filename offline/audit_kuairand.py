"""Read-only audit of the raw KuaiRand-Pure CSVs; writes docs/data_audit.md.

Usage:
    .venv/bin/python -I offline/audit_kuairand.py \
        --data-dir data/raw/extracted/KuaiRand-Pure/data --out docs/data_audit.md

The raw CSVs are only read, never modified. No rows are dropped or deduplicated.
"""

import argparse
import hashlib
from datetime import datetime, timezone, timedelta
from pathlib import Path

import pandas as pd

STANDARD_LOGS = ["log_standard_4_08_to_4_21_pure.csv", "log_standard_4_22_to_5_08_pure.csv"]
RANDOM_LOGS = ["log_random_4_22_to_5_08_pure.csv"]
USER_FEATS = "user_features_pure.csv"
VIDEO_BASIC = "video_features_basic_pure.csv"
VIDEO_STAT = "video_features_statistic_pure.csv"
TARGETS = ["long_view", "is_like"]
BEIJING = timezone(timedelta(hours=8))  # Assumption: Kuaishou logs are in China time (UTC+8).

ARCHIVE_MD5 = "0820331067a3784d9691136f772b35a7"


def md_table(df: pd.DataFrame) -> str:
    cols = [str(c) for c in df.columns]
    lines = ["| " + " | ".join(cols) + " |", "|" + "---|" * len(cols)]
    for row in df.itertuples(index=False):
        lines.append("| " + " | ".join(str(v) for v in row) + " |")
    return "\n".join(lines)


def fmt_int(n) -> str:
    return f"{int(n):,}"


def fmt_ts(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, tz=BEIJING).strftime("%Y-%m-%d %H:%M:%S")


def file_md5(path: Path) -> str:
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def schema_section(name: str, df: pd.DataFrame, path: Path) -> str:
    schema = pd.DataFrame({
        "column": df.columns,
        "dtype": [str(t) for t in df.dtypes],
        "missing": [fmt_int(df[c].isna().sum()) for c in df.columns],
        "n_unique": [fmt_int(df[c].nunique(dropna=True)) for c in df.columns],
    })
    return (
        f"### `{name}`\n\n"
        f"- Rows (excluding header): **{fmt_int(len(df))}**; columns: {df.shape[1]}; "
        f"size: {path.stat().st_size / 2**20:.1f} MiB\n\n"
        + md_table(schema) + "\n"
    )


def log_overview(name: str, df: pd.DataFrame) -> dict:
    return {
        "file": name,
        "rows": fmt_int(len(df)),
        "users": fmt_int(df["user_id"].nunique()),
        "videos": fmt_int(df["video_id"].nunique()),
        "date_min": int(df["date"].min()),
        "date_max": int(df["date"].max()),
        "time_ms_min (UTC+8)": fmt_ts(df["time_ms"].min()),
        "time_ms_max (UTC+8)": fmt_ts(df["time_ms"].max()),
        "is_rand values": dict(sorted(df["is_rand"].value_counts().to_dict().items())),
    }


def target_stats(group: str, df: pd.DataFrame) -> list[dict]:
    rows = []
    for t in TARGETS:
        s = df[t]
        vc = s.value_counts(dropna=True).sort_index().to_dict()
        pos = int((s == 1).sum())
        non_null = int(s.notna().sum())
        rows.append({
            "group": group,
            "target": t,
            "rows": fmt_int(len(s)),
            "value counts": {int(k): fmt_int(v) for k, v in vc.items()},
            "missing": fmt_int(s.isna().sum()),
            "positives": fmt_int(pos),
            "positive rate": f"{pos / non_null:.4%}" if non_null else "n/a",
        })
    return rows


def long_view_rule_check(group: str, df: pd.DataFrame) -> dict:
    """Compare long_view with the official rule, splitting out rows with duration_ms <= 0."""
    expected = ((df["duration_ms"] <= 18_000) & (df["play_time_ms"] >= df["duration_ms"])) | (
        (df["duration_ms"] > 18_000) & (df["play_time_ms"] >= 18_000)
    )
    mis = expected.astype(int) != df["long_view"]
    bad_dur = df["duration_ms"] <= 0
    rest = mis & ~bad_dur
    return {
        "group": group,
        "rows": fmt_int(len(df)),
        "disagreements": f"{fmt_int(mis.sum())} ({mis.mean():.2%})",
        "...with duration_ms <= 0": fmt_int((mis & bad_dur).sum()),
        "...with duration_ms > 0": fmt_int(rest.sum()),
        "of those: label=1, rule=0": fmt_int((rest & (df["long_view"] == 1)).sum()),
        "median (duration - play) ms when label=1, rule=0": (
            int((df.loc[rest & (df["long_view"] == 1), "duration_ms"]
                 - df.loc[rest & (df["long_view"] == 1), "play_time_ms"]).median())
            if (rest & (df["long_view"] == 1)).any() else "n/a"),
    }


def time_label_offset(df: pd.DataFrame) -> pd.Series:
    """Minutes between time_ms (as UTC+8) and the hour implied by date + hourmin."""
    local = pd.to_datetime(df["time_ms"], unit="ms", utc=True).dt.tz_convert("Asia/Shanghai").dt.tz_localize(None)
    label = pd.to_datetime(df["date"].astype(str), format="%Y%m%d") + pd.to_timedelta(df["hourmin"] // 100, unit="h")
    return (local - label).dt.total_seconds() / 60


def join_coverage(group: str, df: pd.DataFrame, users: pd.DataFrame, vbasic: pd.DataFrame,
                  vstat: pd.DataFrame) -> list[dict]:
    out = []
    for key, table, tname in [
        ("user_id", users, USER_FEATS),
        ("video_id", vbasic, VIDEO_BASIC),
        ("video_id", vstat, VIDEO_STAT),
    ]:
        ids = pd.Index(df[key].unique())
        hit_ids = ids.isin(table[key])
        row_hit = df[key].isin(table[key])
        out.append({
            "log group": group,
            "key -> table": f"{key} -> {tname}",
            "distinct ids": fmt_int(len(ids)),
            "ids missing in table": fmt_int((~hit_ids).sum()),
            "rows matched": f"{row_hit.mean():.4%}",
        })
    return out


def pick_example_user(df: pd.DataFrame, min_rows: int = 10) -> int:
    """Deterministic: the smallest user_id with at least `min_rows` standard interactions."""
    counts = df.groupby("user_id").size()
    return int(counts[counts >= min_rows].index.min())


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--data-dir", type=Path, default=Path("data/raw/extracted/KuaiRand-Pure/data"))
    ap.add_argument("--archive", type=Path, default=Path("data/raw/KuaiRand-Pure.tar.gz"))
    ap.add_argument("--out", type=Path, default=Path("docs/data_audit.md"))
    args = ap.parse_args()

    d = args.data_dir
    csvs = sorted(p for p in d.glob("*.csv"))
    print(f"Reading {len(csvs)} CSV files from {d}")
    frames = {p.name: pd.read_csv(p) for p in csvs}

    expected = set(STANDARD_LOGS + RANDOM_LOGS + [USER_FEATS, VIDEO_BASIC, VIDEO_STAT])
    missing_files = expected - set(frames)
    if missing_files:
        raise SystemExit(f"Missing expected files: {sorted(missing_files)}")

    std = pd.concat([frames[f].assign(_file=f) for f in STANDARD_LOGS], ignore_index=True)
    rnd = pd.concat([frames[f].assign(_file=f) for f in RANDOM_LOGS], ignore_index=True)
    users, vbasic, vstat = frames[USER_FEATS], frames[VIDEO_BASIC], frames[VIDEO_STAT]

    archive_md5 = file_md5(args.archive) if args.archive.exists() else "archive not found"
    md5_ok = archive_md5 == ARCHIVE_MD5

    S = []  # report sections
    S.append("# KuaiRand-Pure Data Audit (Slice 0)\n")
    S.append(
        "> Generated by `offline/audit_kuairand.py` "
        f"at {datetime.now(BEIJING).strftime('%Y-%m-%d %H:%M %Z')}. Do not hand-edit sections 1-7; "
        "re-run the script instead. Raw CSVs were only read; no rows were removed or modified.\n\n"
        "Legend: **[Computed]** = computed from the local files by this script; "
        "**[Official]** = quoted from https://kuairand.com/ ; "
        "**[To confirm]** = assumption or open question.\n"
    )

    # 0. Provenance
    S.append("## 0. Provenance [Computed]\n")
    S.append(
        f"- Source: https://zenodo.org/records/10439422/files/KuaiRand-Pure.tar.gz\n"
        f"- Archive: `{args.archive}`\n"
        f"- Official MD5: `{ARCHIVE_MD5}`; local MD5: `{archive_md5}` -> "
        f"**{'PASS' if md5_ok else 'FAIL'}**\n"
        f"- Extracted CSV directory: `{d}`\n"
    )

    # 1. Schemas
    S.append("## 1. Files, row counts, columns, dtypes [Computed]\n")
    S.append("Dtypes are what pandas infers with default `read_csv` settings.\n")
    for p in csvs:
        S.append(schema_section(p.name, frames[p.name], p))

    # 2. Log overview
    S.append("## 2. Interaction log overview [Computed]\n")
    S.append("Standard (normal recommendation exposure) and random exposure logs are reported separately.\n")
    ov = [log_overview(f, frames[f]) for f in STANDARD_LOGS + RANDOM_LOGS]
    ov.append(log_overview("STANDARD (both files combined)", std))
    S.append(md_table(pd.DataFrame(ov)) + "\n")
    S.append(
        f"- Users in standard ∩ random: {fmt_int(len(set(std.user_id) & set(rnd.user_id)))}; "
        f"videos in standard ∩ random: {fmt_int(len(set(std.video_id) & set(rnd.video_id)))}\n"
        f"- Users in user feature table: {fmt_int(users.user_id.nunique())}; "
        f"videos in basic video table: {fmt_int(vbasic.video_id.nunique())}; "
        f"in statistic video table: {fmt_int(vstat.video_id.nunique())}\n"
    )
    std_by_date = std.groupby("date").size()
    rnd_by_date = rnd.groupby("date").size()
    by_date = pd.DataFrame({"standard rows": std_by_date, "random rows": rnd_by_date}).fillna(0).astype(int)
    by_date = by_date.map(fmt_int).reset_index()
    S.append("<details><summary>Rows per date</summary>\n\n"
             + md_table(by_date)
             + "\n\n</details>\n")

    # 3. Targets
    S.append("## 3. Targets: `long_view` and `is_like` [Computed]\n")
    S.append("Positive rate = positives / non-missing rows. Each row is one exposure record.\n")
    trows = []
    for f in STANDARD_LOGS:
        trows += target_stats(f"standard: {f}", frames[f])
    trows += target_stats("STANDARD combined", std)
    trows += target_stats("RANDOM: " + RANDOM_LOGS[0], rnd)
    S.append(md_table(pd.DataFrame(trows)) + "\n")

    S.append("### 3.1 `long_view` vs. official rule [Computed]\n")
    S.append("Check only (no labels are changed): recompute long_view from play_time_ms / duration_ms "
             "using the official rule in section 8 and count disagreements.\n")
    chk = [long_view_rule_check("STANDARD combined", std), long_view_rule_check("RANDOM", rnd)]
    S.append(md_table(pd.DataFrame(chk)) + "\n")

    # 4. Joins
    S.append("## 4. Join coverage: log ids -> feature tables [Computed]\n")
    jrows = join_coverage("STANDARD", std, users, vbasic, vstat) + join_coverage("RANDOM", rnd, users, vbasic, vstat)
    S.append(md_table(pd.DataFrame(jrows)) + "\n")
    S.append(
        f"- Duplicate keys in feature tables: user_id in {USER_FEATS}: "
        f"{fmt_int(users.user_id.duplicated().sum())}; video_id in {VIDEO_BASIC}: "
        f"{fmt_int(vbasic.video_id.duplicated().sum())}; video_id in {VIDEO_STAT}: "
        f"{fmt_int(vstat.video_id.duplicated().sum())}\n"
    )

    # 5. Repeated interactions (report only)
    S.append("## 5. Repeated (user_id, video_id) pairs — reported, NOT removed [Computed]\n")
    S.append("A user can legitimately be shown the same video more than once; these rows are kept as-is.\n")
    rep = []
    for g, df in [("STANDARD combined", std), ("RANDOM", rnd)]:
        pair_n = df.groupby(["user_id", "video_id"]).size()
        cols = [c for c in df.columns if c != "_file"]
        rep.append({
            "group": g,
            "rows": fmt_int(len(df)),
            "distinct (user, video) pairs": fmt_int(len(pair_n)),
            "pairs seen >1 time": fmt_int((pair_n > 1).sum()),
            "rows in such pairs": fmt_int(pair_n[pair_n > 1].sum()),
            "max times per pair": int(pair_n.max()),
            "fully identical rows (all columns)": fmt_int(df.duplicated(subset=cols).sum()),
        })
    S.append(md_table(pd.DataFrame(rep)) + "\n")

    # 6. Other observations
    S.append("## 6. Other quick observations [Computed]\n")
    obs = [
        f"- `is_rand` in standard logs: {std.is_rand.value_counts().sort_index().to_dict()}; "
        f"in random log: {rnd.is_rand.value_counts().sort_index().to_dict()}",
        f"- `tab` values, standard: {std.tab.value_counts().sort_index().to_dict()}",
        f"- `tab` values, random: {rnd.tab.value_counts().sort_index().to_dict()}",
        f"- `play_time_ms == 0` rows: standard {fmt_int((std.play_time_ms == 0).sum())} "
        f"({(std.play_time_ms == 0).mean():.2%}), random {fmt_int((rnd.play_time_ms == 0).sum())} "
        f"({(rnd.play_time_ms == 0).mean():.2%})",
        f"- `duration_ms` <= 0 or missing: standard {fmt_int(((std.duration_ms <= 0) | std.duration_ms.isna()).sum())}, "
        f"random {fmt_int(((rnd.duration_ms <= 0) | rnd.duration_ms.isna()).sum())}",
        f"- `play_time_ms > duration_ms` rows (replays / looping likely): standard "
        f"{(std.play_time_ms > std.duration_ms).mean():.2%}, random {(rnd.play_time_ms > rnd.duration_ms).mean():.2%}",
        f"- `hourmin` always a whole hour (HH00): standard {bool((std.hourmin % 100 == 0).all())}, "
        f"random {bool((rnd.hourmin % 100 == 0).all())}",
        *[f"- `time_ms` (as UTC+8) minus `date`+`hourmin`, {g}: min {o.min():.1f}, p1 {o.quantile(.01):.1f}, "
          f"median {o.median():.1f}, p99 {o.quantile(.99):.1f}, max {o.max():.1f} minutes; "
          f"share in [-30, +60) min: {o.between(-30, 60, inclusive='left').mean():.2%}. "
          f"(Under UTC instead of UTC+8 the offset would be ~8h for every row.)"
          for g, o in [("standard", time_label_offset(std)), ("random", time_label_offset(rnd))]],
        f"- `user_features_pure.csv` columns containing -124: "
        f"{ {c: fmt_int((users[c] == -124).sum()) for c in users.columns if (users[c] == -124).any()} }",
        f"- `video_type` values: {vbasic.video_type.value_counts(dropna=False).to_dict()}",
    ]
    S.append("\n".join(obs) + "\n")

    # 7. Example user
    uid = pick_example_user(std)
    ex = std[std.user_id == uid].sort_values(["time_ms", "video_id"]).head(10)
    ex = ex.merge(vbasic[["video_id", "video_duration"]], on="video_id", how="left")
    ex_view = pd.DataFrame({
        "video_id": ex.video_id,
        "time (UTC+8)": ex.time_ms.map(fmt_ts),
        "time_ms": ex.time_ms,
        "play_time_ms": ex.play_time_ms.map(fmt_int),
        "duration_ms (log)": ex.duration_ms.map(fmt_int),
        "video_duration (basic feat.)": ex.video_duration.map(lambda v: "NaN" if pd.isna(v) else fmt_int(v)),
        "long_view": ex.long_view,
        "is_like": ex.is_like,
        "tab": ex.tab,
        "is_rand": ex.is_rand,
    })
    S.append("## 7. Example user timeline [Computed]\n")
    S.append(
        f"user_id **{uid}** (rule: smallest user_id with >= 10 standard-log interactions; "
        f"this user has {fmt_int((std.user_id == uid).sum())} standard and "
        f"{fmt_int((rnd.user_id == uid).sum())} random rows). First 10 standard rows by `time_ms`:\n"
    )
    S.append(md_table(ex_view) + "\n")

    S.append(OFFICIAL_AND_OPEN)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text("\n".join(S), encoding="utf-8")
    print(f"Wrote {args.out}")
    print(md_table(pd.DataFrame(trows)))


OFFICIAL_AND_OPEN = """
## 8. Official field definitions [Official]

Quoted from https://kuairand.com/ (fetched 2026-11-26). Not verified by this script except where section 3.1 checks `long_view`.

| field | official description |
|---|---|
| user_id | The ID of the user. *(the page's log-table entry mistakenly says "The ID of the video")* |
| video_id | The ID of the video. |
| date | The date of this interaction. |
| hourmin | The time of this interaction (format: HHSS). |
| time_ms | The timestamp of this interaction in milliseconds. |
| is_click | Binary. In the two-column UI, a click; in the single-column UI, *valid_play*: `play_time_ms >= duration_ms if duration_ms <= 7,000 ms`, or `play_time_ms > 7,000 ms if duration_ms > 7,000 ms`. |
| is_like | Binary; the user hit the `like` button. |
| is_hate | Binary; the user hated this video. |
| long_view | Binary; 1 when `play_time_ms >= duration_ms if duration_ms <= 18,000 ms`, or `play_time_ms >= 18,000 ms if duration_ms > 18,000 ms`. |
| play_time_ms | The user's view time in milliseconds. |
| duration_ms | The video's duration time in milliseconds. |
| is_rand | Binary; whether this video was generated by the random intervention (a randomly exposed video). |
| tab | The scenario of this interaction, e.g. recommendation page or main page of the App. In the range [0, 14]. |
| user_active_degree | In {'high_active', 'full_active', 'middle_active', 'UNKNOWN'}. |
| onehot_feat* | Encrypted user feature; each value is the position of "1" in the one-hot vector. |
| video_type | NORMAL or AD. |
| video_duration | Duration of the video in milliseconds. |
| statistic features | Average daily statistics of the video over one month (averaged on each day and each scenario). |

Official dataset notes:
- KuaiRand-Pure "only keeps the logs for the 7583 videos in the candidate pool." Official stats: standard (15 policies) 27,285 users / 7,551 videos / 1,436,609 interactions; random policy 27,285 users / 7,583 videos / 1,186,059 interactions.
- Random exposure: "each recommended video ... has an equal probability of being replaced by a random video"; `log_random_4_22_to_5_08_pure.csv` "contains all interactions resulting from random intervention."
- `-124` is documented as the "unavailable" sentinel for category IDs (in the video-category file, not included in Pure); see open questions about its appearance elsewhere.

## 9. Open questions / to confirm [To confirm]

1. **Timezone and time labels.** Section 6 supports reading `time_ms` as UTC+8 (UTC would put every row ~8h off its `hourmin`). But `date`+`hourmin` is not a plain floor/round of `time_ms`: the offset is mostly within [-30, +60) minutes. The official docs say only "HHSS". **For ordering and time-based splits, use `time_ms`, not `date`.** Near midnight, `date` can name the next day.
2. **Standard vs. random as train/eval.** The random log covers only 2022-04-22 ~ 05-08 and overlaps in time with the second standard file. Its positive rates are much lower than the standard log's (section 3), as you'd expect without policy selection. Decide whether it is used purely as an unbiased evaluation set, and how to avoid temporal leakage.
3. **Repeated (user, video) pairs** (section 5) are kept. Many are rapid re-exposures, e.g. user 0 / video 7136 seconds apart on different `tab`s (section 7). Some rows are identical in every column, so they may be logging duplicates. Decide later from evidence whether to aggregate; do not dedupe now.
4. **`long_view` rule disagreements** (section 3.1): most involve `duration_ms <= 0`. The rest are mostly long_view=1 with play time slightly below duration, which suggests an internal tolerance. Use the provided `long_view` column as the label; don't recompute it.
5. **`play_time_ms == 0` rows** (~13% standard vs. <1% random): these may be impressions without a play (e.g. two-column UI, `tab`=0 in section 7) or missing values. Check against `tab` / `is_click`.
6. **`-124` in user features** (e.g. `is_live_streamer`): looks like an "unknown" sentinel, but this is not documented for the user table.
7. **`duration_ms` (log) vs. `video_duration` (feature table)** can differ (see section 7); confirm which to use as the label/feature source.
8. **Official vs. computed counts** (sections 2 vs. 8): differences in user/video counts should be explained (e.g. the official table may count the candidate pool rather than ids actually present in a given file).
"""

if __name__ == "__main__":
    main()
