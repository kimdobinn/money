#!/bin/zsh
# Regenerates the Xcode project, builds Release, installs to /Applications and relaunches.
set -euo pipefail
cd "${0:A:h}"
xcodegen generate -q
VERSION=$(cat VERSION)
xcodebuild -project Brokers.xcodeproj -scheme Brokers -configuration Release \
  -derivedDataPath build -allowProvisioningUpdates -destination 'generic/platform=macOS' \
  ARCHS='arm64 x86_64' ONLY_ACTIVE_ARCH=NO \
  MARKETING_VERSION="$VERSION" CURRENT_PROJECT_VERSION="$(date +%Y%m%d%H%M)" build | grep -E "error:|BUILD (SUCCEEDED|FAILED)"
pkill -x stonks 2>/dev/null || true
pkill -x money 2>/dev/null || true    # before the rename to stonks (1.3.0)
pkill -x Brokers 2>/dev/null || true
sleep 1
rm -rf /Applications/Brokers.app /Applications/money.app
rm -rf /Applications/stonks.app
ditto build/Build/Products/Release/stonks.app /Applications/stonks.app
open /Applications/stonks.app
echo "Installed /Applications/stonks.app"
