#!/bin/bash
# Quality gate — mirrors .pre-commit-config.yaml plus the CI checks. Any failure exits non-zero.
#   ./.claude/quality-check.sh            # app repo (Flutter)
#   ./.claude/quality-check.sh backend    # swipewise-backend (also auto-selected when run inside it)
set -euo pipefail
cd "$(dirname "$0")/.."

backend() {
    local root="$1"
    for worker in swipewise-api swipewise-account; do
        echo "== $worker: typecheck + tests"
        (cd "$root/$worker" && npm run -s typecheck && npm test --silent)
    done
}

if [ "${1:-}" = "backend" ] || [ -d swipewise-api -a -d swipewise-account ]; then
    if [ -d swipewise-api ]; then root=.; else root=swipewise-backend; fi
    backend "$root"
    exit 0
fi

[ -f pubspec.yaml ] || { echo "no known stack here — add checks to .claude/quality-check.sh" >&2; exit 1; }

echo "== dart format"
dart format --output=none --set-exit-if-changed lib test integration_test tool
echo "== flutter analyze"
flutter analyze
echo "== keys.free.json credential scan"
python3 tool/verify_release_apk.py --input-only
echo "== flutter test"
TZ=America/New_York flutter test
echo "== tool python tests"
python3 -m unittest discover -s tool -p 'test_*.py'
echo "== catalog schema"
python3 tool/check_catalog_schema.py
