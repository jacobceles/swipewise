#!/usr/bin/env bash
# One command from a clean commit to Google Play's INTERNAL track. Runs locally on purpose:
# the upload keystore and Play credentials never go to GitHub (docs/github-releases.md).
#
#   tool/release.sh             # checks, build, credential gate, upload to internal
#   tool/release.sh --dry-run   # everything except the upload
#
# Before: bump `version:` in pubspec.yaml (Play accepts each versionCode once), update
# release-notes.json, refresh assets/catalog/free.json if it is stale (step 2 says so).
# After, by hand: launch the internal build on a real device (an R8 build can pass every
# gate and still crash on launch, docs/setup.md), promote it to production in Play, and
# once it is live run tool/prepare_github_release.py --publish to tag and mirror it.
set -euo pipefail

upload=true
case "${1:-}" in
  "") ;;
  --dry-run) upload=false ;;
  *) echo "usage: tool/release.sh [--dry-run]" >&2; exit 2 ;;
esac

cd "$(dirname "$0")/.."
version=$(sed -n 's/^version: *//p' pubspec.yaml)
echo "== release ${version} (upload: ${upload})"

echo "== 1/5 clean working tree (the uploaded build must match a commit)"
if [ -n "$(git status --porcelain)" ]; then
  echo "Uncommitted or untracked files. Commit, stash or remove them first." >&2
  exit 1
fi

echo "== 2/5 catalog: contract and freshness"
python3 tool/check_catalog_schema.py
python3 tool/check_catalog_floor.py

echo "== 3/5 build APK (for the gate) and AAB (for Play)"
tool/build_release.sh apk appbundle

echo "== 4/5 credential gate"
python3 tool/verify_release_apk.py

aab=build/app/outputs/bundle/release/app-release.aab
if [ "$upload" = false ]; then
  echo "== 5/5 dry run: not uploading ${aab}"
  exit 0
fi
echo "== 5/5 upload to the internal track"
gplay release --package com.appsoflife.swipewise --track internal --bundle "$aab" \
  --release-notes @release-notes.json --wait
echo "Uploaded ${version} to internal. Next: launch it on a device, then promote (see the header)."
