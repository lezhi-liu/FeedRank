"""Unit tests for the video CSV parsing/validation in offline/import_videos.py (no database)."""

import sys
from datetime import date
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import import_videos as iv  # noqa: E402

HEADER = ",".join(iv.EXPECTED_HEADER)
GOOD = "0,7349781,NORMAL,2022-04-10,LongImport,0.0,87433.0,720.0,1280.0,9155697141,9.0,39"


def write_csv(tmp_path: Path, *lines: str, header: str = HEADER) -> Path:
    p = tmp_path / "videos.csv"
    p.write_text("\n".join([header, *lines]) + "\n", encoding="utf-8")
    return p


def test_parses_real_row_with_float_formatted_ints():
    rec = dict(zip(iv.EXPECTED_HEADER, GOOD.split(",")))
    assert iv.parse_row(rec) == (0, 7349781, "NORMAL", date(2022, 4, 10), "LongImport", 0,
                                 87433, 720, 1280, 9155697141, 9, [39])


def test_blank_optional_fields_become_null_or_empty_and_are_counted(tmp_path):
    p = write_csv(tmp_path, '42,1,AD,2022-04-09,UNKNOWN,0.0,,720.0,1280.0,0,,')
    rows, errors, blanks = iv.read_and_validate(p)
    assert errors == []
    assert rows[0][6] is None and rows[0][10] is None and rows[0][11] == []
    assert blanks == {"video_duration": 1, "music_type": 1, "tag": 1}


def test_multi_tag_is_split(tmp_path):
    p = write_csv(tmp_path, '5,8367059,NORMAL,2022-04-10,Web,0.0,30000.0,720.0,1280.0,9148581891,9.0,"20,43"')
    rows, errors, _ = iv.read_and_validate(p)
    assert errors == [] and rows[0][11] == [20, 43]


@pytest.mark.parametrize("bad_line, expected", [
    ("1,7,NORMAL,2022-04-10,Web,0.0,1500.5,720.0,1280.0,1,9.0,39", "video_duration='1500.5' is not an integer"),
    ("1,7,NORMAL,2022-04-10,Web,0.0,0.0,720.0,1280.0,1,9.0,39", "video_duration=0 is below 1"),
    ("1,,NORMAL,2022-04-10,Web,0.0,1000.0,720.0,1280.0,1,9.0,39", "author_id is blank"),
    ("1,7,NORMAL,2022-13-10,Web,0.0,1000.0,720.0,1280.0,1,9.0,39", "upload_dt='2022-13-10' is not an ISO date"),
    ("1,7,NORMAL,2022-04-10,Web,0.0,1000.0,720.0,1280.0,1,9.0,x", "tag='x' is not a number"),
    ("-1,7,NORMAL,2022-04-10,Web,0.0,1000.0,720.0,1280.0,1,9.0,39", "video_id=-1 is below 0"),
    ("1,7,NORMAL,2022-04-10,Web,0.0,1000.0,720.0", "wrong number of fields"),
])
def test_invalid_rows_are_reported_not_dropped(tmp_path, bad_line, expected):
    p = write_csv(tmp_path, GOOD, bad_line)
    rows, errors, _ = iv.read_and_validate(p)
    assert len(errors) == 1 and errors[0] == f"line 3: {expected}"
    assert len(rows) == 1  # the good row; main() aborts before writing when errors is non-empty


def test_duplicate_video_id_is_an_error(tmp_path):
    p = write_csv(tmp_path, GOOD, GOOD)
    _, errors, _ = iv.read_and_validate(p)
    assert errors == ["line 3: duplicate video_id 0 (first at line 2)"]


def test_unexpected_header_aborts(tmp_path):
    p = write_csv(tmp_path, GOOD, header=HEADER.replace("tag", "tags"))
    with pytest.raises(SystemExit, match="Unexpected CSV header"):
        iv.read_and_validate(p)
