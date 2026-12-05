"""Unit tests for offline/build_popular.py on small synthetic logs (no database)."""

import json
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pandas as pd
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_popular as bp  # noqa: E402

UTC8 = timezone(timedelta(hours=8))
CUTOFF = datetime(2022, 4, 22, tzinfo=UTC8)
CUTOFF_MS = int(CUTOFF.timestamp() * 1000)
SOURCE = {"source": "test", "status": "test"}


def row(user_id, video_id, time_ms, long_view, is_rand=0, **extra):
    r = {c: 0 for c in bp.LOG_COLUMNS}
    r.update(user_id=user_id, video_id=video_id, time_ms=time_ms, long_view=long_view, is_rand=is_rand,
             date=20220421, hourmin=1200, **extra)
    return r


def write_dataset(tmp_path: Path, files: dict[str, list[dict]], catalog=range(100)) -> Path:
    data = tmp_path / "data"
    data.mkdir()
    for name, rows in files.items():
        pd.DataFrame(rows, columns=bp.LOG_COLUMNS).to_csv(data / name, index=False)
    pd.DataFrame({"video_id": list(catalog)}).to_csv(data / bp.VIDEO_BASIC, index=False)
    return data


def frame(rows):
    df = pd.DataFrame(rows, columns=bp.LOG_COLUMNS)
    df["source_file"] = "f.csv"
    return df


def test_rows_at_or_after_cutoff_are_not_counted():
    logs = frame([
        row(1, 10, CUTOFF_MS - 1, 1),       # last millisecond before T0: counted
        row(2, 10, CUTOFF_MS, 1),           # exactly T0: excluded
        row(3, 20, CUTOFF_MS + 86_400_000, 1),
        row(4, 20, CUTOFF_MS + 1, 1),
    ])
    entries, stats = bp.compute_popular(logs, CUTOFF_MS)
    assert entries.to_dict("records") == [{"rank": 1, "video_id": 10, "score": 1}]
    assert stats["rows_before_cutoff"] == 1
    assert stats["rows_at_or_after_cutoff_excluded"] == 3


def test_cutoff_uses_time_ms_not_date_or_file():
    # date says 04-22 but time_ms is before T0 (seen in the real 4_22 file), and vice versa.
    logs = frame([
        {**row(1, 10, CUTOFF_MS - 60_000, 1), "date": 20220422},
        {**row(2, 20, CUTOFF_MS + 60_000, 1), "date": 20220421},
    ])
    entries, _ = bp.compute_popular(logs, CUTOFF_MS)
    assert entries["video_id"].tolist() == [10]


def test_score_desc_then_video_id_asc_and_zero_scores_omitted():
    t = CUTOFF_MS - 1000
    logs = frame([
        row(1, 30, t, 1), row(2, 30, t, 1),               # 30: 2
        row(1, 7, t, 1),                                   # 7: 1
        row(1, 5, t, 1),                                   # 5: 1 (tie with 7 -> 5 first)
        row(1, 99, t, 1), row(2, 99, t, 1), row(3, 99, t, 1),  # 99: 3
        row(1, 42, t, 0), row(2, 42, t, 0),               # 42: exposed, no long view -> omitted
    ])
    entries, stats = bp.compute_popular(logs, CUTOFF_MS)
    assert entries.to_dict("records") == [
        {"rank": 1, "video_id": 99, "score": 3},
        {"rank": 2, "video_id": 30, "score": 2},
        {"rank": 3, "video_id": 5, "score": 1},
        {"rank": 4, "video_id": 7, "score": 1},
    ]
    assert stats["videos_exposed_with_score_0_omitted"] == 1


def test_duplicates_are_counted_and_reported_not_removed():
    t = CUTOFF_MS - 1000
    logs = frame([
        row(1, 10, t, 1), row(1, 10, t, 1),   # fully identical: both count
        row(1, 10, t + 1, 1),                 # same user/video, different time: counts
        row(2, 10, t, 0),
    ])
    entries, stats = bp.compute_popular(logs, CUTOFF_MS)
    assert entries["score"].tolist() == [3]
    d = stats["duplicates"]
    assert d["fully_identical_extra_rows"] == 1
    assert d["long_view_positives_from_fully_identical_extra_rows"] == 1
    assert d["user_video_pairs_seen_more_than_once"] == 1


