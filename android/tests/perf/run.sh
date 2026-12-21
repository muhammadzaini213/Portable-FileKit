#!/usr/bin/env bash
# Time and peak memory of one heavy job on a connected device, with a small Java heap.
#
# Usage: ./run.sh build                       compile and push the test (after ../../build.sh)
#        ./run.sh push FILE...                copy input files to the device
#        ./run.sh JOB [FILE] [OPTION]         run one job, e.g. "pdf-merge big.pdf"
#        ./run.sh clean                       remove everything from the device
#
# HEAP sets the Java heap (default 128m, a cheap phone).
set -euo pipefail

cd "$(dirname "$0")/../.."
ANDROID_HOME="${ANDROID_HOME:-$HOME/SDKs/android}"
ADB="$ANDROID_HOME/platform-tools/adb"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="build/perf"
REMOTE="/data/local/tmp/fkperf"

case "${1:-}" in
    build)
        rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"
        kotlinc -jvm-target 11 -no-reflect -Xfriend-paths="$PWD/build/classes" \
            -classpath "$ANDROID_JAR:build/classes$(printf ':%s' libs/*.jar)" -d "$OUT/classes" tests/perf/Perf.kt
        jar cf "$OUT/perf.jar" -C "$OUT/classes" .
        "$ANDROID_HOME/build-tools/34.0.0/d8" --min-api 26 --lib "$ANDROID_JAR" --classpath build/classes.jar \
            --output "$OUT/dex" "$OUT/perf.jar" 2>/dev/null
        "$ADB" shell "mkdir -p $REMOTE; rm -f $REMOTE/app.apk $REMOTE/perf.dex"
        "$ADB" push -q build/FileKit-debug.apk "$REMOTE/app.apk" >/dev/null
        "$ADB" push -q "$OUT/dex/classes.dex" "$REMOTE/perf.dex" >/dev/null
        "$ADB" shell "chmod 444 $REMOTE/app.apk $REMOTE/perf.dex"
        ;;
    push) shift; "$ADB" push -q "$@" "$REMOTE/" >/dev/null ;;
    clean) "$ADB" shell "rm -rf $REMOTE" ;;
    ""|-h|--help) sed -n '2,10p' "$0" ;;
    *)
        "$ADB" shell "KEEP=${KEEP:-1}; ${KEEP:+export KEEP;} CLASSPATH=$REMOTE/app.apk:$REMOTE/perf.dex app_process -Xmx${HEAP:-128m} / PerfKt $REMOTE $*" < /dev/null
        ;;
esac
