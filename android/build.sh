#!/usr/bin/env bash
# FileKit Android build without Gradle.
#
# Pipeline: aapt2 compile/link -> javac (R.java) -> kotlinc -> d8 -> zip -> zipalign -> apksigner
#
# Usage: ./build.sh [build|install|run|clean]   (default: build)
#        SIGN=0 ./build.sh   leaves build/FileKit-aligned.apk unsigned (for F-Droid)
#
# Needs:
#   ANDROID_HOME  (default ~/SDKs/android) with build-tools and platforms installed
#   JDK 17+       (javac, keytool, jar)
#   kotlinc       on PATH, or KOTLIN_HOME pointing to the Kotlin compiler dir
set -euo pipefail

cd "$(dirname "$0")"

# --- Config ------------------------------------------------------------------
APP_ID="id.filekit.app"
APP_NAME="FileKit"
# Version comes from ../VERSION (MAJOR.MINOR.PATCH+BUILD_COUNT), see scripts/version.py.
# versionName = MAJOR.MINOR.PATCH, versionCode = BUILD_COUNT.
VERSION_FULL="$(tr -d '[:space:]' < ../VERSION)"
[[ "$VERSION_FULL" =~ ^([0-9]+\.[0-9]+\.[0-9]+)\+([0-9]+)$ ]] \
    || { echo "error: ../VERSION must look like 1.2.3+45, got '$VERSION_FULL'" >&2; exit 1; }
VERSION_NAME="${BASH_REMATCH[1]}"
VERSION_CODE="${BASH_REMATCH[2]}"
MIN_SDK=26
TARGET_SDK=34
JVM_TARGET=11

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/SDKs/android}}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-34.0.0}"
BT="$ANDROID_HOME/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$ANDROID_HOME/platforms/android-$TARGET_SDK/android.jar"

OUT="build"
APK_UNSIGNED="$OUT/$APP_NAME-unsigned.apk"
APK_ALIGNED="$OUT/$APP_NAME-aligned.apk"
APK="$OUT/$APP_NAME-debug.apk"
# Outside build/ so "clean" keeps it: every update must be signed with the same key.
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
export KEYSTORE_PASSWORD="${KEYSTORE_PASSWORD:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

find_kotlin_lib() {
    if [[ -n "${KOTLIN_HOME:-}" ]]; then
        KOTLINC="$KOTLIN_HOME/bin/kotlinc"
    else
        KOTLINC="$(command -v kotlinc || true)"
        [[ -n "$KOTLINC" ]] || die "kotlinc not found. Install it (e.g. 'mise use kotlin@2') or set KOTLIN_HOME."
        # mise shims point elsewhere; ask mise for the real install dir when possible.
        if command -v mise >/dev/null && mise where kotlin >/dev/null 2>&1; then
            KOTLIN_HOME="$(mise where kotlin)"
        else
            KOTLIN_HOME="$(cd "$(dirname "$(readlink -f "$KOTLINC")")/.." && pwd)"
        fi
    fi
    # Plain zip installs have lib/ at the top; mise nests everything under kotlinc/.
    for KOTLIN_STDLIB in "$KOTLIN_HOME/lib/kotlin-stdlib.jar" "$KOTLIN_HOME/kotlinc/lib/kotlin-stdlib.jar"; do
        [[ -f "$KOTLIN_STDLIB" ]] && return
    done
    die "kotlin-stdlib.jar not found under $KOTLIN_HOME"
}

check_tools() {
    [[ -d "$BT" ]] || die "build-tools $BUILD_TOOLS_VERSION not found in $ANDROID_HOME"
    [[ -f "$ANDROID_JAR" ]] || die "android-$TARGET_SDK platform not found in $ANDROID_HOME"
    for t in javac jar keytool zip; do
        command -v "$t" >/dev/null || die "'$t' not found on PATH"
    done
    find_kotlin_lib
}

