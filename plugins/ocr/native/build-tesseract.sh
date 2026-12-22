#!/usr/bin/env bash
# Build the tesseract command-line program for the OCR plugin, with Leptonica, plus the
# English and Indonesian models.
#
# Usage: plugins/ocr/native/build-tesseract.sh [abi ...]     (default: arm64-v8a armeabi-v7a)
#
# Output:
#   plugins/ocr/native/out/lib/<abi>/libtesseract.so  the tesseract program, named like a library so
#                                                     Android installs it into the app's native
#                                                     library folder, the only place an app may run a
#                                                     binary from
#   plugins/ocr/native/out/assets/tessdata/           eng.traineddata, ind.traineddata (tessdata_fast)
#   plugins/ocr/native/out/licenses/                  licence texts
# build-plugin.sh packs all three into the APK.
#
# GitHub Actions runs this (.github/workflows/android.yml); it is too heavy for a laptop.
# Sources and models are pinned by SHA-256 and cached in $TESSERACT_CACHE
# (default /tmp/opencode/tesseract-build).
#
# Leptonica is built without any image library: FileKit hands tesseract PGM pictures, which
# Leptonica reads by itself. The only library used is zlib, which tesseract's PDF writer needs
# and the NDK already has (the system libz.so of every Android phone).
# FileKit asks for a PDF with only the text (textonly_pdf) and puts it over the page itself,
# so no picture is encoded again.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CACHE="${TESSERACT_CACHE:-/tmp/opencode/tesseract-build}"
OUT="$HERE/out"
API=26
if [[ $# -gt 0 ]]; then ABIS=("$@"); else ABIS=(arm64-v8a armeabi-v7a); fi

TESSERACT_VERSION=5.5.5
TESSERACT_SHA256=b02cf6f37cfc95be5bf7e4b2d39e51997b1ac41f7beb4e2bd16777bb67561c79
LEPTONICA_VERSION=1.87.0
LEPTONICA_SHA256=c73363397f96eb1295602bf44d708a994ad42046c791bf03ea0505d829bdb6a7
TESSDATA_VERSION=4.1.0 # tessdata_fast
ENG_SHA256=7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2
IND_SHA256=69786901da87ab8766c1ea7fbb10b28f2110c14da3f6c8f2735df131fba95d88

ANDROID_HOME="${ANDROID_HOME:-$HOME/SDKs/android}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
JOBS="$(nproc)"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }
[[ -x "$TC/bin/clang" ]] || die "Android NDK not found (looked in $ANDROID_HOME/ndk)"
command -v cmake >/dev/null || die "cmake not found"

fetch() { # url file sha256
    local file="$CACHE/src/$2"
    mkdir -p "$CACHE/src"
    [[ -f "$file" ]] || { log "download $2"; curl -sSfL --retry 5 --retry-all-errors -o "$file.part" "$1" && mv "$file.part" "$file"; }
    echo "$3  $file" | sha256sum -c --quiet || die "checksum mismatch: $file"
}
fetch "https://github.com/tesseract-ocr/tesseract/archive/refs/tags/$TESSERACT_VERSION.tar.gz" "tesseract-$TESSERACT_VERSION.tar.gz" "$TESSERACT_SHA256"
fetch "https://github.com/DanBloomberg/leptonica/releases/download/$LEPTONICA_VERSION/leptonica-$LEPTONICA_VERSION.tar.gz" "leptonica-$LEPTONICA_VERSION.tar.gz" "$LEPTONICA_SHA256"
fetch "https://github.com/tesseract-ocr/tessdata_fast/raw/$TESSDATA_VERSION/eng.traineddata" "eng.traineddata" "$ENG_SHA256"
fetch "https://github.com/tesseract-ocr/tessdata_fast/raw/$TESSDATA_VERSION/ind.traineddata" "ind.traineddata" "$IND_SHA256"

build_abi() {
    local abi="$1"
    local flags=""
    case "$abi" in
        arm64-v8a|x86_64) ;;
        # Tesseract asks the system for NEON with getauxval, which bionic has (see below).
        armeabi-v7a) flags="-DHAVE_GETAUXVAL" ;;
        *) die "unsupported ABI $abi (arm64-v8a, armeabi-v7a, x86_64)" ;;
    esac
    local work="$CACHE/build/$abi"
    local prefix="$work/prefix"
    rm -rf "$work" && mkdir -p "$work" "$prefix"
    local android=(
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
        -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$API" -DANDROID_STL=c++_static
        -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$prefix" -DCMAKE_PREFIX_PATH="$prefix"
        -DCMAKE_FIND_ROOT_PATH="$prefix" -DBUILD_SHARED_LIBS=OFF -G Ninja
    )

    log "$abi: Leptonica $LEPTONICA_VERSION"
    tar -xzf "$CACHE/src/leptonica-$LEPTONICA_VERSION.tar.gz" -C "$work"
    cmake -S "$work/leptonica-$LEPTONICA_VERSION" -B "$work/lept-build" "${android[@]}" \
        -DSW_BUILD=OFF -DBUILD_PROG=OFF -DENABLE_ZLIB=ON -DENABLE_PNG=OFF -DENABLE_GIF=OFF \
        -DENABLE_JPEG=OFF -DENABLE_TIFF=OFF -DENABLE_WEBP=OFF -DENABLE_OPENJPEG=OFF \
        >"$work/lept-configure.log" || { tail -40 "$work/lept-configure.log"; die "Leptonica configure failed"; }
    cmake --build "$work/lept-build" -j"$JOBS" >"$work/lept-make.log" 2>&1 || { tail -40 "$work/lept-make.log"; die "Leptonica build failed"; }
    cmake --install "$work/lept-build" >/dev/null

    log "$abi: tesseract $TESSERACT_VERSION"
    tar -xzf "$CACHE/src/tesseract-$TESSERACT_VERSION.tar.gz" -C "$work"
    # On Android, tesseract's CMake asks for Google's cpu_features, which only 32-bit ARM uses to
    # find NEON (src/arch/simddetect.cpp); 64-bit ARM always has it. Skip those five lines
    # instead of bringing in one more library: the same file can also ask getauxval.
    sed -i '/find_package(CpuFeaturesNdkCompat REQUIRED)/,/target_link_libraries(libtesseract PRIVATE CpuFeatures::ndk_compat)/d' \
        "$work/tesseract-$TESSERACT_VERSION/CMakeLists.txt"
    ! grep -q CpuFeatures "$work/tesseract-$TESSERACT_VERSION/CMakeLists.txt" || die "tesseract's CMakeLists.txt changed: check the cpu_features lines"
    cmake -S "$work/tesseract-$TESSERACT_VERSION" -B "$work/tess-build" "${android[@]}" \
        -DLeptonica_DIR="$(dirname "$(find "$prefix" -name LeptonicaConfig.cmake | head -1)")" \
        -DBUILD_TRAINING_TOOLS=OFF -DBUILD_TESTS=OFF -DDISABLED_LEGACY_ENGINE=ON -DGRAPHICS_DISABLED=ON \
        -DOPENMP_BUILD=OFF -DDISABLE_TIFF=ON -DDISABLE_ARCHIVE=ON -DDISABLE_CURL=ON \
        -DENABLE_CCACHE=OFF -DINSTALL_CONFIGS=OFF -DENABLE_NATIVE=OFF \
        -DLEPT_TIFF_RESULT=1 -DCMAKE_CXX_FLAGS="$flags" \
        >"$work/tess-configure.log" || { tail -40 "$work/tess-configure.log"; die "tesseract configure failed"; }
    cmake --build "$work/tess-build" -j"$JOBS" --target tesseract >"$work/tess-make.log" 2>&1 || { tail -60 "$work/tess-make.log"; die "tesseract build failed"; }

    mkdir -p "$OUT/lib/$abi"
    "$TC/bin/llvm-strip" -o "$OUT/lib/$abi/libtesseract.so" "$work/tess-build/bin/tesseract"
    # Into variables first: with pipefail, "readelf | grep -q" fails when grep stops reading early.
    local dynamic symbols
    dynamic="$("$TC/bin/llvm-readelf" -d "$OUT/lib/$abi/libtesseract.so")"
    symbols="$("$TC/bin/llvm-readelf" --dyn-syms "$OUT/lib/$abi/libtesseract.so")"
    ! grep -q TEXTREL <<< "$dynamic" || die "$abi: tesseract has text relocations"
    # Without this, tesseract would work on 32-bit phones, but many times slower.
    if [[ $abi == armeabi-v7a ]] && ! grep -q getauxval <<< "$symbols"; then
        grep "NEON\|SYSTEM_PROCESSOR" "$work/tess-configure.log" || true
        grep -rn "HAVE_NEON" "$work/tess-build" --include=config_auto.h || true
        die "$abi: NEON is never looked for"
    fi
    # Nothing but what every phone has: no libc++_shared.so, no libpng, no libjpeg.
    local needed
    needed="$(sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' <<< "$dynamic" | sort | tr '\n' ' ')"
    log "$abi: needs $needed"
    for lib in $needed; do
        [[ $lib =~ ^lib(c|m|dl|z|log)\.so$ ]] || die "tesseract needs $lib, which Android does not have"
    done
    log "$abi: $(du -h "$OUT/lib/$abi/libtesseract.so" | cut -f1) $OUT/lib/$abi/libtesseract.so"
}

for abi in "${ABIS[@]}"; do build_abi "$abi"; done

mkdir -p "$OUT/assets/tessdata" "$OUT/licenses"
cp "$CACHE/src/eng.traineddata" "$CACHE/src/ind.traineddata" "$OUT/assets/tessdata/"
# Licence texts travel with the binary.
cp "$CACHE/build/${ABIS[0]}/tesseract-$TESSERACT_VERSION/LICENSE" "$OUT/licenses/tesseract-LICENSE"
cp "$CACHE/build/${ABIS[0]}/leptonica-$LEPTONICA_VERSION/leptonica-license.txt" "$OUT/licenses/leptonica-LICENSE"
log "done"