def test_random_exposure_rows_abort_the_build():
    logs = frame([row(1, 10, CUTOFF_MS - 1, 1), row(2, 11, CUTOFF_MS - 1, 1, is_rand=1)])
    with pytest.raises(bp.BuildError, match="is_rand"):
        bp.compute_popular(logs, CUTOFF_MS)


def test_unexpected_label_values_abort_the_build():
    with pytest.raises(bp.BuildError, match="long_view"):
        bp.compute_popular(frame([row(1, 10, CUTOFF_MS - 1, 2)]), CUTOFF_MS)


def test_cutoff_without_offset_is_rejected(tmp_path):
    with pytest.raises(bp.BuildError, match="offset"):
        bp.load_cutoff(tmp_path / "unused.toml", "2022-04-22T00:00:00")


def test_repo_config_has_explicit_t0():
    cutoff, source = bp.load_cutoff(Path(__file__).resolve().parents[1] / "config" / "time_split.toml", None)
    assert cutoff == CUTOFF and source["status"] == "dev-baseline"


def test_build_is_deterministic_and_never_rewrites(tmp_path):
    files = {"a.csv": [row(1, 10, CUTOFF_MS - 5, 1), row(2, 11, CUTOFF_MS - 5, 1)],
             "b.csv": [row(3, 11, CUTOFF_MS - 2, 1), row(4, 12, CUTOFF_MS + 2, 1)]}
    data = write_dataset(tmp_path, files)
    out = tmp_path / "out"
    raw_before = {p.name: p.read_bytes() for p in data.iterdir()}

    path1, created1, meta1 = bp.build(data, out, CUTOFF, SOURCE, log_files=["a.csv", "b.csv"])
    path2, created2, meta2 = bp.build(data, out, CUTOFF, SOURCE, log_files=["a.csv", "b.csv"])

    assert created1 and not created2 and path1 == path2
    assert meta1["version"] == meta2["version"] == path1.name
    assert (path1 / bp.ENTRIES_FILE).read_text() == "rank,video_id,score\n1,11,2\n2,10,1\n"
    stored = json.loads((path1 / bp.METADATA_FILE).read_text())
    assert stored["data_cutoff"] == "2022-04-22T00:00:00+08:00"
    assert stored["data_cutoff_ms"] == CUTOFF_MS
    assert stored["rule"] == bp.RULE
    assert stored["stats"]["rows_at_or_after_cutoff_excluded"] == 1
    assert [f["file"] for f in stored["source_logs"]] == ["a.csv", "b.csv"]
    assert {p.name: p.read_bytes() for p in data.iterdir()} == raw_before, "raw inputs must not change"
    assert sorted(p.name for p in out.iterdir()) == [path1.name], "no temp dirs left behind"


def test_different_cutoff_gives_a_different_version(tmp_path):
    data = write_dataset(tmp_path, {"a.csv": [row(1, 10, CUTOFF_MS - 5, 1)]})
    p1, _, _ = bp.build(data, tmp_path / "out", CUTOFF, SOURCE, log_files=["a.csv"])
    p2, _, _ = bp.build(data, tmp_path / "out", CUTOFF + timedelta(days=1), SOURCE, log_files=["a.csv"])
    assert p1 != p2


def test_video_missing_from_catalog_aborts(tmp_path):
    data = write_dataset(tmp_path, {"a.csv": [row(1, 500, CUTOFF_MS - 5, 1)]}, catalog=range(10))
    with pytest.raises(bp.BuildError, match="not in"):
        bp.build(data, tmp_path / "out", CUTOFF, SOURCE, log_files=["a.csv"])
    assert not (tmp_path / "out").exists() or not any((tmp_path / "out").iterdir())