# --- Steps -------------------------------------------------------------------
build() {
    check_tools
    rm -rf "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT"/*.apk "$OUT/res.zip" "$OUT/res" "$OUT/assets"
    mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

    log "aapt2: compile resources"
    # Indonesian is kept once in values-in/; Android also looks up values-id/ for "id".
    rm -rf "$OUT/res" && cp -r res "$OUT/res"
    for d in "$OUT"/res/values-in*; do
        [[ -d "$d" ]] && cp -r "$d" "${d/values-in/values-id}"
    done
    "$BT/aapt2" compile --dir "$OUT/res" -o "$OUT/res.zip"

    # The format registry is shared with desktop: one copy in spec/, bundled as an asset.
    rm -rf "$OUT/assets" && mkdir -p "$OUT/assets"
    cp ../spec/formats.json "$OUT/assets/formats.json"

    log "aapt2: link manifest + resources"
    "$BT/aapt2" link \
        -I "$ANDROID_JAR" \
        --manifest AndroidManifest.xml \
        --min-sdk-version "$MIN_SDK" \
        --target-sdk-version "$TARGET_SDK" \
        --version-code "$VERSION_CODE" \
        --version-name "$VERSION_NAME" \
        --java "$OUT/gen" \
        -A "$OUT/assets" \
        -o "$APK_UNSIGNED" \
        "$OUT/res.zip"

    log "javac: R.java"
    find "$OUT/gen" -name '*.java' > "$OUT/java-sources.txt"
    javac --release "$JVM_TARGET" -nowarn \
        -classpath "$ANDROID_JAR" \
        -d "$OUT/classes" \
        @"$OUT/java-sources.txt"

    log "kotlinc: app sources"
    # plugin-api/ is the contract shared with the plugin APKs (../plugins/*).
    find src plugin-api/src -name '*.kt' > "$OUT/kt-sources.txt"
    # Vendored pure-Java archive libraries (see libs/NOTICE.md).
    LIBS_CP=""
    LIBS_JARS=()
    for jar in libs/*.jar; do
        [[ -f "$jar" ]] || continue
        LIBS_CP="$LIBS_CP:$jar"
        LIBS_JARS+=("$jar")
    done
    "$KOTLINC" \
        -jvm-target "$JVM_TARGET" \
        -no-reflect \
        -classpath "$ANDROID_JAR:$OUT/classes$LIBS_CP" \
        -d "$OUT/classes" \
        @"$OUT/kt-sources.txt"

    log "d8: dex classes, libraries + kotlin stdlib"
    jar cf "$OUT/classes.jar" -C "$OUT/classes" .
    "$BT/d8" --release \
        --min-api "$MIN_SDK" \
        --lib "$ANDROID_JAR" \
        --output "$OUT/dex" \
        "$OUT/classes.jar" "$KOTLIN_STDLIB" "${LIBS_JARS[@]}" 2>&1 \
        | { grep -vE 'kotlin\.Metadata|kotlin metadata|Kotlin metadata|R8_[0-9]|^\s+at |Should never be called|kotlin-d8-r8-versions|^\s*$' || true; }
    # build-tools 34 (R8 8.2) predates Kotlin 2.x metadata: those warnings are harmless
    # (metadata only matters for kotlin-reflect, which the app does not use) and filtered above.

    log "package dex into APK"
    (cd "$OUT/dex" && zip -q -u "../$(basename "$APK_UNSIGNED")" classes*.dex)

    log "zipalign"
    "$BT/zipalign" -f -p 4 "$APK_UNSIGNED" "$APK_ALIGNED"
    # F-Droid signs with its own key: SIGN=0 stops here.
    if [[ "${SIGN:-1}" == 0 ]]; then log "done: $APK_ALIGNED (not signed)"; return; fi

    if [[ ! -f "$KEYSTORE" ]]; then
        log "keytool: create debug keystore ($KEYSTORE)"
        mkdir -p "$(dirname "$KEYSTORE")"
        keytool -genkeypair -keystore "$KEYSTORE" -storepass:env KEYSTORE_PASSWORD -keypass:env KEYSTORE_PASSWORD \
            -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
            -dname "CN=Android Debug,O=Android,C=US" >/dev/null
    fi

    log "apksigner: sign"
    "$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
        --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEYSTORE_PASSWORD \
        --out "$APK" "$APK_ALIGNED"

    log "done: $APK"
}

install() {
    [[ -f "$APK" ]] || build
    "$ANDROID_HOME/platform-tools/adb" install -r "$APK"
}

run() {
    install
    "$ANDROID_HOME/platform-tools/adb" shell am start -n "$APP_ID/.MainActivity"
}

clean() { rm -rf "$OUT"; log "cleaned"; }

cmd="${1:-build}"
case "$cmd" in
    build|install|run|clean) "$cmd" ;;
    *) die "unknown command '$cmd' (use build|install|run|clean)" ;;
esac
