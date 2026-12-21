#!/usr/bin/env bash
# Abuse and fuzz tests for FileKit's own parsers, inside Android's runtime.
#
# Usage: ./run.sh [seconds per format]   (default: 5)
#
# Needs a built app (../../build.sh) and one connected device or emulator. The test code is
# not part of the APK; it calls the classes of the built APK with a 192 MB heap.
set -euo pipefail

cd "$(dirname "$0")/../.."
SECONDS_EACH="${1:-5}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/SDKs/android}"
ADB="$ANDROID_HOME/platform-tools/adb"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="build/fuzz"
REMOTE="/data/local/tmp/fkfuzz"

[[ -d build/classes && -f build/FileKit-debug.apk ]] || { echo "error: run ./build.sh first" >&2; exit 1; }
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

LIBS="$(printf ':%s' libs/*.jar)"
kotlinc -jvm-target 11 -no-reflect -Xfriend-paths="$PWD/build/classes" \
    -classpath "$ANDROID_JAR:build/classes$LIBS" -d "$OUT/classes" tests/fuzz/Fuzz.kt
jar cf "$OUT/fuzz.jar" -C "$OUT/classes" .
"$ANDROID_HOME/build-tools/34.0.0/d8" --min-api 26 --lib "$ANDROID_JAR" --classpath build/classes.jar \
    --output "$OUT/dex" "$OUT/fuzz.jar" 2>/dev/null

"$ADB" shell "rm -rf $REMOTE; mkdir -p $REMOTE"
"$ADB" push -q build/FileKit-debug.apk "$REMOTE/app.apk" >/dev/null
"$ADB" push -q "$OUT/dex/classes.dex" "$REMOTE/fuzz.dex" >/dev/null
"$ADB" shell "chmod 444 $REMOTE/*.apk $REMOTE/*.dex" # Android 14 refuses writable dex files

pids=()
groups=(pdf image tags archive)
for g in "${groups[@]}"; do
    "$ADB" shell "CLASSPATH=$REMOTE/app.apk:$REMOTE/fuzz.dex app_process -Xmx192m / FuzzKt $g $SECONDS_EACH" \
        > "$OUT/$g.log" 2>&1 < /dev/null &
    pids+=($!)
done
status=0
for p in "${pids[@]}"; do wait "$p" || status=1; done
for g in "${groups[@]}"; do
    grep -q "^RESULT $g:" "$OUT/$g.log" || { echo "FAIL $g: stopped early"; status=1; }
    cat "$OUT/$g.log"
done
"$ADB" shell "rm -rf $REMOTE"
exit $status
