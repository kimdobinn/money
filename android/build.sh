#!/bin/zsh
# Builds the Android app (same cloud data as the Mac viewer) → android/money.apk.
# Install: send money.apk to the phone and open it, or `adb install -r money.apk`.
set -euo pipefail
cd "${0:A:h}"
[[ -f local.properties ]] || echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew -q assembleRelease
cp app/build/outputs/apk/release/app-release.apk money.apk
echo "Built $(pwd)/money.apk ($(du -h money.apk | cut -f1 | xargs))"
