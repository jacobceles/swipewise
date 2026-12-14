#!/usr/bin/env bash
# The one release build recipe. docs/setup.md ("Run & build") and CI's release gate both run
# this, so CI checks exactly what ships: Dart code is NOT obfuscated (docs/setup.md, "Why the
# Dart code is not obfuscated"); R8 still minifies and obfuscates the Java/Kotlin side.
#
#   tool/build_release.sh apk appbundle              # a release: APK for the gate + AAB for Play
#   tool/build_release.sh apk --debug-signing        # CI gate: no upload keystore needed
#
# Real signing reads ~/.secrets/swipewise/key.properties (see docs/setup.md); --debug-signing
# builds a non-publishable binary instead. Always starts from `flutter clean`: a stale AOT
# snapshot would let the credential gate inspect an older binary.
set -euo pipefail

usage() { echo "usage: tool/build_release.sh apk|appbundle [apk|appbundle] [--debug-signing]" >&2; exit 2; }

targets=()
signing=()
for arg in "$@"; do
  case "$arg" in
    apk | appbundle) targets+=("$arg") ;;
    --debug-signing) signing=(--android-project-arg=allowDebugReleaseSigning=true) ;;
    *) usage ;;
  esac
done
[ "${#targets[@]}" -gt 0 ] || usage

cd "$(dirname "$0")/.."
flutter clean
flutter pub get
for target in "${targets[@]}"; do
  # ${signing[@]+...}: an empty array under `set -u` breaks macOS's bash 3.2 otherwise.
  flutter build "$target" --release --dart-define-from-file=keys.free.json ${signing[@]+"${signing[@]}"}
done
