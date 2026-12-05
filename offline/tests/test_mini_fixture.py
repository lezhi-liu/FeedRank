"""The offline jobs on the synthetic KuaiRand-shaped fixture (offline/tests/fixtures/kuairand_mini).

These need neither the raw dataset nor a database, so they always run, in CI too. The expected
values are spelled out in the fixture's README.md.
"""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_popular as bp  # noqa: E402
import create_demo_users as cdu  # noqa: E402
import import_videos as iv  # noqa: E402

MINI = Path(__file__).resolve().parent / "fixtures" / "kuairand_mini"
CONFIG = Path(__file__).resolve().parents[1] / "config" / "time_split.toml"


def test_videos_validate_with_blanks_kept():
    rows, errors, blanks = iv.read_and_validate(MINI / iv.DEFAULT_CSV.name)
    assert errors == []
    assert [r[0] for r in rows] == list(range(12))
    assert blanks == {"video_duration": 1, "music_type": 1, "tag": 1}
    video_4 = rows[4]
    assert video_4[6] is None and video_4[10] is None and video_4[11] == []


def test_popular_build_uses_only_rows_before_t0(tmp_path):
    cutoff, source = bp.load_cutoff(CONFIG, None)
    before = {p.name: bp.sha256(p) for p in MINI.iterdir()}
    path, created, meta = bp.build(MINI, tmp_path, cutoff, source)
    assert created
    assert (path / bp.ENTRIES_FILE).read_text() == "rank,video_id,score\n1,3,4\n2,7,3\n3,1,2\n4,5,2\n5,9,1\n"
    stats = meta["stats"]
    assert (stats["rows_read"], stats["rows_before_cutoff"], stats["rows_at_or_after_cutoff_excluded"]) == (23, 15, 8)
    assert stats["duplicates"]["fully_identical_extra_rows"] == 1
    assert stats["window_time_ms_max"] == meta["data_cutoff_ms"] - 1000
    assert {p.name: bp.sha256(p) for p in MINI.iterdir()} == before, "fixture inputs must not change"


def test_demo_user_ids():
    assert cdu.known_user_ids(MINI / cdu.DEFAULT_CSV.name) == {0, 1, 2}
