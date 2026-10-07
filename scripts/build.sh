#!/usr/bin/env bash
# Build Palladium: fetch official Firefox and overlay the distribution files.
# Usage: scripts/build.sh [linux64|win64] [outdir]
set -euo pipefail
OS="${1:-linux64}"
OUT="${2:-dist/$OS}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
URL="https://download.mozilla.org/?product=firefox-latest-ssl&os=$OS&lang=en-US"
mkdir -p "$ROOT/$OUT"; OUT="$ROOT/$OUT"

if [ "$OS" = linux64 ]; then
  curl -fsSL "$URL" -o "$TMP/ff.tar.xz"
  tar -xJf "$TMP/ff.tar.xz" -C "$TMP"; SRC="$TMP/firefox"; GRE="$SRC"
else
  curl -fsSL "$URL" -o "$TMP/ff-setup.exe"
  7z x -y -o"$TMP/x" "$TMP/ff-setup.exe" >/dev/null; SRC="$TMP/x/core"; GRE="$SRC"
fi
cp -a "$SRC/." "$OUT/"
mkdir -p "$OUT/distribution" "$OUT/defaults/pref" "$OUT/palladium-chrome"
cp "$ROOT/distribution/"* "$OUT/distribution/"
cp "$ROOT/defaults/pref/autoconfig.js" "$OUT/defaults/pref/"
cp "$ROOT/palladium.cfg" "$OUT/"
cp "$ROOT/chrome/"* "$OUT/palladium-chrome/"
echo "Palladium built in $OUT"
