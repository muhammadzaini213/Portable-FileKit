#!/usr/bin/env bash
# Build the tesseract program that ships inside the desktop app for OCR, with Leptonica, and
# fetch the English and Indonesian models.
# GitHub Actions runs this (.github/workflows/desktop.yml).
#
# Usage: desktop/tesseract/build.sh linux|windows|macos
#
#   linux    on Linux; needs gcc, g++, cmake, ninja and zlib1g-dev
#   windows  on Linux as well, with gcc- and g++-mingw-w64-x86-64 and libz-mingw-w64-dev
#   macos    on macOS, for Intel and Apple silicon; needs cmake and ninja
#
# Output, next to the bundled ffmpeg:
#   desktop/src-tauri/binaries/filekit-tesseract-<target>[.exe]  the names Tauri's "externalBin" expects
#   desktop/src-tauri/binaries/tessdata/                          eng and ind (tessdata_fast), licence
#
# Sources and models are pinned by SHA-256. Leptonica is built without image libraries: FileKit
# hands tesseract PGM pictures, which Leptonica reads by itself. The only library is zlib, which
# tesseract's PDF writer needs: the system's on Linux and macOS, linked in on Windows.
# FileKit asks for a PDF with only the text (textonly_pdf) and lays it over the page itself.
set -euo pipefail

OS="${1:-}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/../src-tauri/binaries"
WORK="${TESSERACT_WORK:-$(mktemp -d)}"
JOBS="$(getconf _NPROCESSORS_ONLN)"

TESSERACT=5.5.5
TESSERACT_SHA256=b02cf6f37cfc95be5bf7e4b2d39e51997b1ac41f7beb4e2bd16777bb67561c79
LEPTONICA=1.87.0
LEPTONICA_SHA256=c73363397f96eb1295602bf44d708a994ad42046c791bf03ea0505d829bdb6a7
TESSDATA=4.1.0 # tessdata_fast
ENG_SHA256=7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2
IND_SHA256=69786901da87ab8766c1ea7fbb10b28f2110c14da3f6c8f2735df131fba95d88

log() { printf '==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }
# Runs a noisy command; shows the end of what it said only if it fails.
quiet() { "$@" >"$WORK/log" 2>&1 || { tail -60 "$WORK/log"; die "$1 failed"; }; }

fetch() { # url file sha256
    curl -sSfL --retry 5 --retry-all-errors -o "$WORK/$2" "$1"
    if command -v sha256sum >/dev/null; then sum=$(sha256sum "$WORK/$2"); else sum=$(shasum -a 256 "$WORK/$2"); fi
    [[ ${sum%% *} == "$3" ]] || die "checksum mismatch: $2"
}

build() { # target, then CMake options for the compiler
    local target=$1; shift
    local dir="$WORK/$target" exe=""
    local prefix="$dir/prefix"
    [[ $target == *windows* ]] && exe=.exe
    mkdir -p "$dir" "$prefix"
    tar -xzf "$WORK/leptonica-$LEPTONICA.tar.gz" -C "$dir"
    tar -xzf "$WORK/tesseract-$TESSERACT.tar.gz" -C "$dir"
    # MinGW on Linux has libws2_32.a; the name in CMakeLists.txt only works where case does not matter.
    sed -i.orig 's/set(LIB_Ws2_32 Ws2_32)/set(LIB_Ws2_32 ws2_32)/' "$dir/tesseract-$TESSERACT/CMakeLists.txt"
    local common=(-G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF
        -DCMAKE_INSTALL_PREFIX="$prefix" -DCMAKE_PREFIX_PATH="$prefix" "$@")

    log "$target: Leptonica $LEPTONICA"
    quiet cmake -S "$dir/leptonica-$LEPTONICA" -B "$dir/lept" "${common[@]}" \
        -DSW_BUILD=OFF -DBUILD_PROG=OFF -DENABLE_ZLIB=ON -DENABLE_PNG=OFF -DENABLE_GIF=OFF \
        -DENABLE_JPEG=OFF -DENABLE_TIFF=OFF -DENABLE_WEBP=OFF -DENABLE_OPENJPEG=OFF
    quiet cmake --build "$dir/lept" -j"$JOBS"
    quiet cmake --install "$dir/lept"

    log "$target: tesseract $TESSERACT"
    quiet cmake -S "$dir/tesseract-$TESSERACT" -B "$dir/tess" "${common[@]}" \
        -DLeptonica_DIR="$(dirname "$(find "$prefix" -name LeptonicaConfig.cmake | head -1)")" \
        -DBUILD_TRAINING_TOOLS=OFF -DBUILD_TESTS=OFF -DDISABLED_LEGACY_ENGINE=ON -DGRAPHICS_DISABLED=ON \
        -DOPENMP_BUILD=OFF -DDISABLE_TIFF=ON -DDISABLE_ARCHIVE=ON -DDISABLE_CURL=ON \
        -DENABLE_CCACHE=OFF -DINSTALL_CONFIGS=OFF -DENABLE_NATIVE=OFF -DLEPT_TIFF_RESULT=1
    quiet cmake --build "$dir/tess" -j"$JOBS" --target tesseract

    mkdir -p "$OUT"
    cp "$dir/tess/bin/tesseract$exe" "$OUT/filekit-tesseract-$target$exe"
}

[[ $OS =~ ^(linux|windows|macos)$ ]] || die "usage: build.sh linux|windows|macos"
log "sources"
fetch "https://github.com/tesseract-ocr/tesseract/archive/refs/tags/$TESSERACT.tar.gz" "tesseract-$TESSERACT.tar.gz" "$TESSERACT_SHA256"
fetch "https://github.com/DanBloomberg/leptonica/releases/download/$LEPTONICA/leptonica-$LEPTONICA.tar.gz" "leptonica-$LEPTONICA.tar.gz" "$LEPTONICA_SHA256"
fetch "https://github.com/tesseract-ocr/tessdata_fast/raw/$TESSDATA/eng.traineddata" eng.traineddata "$ENG_SHA256"
fetch "https://github.com/tesseract-ocr/tessdata_fast/raw/$TESSDATA/ind.traineddata" ind.traineddata "$IND_SHA256"

case "$OS" in
    linux)
        # The C++ runtime goes in, so the program starts on older distributions too.
        build x86_64-unknown-linux-gnu -DCMAKE_EXE_LINKER_FLAGS="-static-libstdc++ -static-libgcc"
        strip "$OUT/filekit-tesseract-x86_64-unknown-linux-gnu"
        ldd "$OUT/filekit-tesseract-x86_64-unknown-linux-gnu" ;;
    windows)
        # One .exe that needs nothing but Windows itself.
        cat > "$WORK/mingw.cmake" <<'EOF'
