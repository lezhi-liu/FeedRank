#!/usr/bin/env bash
# Download, verify (MD5) and safely extract KuaiRand-Pure into data/raw/.
# Idempotent: skips download if the archive exists and its MD5 matches.
set -euo pipefail

URL="https://zenodo.org/records/10439422/files/KuaiRand-Pure.tar.gz"
EXPECTED_MD5="0820331067a3784d9691136f772b35a7"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RAW="$ROOT/data/raw"
ARCHIVE="$RAW/KuaiRand-Pure.tar.gz"
EXTRACT_DIR="$RAW/extracted"
mkdir -p "$RAW"

md5_of() { md5 -q "$1" 2>/dev/null || md5sum "$1" | awk '{print $1}'; }

if [[ -f "$ARCHIVE" ]] && [[ "$(md5_of "$ARCHIVE")" == "$EXPECTED_MD5" ]]; then
  echo "[ok] Archive already present and MD5 verified; skipping download."
else
  [[ -f "$ARCHIVE" ]] && echo "[warn] Existing archive MD5 mismatch; re-downloading."
  echo "[..] Downloading $URL"
  if ! curl -fL --retry 3 --retry-delay 5 -C - -o "$ARCHIVE.part" "$URL"; then
    echo "[error] Download failed (curl exit $?). Check network / Zenodo availability." >&2
    exit 1
  fi
  mv "$ARCHIVE.part" "$ARCHIVE"
  ACTUAL="$(md5_of "$ARCHIVE")"
  if [[ "$ACTUAL" != "$EXPECTED_MD5" ]]; then
    echo "[error] MD5 mismatch: expected $EXPECTED_MD5, got $ACTUAL" >&2
    exit 1
  fi
  echo "[ok] MD5 verified: $ACTUAL"
fi

# Safety check: reject absolute paths, '..' components, and links before extracting.
if tar -tzf "$ARCHIVE" | grep -E '(^/|(^|/)\.\.(/|$))' >/dev/null; then
  echo "[error] Archive contains unsafe paths; refusing to extract." >&2
  exit 1
fi
if tar -tvzf "$ARCHIVE" | grep -E '^[lh]' >/dev/null; then
  echo "[error] Archive contains symlinks/hardlinks; refusing to extract." >&2
  exit 1
fi

if [[ -d "$EXTRACT_DIR" ]] && [[ -n "$(ls -A "$EXTRACT_DIR")" ]]; then
  echo "[ok] Already extracted at $EXTRACT_DIR; leaving untouched."
else
  mkdir -p "$EXTRACT_DIR"
  tar -xzf "$ARCHIVE" -C "$EXTRACT_DIR" --no-same-owner
  # Make raw CSVs read-only so they stay unchanged.
  find "$EXTRACT_DIR" -type f -name '*.csv' -exec chmod a-w {} +
  echo "[ok] Extracted to $EXTRACT_DIR"
fi
find "$EXTRACT_DIR" -type f -exec ls -lh {} +
