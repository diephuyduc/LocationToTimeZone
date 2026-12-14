#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

echo "Building :tzlookup:assembleRelease ..."
./gradlew :tzlookup:assembleRelease

AAR_SRC="tzlookup/build/outputs/aar/tzlookup-release.aar"
mkdir -p libs
cp -f "$AAR_SRC" "libs/tzlookup-release.aar"

echo "[DONE] Output: $(pwd)/libs/tzlookup-release.aar ($(wc -c < libs/tzlookup-release.aar) bytes)"
