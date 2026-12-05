#!/usr/bin/env bash
# End-to-end smoke test of the Docker Compose stack on the synthetic fixture (offline/tests/fixtures/kuairand_mini).
#
# Usage (repo root; needs Docker and the Python venv):
#     bash ci/compose_smoke.sh            # KEEP=1 leaves the smoke stack running for inspection
#
# Runs an isolated copy of the stack (project feedrank-smoke, ports 15434/16380/18080, own volume; see
# ci/compose.isolated.yml) and checks:
#   1. first start on an empty volume: feed-api builds, Flyway migrates, nothing is loaded yet (404/503);
#   2. the import flow (videos, popular build + import, demo users), with re-runs changing nothing;
#   3. the feed: rank order, paging, retry, exhaustion, ownership;
#   4. daily restart (`down` without -v, then `up`): data survives, Redis sessions do not (410).
# The smoke stack and its volume are removed at the end. The developer's stack is never touched.
set -euo pipefail

cd "$(dirname "$0")/.."
PY=${PYTHON:-.venv/bin/python}
MINI=offline/tests/fixtures/kuairand_mini
API=http://localhost:18080
DSN=postgresql://feedrank:feedrank@localhost:15434/feedrank
WORK=$(mktemp -d)

dc() { docker compose -p feedrank-smoke -f docker-compose.yml -f ci/compose.isolated.yml "$@"; }
step() { printf '\n== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

cleanup() {
    status=$?
    if [ $status -ne 0 ]; then dc logs --no-color --tail 80 feed-api >&2 || true; fi
    if [ "${KEEP:-0}" != 1 ]; then dc down -v --remove-orphans >/dev/null 2>&1 || true; fi
    rm -rf "$WORK"
    exit $status
}
trap cleanup EXIT

# get <expected status> <path> [token]: GET, check the status, leave the body in $WORK/body.
get() {
    local auth=()
    [ -n "${3:-}" ] && auth=(-H "Authorization: Bearer $3")
    local code
    code=$(curl -s -o "$WORK/body" -w '%{http_code}' ${auth[@]+"${auth[@]}"} "$API$2")   # bash 3.2-safe empty array
    [ "$code" = "$1" ] || fail "GET $2: expected $1, got $code: $(cat "$WORK/body")"
}
# json <python expression over d>: evaluate against the last body.
json() { "$PY" -I -c "import json,sys; d=json.load(open(sys.argv[1])); print($1)" "$WORK/body"; }
expect() { [ "$1" = "$2" ] || fail "$3: expected '$2', got '$1'"; }
psql_smoke() { docker exec feedrank-smoke-postgres psql -U feedrank -d feedrank -Atc "$1"; }

step "1. first start on an empty volume"
dc down -v --remove-orphans >/dev/null 2>&1 || true
dc up -d --build --wait
expect "$(psql_smoke 'SELECT max(version) FROM flyway_schema_history')" 3 "Flyway migrations applied"
get 404 /v1/videos/3
expect "$(json 'd["code"]')" VIDEO_NOT_FOUND "video before import"
get 401 /v1/feed
expect "$(json 'd["code"]')" UNAUTHENTICATED "feed without token"

step "2. import fixture data"
"$PY" -I offline/create_demo_users.py --csv "$MINI/user_features_pure.csv" --dsn "$DSN" \
    --user-id 0 --user-id 1 > "$WORK/tokens"
TOKEN=$(awk -F'\t' '$1 == 0 {print $2}' "$WORK/tokens")
OTHER=$(awk -F'\t' '$1 == 1 {print $2}' "$WORK/tokens")
get 503 '/v1/feed?limit=2' "$TOKEN"
expect "$(json 'd["code"]')" POPULAR_LIST_NOT_LOADED "feed before the popular import"

"$PY" -I offline/import_videos.py --csv "$MINI/video_features_basic_pure.csv" --dsn "$DSN" | tee "$WORK/out"
grep -q 'inserted=12, updated=0, unchanged=0' "$WORK/out" || fail "first video import"
"$PY" -I offline/import_videos.py --csv "$MINI/video_features_basic_pure.csv" --dsn "$DSN" | tee "$WORK/out"
grep -q 'inserted=0, updated=0, unchanged=12' "$WORK/out" || fail "video re-import must change nothing"

"$PY" -I offline/build_popular.py --data-dir "$MINI" --out-dir "$WORK/artifacts" | tee "$WORK/out"
ARTIFACT=$(sed -n 's/^Created //p' "$WORK/out")
[ -d "$ARTIFACT" ] || fail "build_popular did not create an artifact"
"$PY" -I offline/import_popular.py "$ARTIFACT" --dsn "$DSN" | tee "$WORK/out"
grep -q 'Import committed: inserted' "$WORK/out" || fail "first popular import"
"$PY" -I offline/import_popular.py "$ARTIFACT" --dsn "$DSN" | tee "$WORK/out"
grep -q 'Import committed: unchanged' "$WORK/out" || fail "popular re-import must change nothing"

step "3. serve the feed"
get 200 /v1/videos/4
expect "$(json 'd["duration_ms"], d["music_type"], d["tags"]')" "None None []" "blank optional fields of video 4"
get 200 '/v1/feed?limit=2' "$TOKEN"
expect "$(json '[i["video_id"] for i in d["items"]]')" "[3, 7]" "page 1"
expect "$(json 'd["popular_version"]')" "$(basename "$ARTIFACT")" "popular_version"
CURSOR=$(json 'd["next_cursor"]')
get 200 "/v1/feed?limit=2&cursor=$CURSOR" "$TOKEN"
expect "$(json '[i["video_id"] for i in d["items"]]')" "[1, 5]" "page 2"
get 200 "/v1/feed?limit=5&cursor=$CURSOR" "$TOKEN"
expect "$(json '[i["video_id"] for i in d["items"]]')" "[1, 5]" "page 2 retry"
CURSOR3=$(json 'd["next_cursor"]')
get 403 "/v1/feed?cursor=$CURSOR3" "$OTHER"
get 200 "/v1/feed?limit=2&cursor=$CURSOR3" "$TOKEN"
expect "$(json '[i["video_id"] for i in d["items"]], d["next_cursor"]')" "[9] None" "page 3 (video 11 is after T0)"

step "4. daily restart keeps PostgreSQL data, drops Redis sessions"
dc down
dc up -d --wait
expect "$(psql_smoke 'SELECT count(*) FROM videos')" 12 "videos after restart"
expect "$(psql_smoke 'SELECT version FROM artifact_versions WHERE active')" "$(basename "$ARTIFACT")" "active list after restart"
get 410 "/v1/feed?cursor=$CURSOR" "$TOKEN"
get 200 '/v1/feed?limit=2' "$TOKEN"
expect "$(json '[i["video_id"] for i in d["items"]]')" "[3, 7]" "page 1 after restart (token still valid)"

printf '\nSmoke test passed.\n'
