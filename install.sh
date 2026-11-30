#!/bin/zsh
# Installs (or reinstalls) the latest stonks.app from GitHub Releases:
#   curl -fsSL https://raw.githubusercontent.com/kimdobinn/money/main/install.sh | zsh
# After this, the app updates itself (menu bar → "vX.Y.Z 업데이트", or 설정 > 표시 > 앱 업데이트).
set -euo pipefail
URL="https://github.com/kimdobinn/money/releases/latest/download/stonks.zip"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

echo "Downloading stonks…"
curl -fL# "$URL" -o "$tmp/stonks.zip"
ditto -x -k "$tmp/stonks.zip" "$tmp"
codesign --verify --deep --strict "$tmp/stonks.app"

{ pkill -x stonks; pkill -x money; } 2>/dev/null && sleep 1 || true
rm -rf /Applications/money.app /Applications/stonks.app   # money = name before 1.3.0
ditto "$tmp/stonks.app" /Applications/stonks.app
xattr -dr com.apple.quarantine /Applications/stonks.app 2>/dev/null || true
open /Applications/stonks.app
echo "Installed /Applications/stonks.app — sign in with Google in 설정 > 동기화 to see your portfolio."
