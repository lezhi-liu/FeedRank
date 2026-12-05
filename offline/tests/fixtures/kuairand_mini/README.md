# kuairand_mini: synthetic test fixture

A tiny dataset with the same file names, headers and value formats as KuaiRand-Pure. The values are made up, not copied from the dataset. CI uses it instead of the full raw data (`data/raw/`, not in the repo): `offline/tests/test_mini_fixture.py` runs the offline jobs on it, and `ci/compose_smoke.sh` imports it into a fresh compose stack.

| File | Contents |
|---|---|
| `video_features_basic_pure.csv` | videos 0–11; video 4 has blank `video_duration`, `music_type` and `tag` (kept as NULL / `{}`) |
| `user_features_pure.csv` | users 0, 1, 2 (only the first columns; `create_demo_users.py` reads `user_id`) |
| `log_standard_4_08_to_4_21_pure.csv` | 15 rows before T0 (2022-04-22T00:00+08:00); one fully identical duplicate; the last row is one second before T0 |
| `log_standard_4_22_to_5_08_pure.csv` | 8 rows at or after T0 (the first exactly at T0); they must not count |

Expected popular list with the repo T0: `3 (4), 7 (3), 1 (2), 5 (2), 9 (1)`. Video 11 is positive only after T0 and must not appear; video 0 is exposed but never a long view. There is no random log: the build never reads it.

Edit these files only together with the tests that pin their expected results.