set(CMAKE_SYSTEM_NAME Windows)
set(CMAKE_SYSTEM_PROCESSOR x86_64)
set(CMAKE_C_COMPILER x86_64-w64-mingw32-gcc-posix)
set(CMAKE_CXX_COMPILER x86_64-w64-mingw32-g++-posix)
set(CMAKE_RC_COMPILER x86_64-w64-mingw32-windres)
set(CMAKE_FIND_ROOT_PATH /usr/x86_64-w64-mingw32)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
EOF
        build x86_64-pc-windows-msvc -DCMAKE_TOOLCHAIN_FILE="$WORK/mingw.cmake" -DCMAKE_EXE_LINKER_FLAGS=-static \
            -DZLIB_LIBRARY=/usr/x86_64-w64-mingw32/lib/libz.a -DZLIB_INCLUDE_DIR=/usr/x86_64-w64-mingw32/include
        x86_64-w64-mingw32-strip "$OUT/filekit-tesseract-x86_64-pc-windows-msvc.exe"
        x86_64-w64-mingw32-objdump -p "$OUT/filekit-tesseract-x86_64-pc-windows-msvc.exe" | grep -i 'DLL Name' | tee "$WORK/dlls"
        ! grep -iE 'DLL Name: (lib|zlib)' "$WORK/dlls" || die "it needs a DLL that Windows does not have" ;;
    macos)
        build aarch64-apple-darwin -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=11.0
        # tesseract uses std::filesystem, which macOS has from 10.15; OCR needs that on Intel Macs.
        # The runner is an ARM Mac: as a cross-build, CMake takes x86_64 as the processor instead of
        # the runner's, so tesseract leaves out its ARM (NEON) code.
        build x86_64-apple-darwin -DCMAKE_OSX_ARCHITECTURES=x86_64 -DCMAKE_OSX_DEPLOYMENT_TARGET=10.15 \
            -DCMAKE_SYSTEM_NAME=Darwin -DCMAKE_SYSTEM_PROCESSOR=x86_64
        strip "$OUT"/filekit-tesseract-{aarch64,x86_64}-apple-darwin
        # A universal app needs all three.
        lipo -create "$OUT"/filekit-tesseract-{aarch64,x86_64}-apple-darwin -output "$OUT/filekit-tesseract-universal-apple-darwin"
        codesign --force --sign - "$OUT"/filekit-tesseract-*-apple-darwin # stripping broke the signature
        otool -L "$OUT/filekit-tesseract-universal-apple-darwin" ;;
esac

mkdir -p "$OUT/tessdata"
cp "$WORK/eng.traineddata" "$WORK/ind.traineddata" "$OUT/tessdata/"
cp "$(ls -d "$WORK"/*/"tesseract-$TESSERACT" | head -1)/LICENSE" "$OUT/tessdata/tesseract-LICENSE"
cp "$(ls -d "$WORK"/*/"leptonica-$LEPTONICA" | head -1)/leptonica-license.txt" "$OUT/tessdata/leptonica-LICENSE"
ls -lR "$OUT"
