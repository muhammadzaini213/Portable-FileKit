#!/usr/bin/env bash
# Build a FileKit plugin APK without Gradle (same pipeline as android/build.sh).
#
# Usage: plugins/build-plugin.sh <plugin-dir> [build|install|clean]
#   e.g. plugins/build-plugin.sh plugins/media
#
# A plugin dir holds AndroidManifest.xml, res/, src/ and VERSION (its own
# MAJOR.MINOR.PATCH+BUILD_COUNT). The shared contract in android/plugin-api/ is compiled in.
# Plugins MUST be signed with the same key as FileKit: the plugin permission is
# signature-level, so a plugin with another key is never bound.
set -euo pipefail

PLUGIN_DIR="$(cd "${1:?usage: build-plugin.sh <plugin-dir> [build|install|clean]}" && pwd)"
cmd="${2:-build}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PLUGIN_DIR"

NAME="$(basename "$PLUGIN_DIR")"
APP_ID="id.filekit.app.plugin.$NAME"
# FileKit-Media.apk, FileKit-Office.apk, FileKit-OCR.apk (spec/PLUGINS.md#release-assets)
case "$NAME" in ocr) TITLE="OCR" ;; *) TITLE="$(tr '[:lower:]' '[:upper:]' <<< "${NAME:0:1}")${NAME:1}" ;; esac
APK_NAME="FileKit-$TITLE"

VERSION_FULL="$(tr -d '[:space:]' < VERSION)"
[[ "$VERSION_FULL" =~ ^([0-9]+\.[0-9]+\.[0-9]+)\+([0-9]+)$ ]] || { echo "error: bad VERSION '$VERSION_FULL'" >&2; exit 1; }
VERSION_NAME="${BASH_REMATCH[1]}"
VERSION_CODE="${BASH_REMATCH[2]}"
# The native code of Media and OCR is built for Android 8.0 (native/*.sh, API=26); spec/formats.json says so too.
case "$NAME" in media|ocr) MIN_SDK=26 ;; *) MIN_SDK=21 ;; esac
TARGET_SDK=34
JVM_TARGET=11

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/SDKs/android}}"
BT="$ANDROID_HOME/build-tools/${BUILD_TOOLS_VERSION:-34.0.0}"
ANDROID_JAR="$ANDROID_HOME/platforms/android-$TARGET_SDK/android.jar"
# The same key and variables as android/build.sh (CI sets them to the release key).
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
export KEYSTORE_PASSWORD="${KEYSTORE_PASSWORD:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
OUT="build"
APK="$OUT/$APK_NAME.apk"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

kotlin_stdlib() {
    KOTLINC="${KOTLIN_HOME:+$KOTLIN_HOME/bin/kotlinc}"
    KOTLINC="${KOTLINC:-$(command -v kotlinc || true)}"
    [[ -n "$KOTLINC" ]] || die "kotlinc not found (mise use kotlin@2)"
    if [[ -z "${KOTLIN_HOME:-}" ]]; then
        if command -v mise >/dev/null && mise where kotlin >/dev/null 2>&1; then KOTLIN_HOME="$(mise where kotlin)"
        else KOTLIN_HOME="$(cd "$(dirname "$(readlink -f "$KOTLINC")")/.." && pwd)"; fi
    fi
    for KOTLIN_STDLIB in "$KOTLIN_HOME/lib/kotlin-stdlib.jar" "$KOTLIN_HOME/kotlinc/lib/kotlin-stdlib.jar"; do
        [[ -f "$KOTLIN_STDLIB" ]] && return
    done
    die "kotlin-stdlib.jar not found under $KOTLIN_HOME"
}

build() {
    [[ -d "$BT" && -f "$ANDROID_JAR" ]] || die "Android build-tools or platform missing in $ANDROID_HOME"
    [[ -f "$KEYSTORE" ]] || die "keystore $KEYSTORE missing: build FileKit first so both share one key"
    kotlin_stdlib
    rm -rf "$OUT" && mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

    log "$APP_ID $VERSION_NAME ($VERSION_CODE): resources"
    cp -r res "$OUT/res"
    for d in "$OUT"/res/values-in*; do [[ -d "$d" ]] && cp -r "$d" "${d/values-in/values-id}"; done
    "$BT/aapt2" compile --dir "$OUT/res" -o "$OUT/res.zip"
    # Data files from the native build (e.g. ocr/native: the tessdata models) go in as assets.
    local assets=()
    [[ -d native/out/assets ]] && assets=(-A native/out/assets)
    "$BT/aapt2" link -I "$ANDROID_JAR" --manifest AndroidManifest.xml "${assets[@]}" \
        --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
        --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
        --java "$OUT/gen" -o "$OUT/unsigned.apk" "$OUT/res.zip"

    log "compile"
    find "$OUT/gen" -name '*.java' > "$OUT/java.txt"
    javac --release "$JVM_TARGET" -nowarn -classpath "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/java.txt"
    # Quoted: kotlinc's argument file splits on spaces ("Open Source/…").
    find src "$ROOT/android/plugin-api/src" -name '*.kt' | sed 's/.*/"&"/' > "$OUT/kt.txt"
    "$KOTLINC" -jvm-target "$JVM_TARGET" -no-reflect -classpath "$ANDROID_JAR:$OUT/classes" -d "$OUT/classes" @"$OUT/kt.txt"

    log "dex, align, sign"
    jar cf "$OUT/classes.jar" -C "$OUT/classes" .
    "$BT/d8" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --output "$OUT/dex" \
        "$OUT/classes.jar" "$KOTLIN_STDLIB" 2>&1 \
        | { grep -vE 'kotlin\.Metadata|kotlin metadata|Kotlin metadata|R8_[0-9]|^\s+at |Should never be called|kotlin-d8-r8-versions|^\s*$' || true; }
    (cd "$OUT/dex" && zip -q -u ../unsigned.apk classes*.dex)
    # Native code (e.g. media/native/build-ffmpeg.sh): lib/<abi>/*.so, compressed (the manifest
    # sets extractNativeLibs, so Android unpacks them on install).
    if [[ -d native/out/lib ]]; then
        log "native: $(cd native/out && ls -d lib/* | tr '\n' ' ')"
        (cd native/out && zip -q -9 -r "$PLUGIN_DIR/$OUT/unsigned.apk" lib)
        [[ -d native/out/licenses ]] && (cd native/out && zip -q -r "$PLUGIN_DIR/$OUT/unsigned.apk" licenses)
    fi
    "$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
    "$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
        --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEYSTORE_PASSWORD --out "$APK" "$OUT/aligned.apk"
    log "done: $PLUGIN_DIR/$APK"
}

install() {
    [[ -f "$APK" ]] || build
    "$ANDROID_HOME/platform-tools/adb" install -r "$APK"
}

clean() { rm -rf "$OUT"; log "cleaned"; }

case "$cmd" in
    build|install|clean) "$cmd" ;;
    *) die "unknown command '$cmd' (use build|install|clean)" ;;
esac
