#!/usr/bin/env bash
# Checks of how the Viewer plugin reads EPUB files, on this computer, without a phone.
#
# Usage: ./run.sh [BOOK.epub…]
#
# With books it also says what it found in each of them.
set -euo pipefail

books=()
for book in "$@"; do books+=("$(realpath "$book")"); done
cd "$(dirname "$0")/../../.."
out="android/build/viewer"
mkdir -p "$out"
kotlinc -jvm-target 11 -no-reflect -include-runtime -d "$out/checks.jar" \
    plugins/viewer/src/id/filekit/app/plugin/viewer/{Epub,Markup}.kt android/tests/viewer/Checks.kt
java -cp "$out/checks.jar" id.filekit.app.plugin.viewer.ChecksKt "${books[@]}"
