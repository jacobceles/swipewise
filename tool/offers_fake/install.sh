#!/usr/bin/env bash
# Puts the pretend bank pages into the dev app on a phone or emulator.
#   tool/offers_fake/install.sh emulator-5554 [scenario]
#   tool/offers_fake/install.sh emulator-5554 off
set -euo pipefail
serial=${1:?which device? see: adb devices}
scenario=${2:-normal}
app=com.appsoflife.swipewise.dev
here=$(cd "$(dirname "$0")" && pwd)

case $scenario in
  off) adb -s "$serial" shell run-as "$app" rm -rf files/offers_fake; exit ;;
  normal | some-fail | all-fail | no-offers | no-cards | unreadable | changed | trouble | signed-out | code) ;;
  *) echo "unknown scenario: $scenario" >&2; exit 1 ;;
esac

adb -s "$serial" shell run-as "$app" mkdir -p files/offers_fake
put() {
  sed "s/^const SCENARIO = .*/const SCENARIO = '$scenario';/" "$here/$1" |
    adb -s "$serial" shell "run-as $app sh -c 'cat > files/offers_fake/$2'"
}
put chase.html secure.chase.com.html
put usbank.html onlinebanking.usbank.com.html
