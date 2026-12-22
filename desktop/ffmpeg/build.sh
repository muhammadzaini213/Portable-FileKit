#!/usr/bin/env bash
# Build the ffmpeg program that ships inside the desktop app, with x264 (H.264), libvpx (VP9),
# LAME (MP3) and dav1d (AV1, for AVIF pictures).
# GitHub Actions runs this (.github/workflows/desktop.yml).
#
# Usage: desktop/ffmpeg/build.sh linux|windows|macos
#
#   linux    on Linux; needs gcc, g++, make, nasm, pkg-config, meson, ninja
#   windows  on Linux as well, with gcc- and g++-mingw-w64-x86-64
#   macos    on macOS, for Intel and Apple silicon; needs nasm, pkg-config, meson and ninja
#
# Output: desktop/src-tauri/binaries/filekit-ffmpeg-<target>[.exe], the names that Tauri's
# "externalBin" expects. It is not called "ffmpeg", because the .deb and .rpm put it in /usr/bin.
#
# Sources are pinned. Only what FileKit uses is enabled: no network, and no way to open anything
# but a local file. x264 makes this a GPL build, like FileKit itself.
set -euo pipefail

OS="${1:-}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/../src-tauri/binaries"
WORK="${FFMPEG_WORK:-$(mktemp -d)}"
JOBS="$(getconf _NPROCESSORS_ONLN)"

# 8.1: the first version whose ffmpeg puts the tiles of a HEIC photo together (xstack).
FFMPEG=ffmpeg-8.1.4
FFMPEG_SHA256=8155bdaf6640bfcec206d543a152832d1737a225eb64edf7d9e4f912f0f04bac
LAME=lame-3.100
LAME_SHA256=ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e
X264_COMMIT=b35605ace3ddf7c1a5d67a2eb553f034aef41d55 # branch "stable"
VPX=v1.17.0
VPX_COMMIT=6df3ec34557879fff673706f4a1d9fbd0f3a6f0e
DAV1D=1.5.5
DAV1D_COMMIT=6c7bee685677fd997a431302be4fea8ea4017606

log() { printf '==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }
# Runs a noisy command; shows the end of what it said only if it fails.
quiet() { "$@" >"$WORK/log" 2>&1 || { tail -60 "$WORK/log"; die "$1 failed"; }; }

fetch() { # url file sha256
    curl -sSfL --retry 5 --retry-all-errors -o "$WORK/$2" "$1"
    if command -v sha256sum >/dev/null; then sum=$(sha256sum "$WORK/$2"); else sum=$(shasum -a 256 "$WORK/$2"); fi
    [[ ${sum%% *} == "$3" ]] || die "checksum mismatch: $2"
}

DECODERS=(
    aac aac_latm ac3 alac amrnb amrwb eac3 flac mp1 mp2 mp3 mp3float opus vorbis
    wmav1 wmav2 wmapro wmalossless wmavoice adpcm_ima_qt adpcm_ima_wav adpcm_ms adpcm_swf gsm_ms
    pcm_alaw pcm_mulaw pcm_u8 pcm_s8 pcm_s16le pcm_s16be pcm_s24le pcm_s24be pcm_s32le pcm_s32be
    pcm_f32le pcm_f32be pcm_f64le pcm_f64be
    libdav1d h263 h264 hevc mpeg1video mpeg2video mpeg4 msmpeg4v1 msmpeg4v2 msmpeg4v3 flv vp6f vp8 vp9
    wmv1 wmv2 wmv3 vc1 mjpeg prores theora gif rawvideo
)
# pam: HEIC and AVIF pictures reach the app as PAM, which needs no zlib.
ENCODERS=(aac libmp3lame opus vorbis flac pcm_s16le libx264 libvpx_vp9 gif rawvideo pam)
DEMUXERS=(mov matroska avi flv asf aiff wav w64 amr mp3 ogg flac aac ac3 mpegps mpegts gif rawvideo yuv4mpegpipe)
MUXERS=(ipod mp3 ogg opus flac wav mp4 mov tgp matroska webm gif rawvideo image2pipe)
PARSERS=(aac aac_latm ac3 av1 flac gif h263 h264 hevc mjpeg mpeg4video mpegaudio mpegvideo opus vorbis vp8 vp9 vc1)
BSFS=(aac_adtstoasc h264_mp4toannexb hevc_mp4toannexb extract_extradata vp9_superframe_split)
FILTERS=(aresample aformat anull atrim asetpts null format scale fps trim setpts transpose hflip vflip rotate palettegen paletteuse
    overlay xstack hstack vstack crop pad color) # the last line puts HEIC tiles together

list() { local IFS=,; echo "$*"; }

build() { # target host os arch compiler prefix-of-the-tools extra-ffmpeg-options…
    local target=$1 host=$2 os=$3 arch=$4 cc=$5 tools=$6; shift 6
    local dir="$WORK/$target" exe=""
    local prefix="$dir/prefix"
    [[ $os == mingw32 ]] && exe=.exe
    local vpx
    case "$target" in
        x86_64-*-linux-*) vpx=x86_64-linux-gcc ;;
        x86_64-*-windows-*) vpx=x86_64-win64-gcc ;;
        aarch64-apple-*) vpx=arm64-darwin20-gcc ;;
        x86_64-apple-*) vpx=x86_64-darwin17-gcc ;;
    esac
    mkdir -p "$dir" "$prefix"
    tar -xzf "$WORK/$LAME.tar.gz" -C "$dir"
    tar -xJf "$WORK/$FFMPEG.tar.xz" -C "$dir"
    cp -R "$WORK/x264" "$WORK/libvpx" "$WORK/dav1d" "$dir"

    log "$target: $LAME"
    cd "$dir/$LAME"
    CC="$cc" CFLAGS="-O2 -fPIC" AR="${tools}ar" RANLIB="${tools}ranlib" quiet ./configure --host="$host" --prefix="$prefix" \
        --disable-shared --enable-static --disable-frontend --disable-decoder --disable-dependency-tracking
    quiet make -j"$JOBS" install

    log "$target: x264"
    cd "$dir/x264"
    CC="$cc" quiet ./configure --host="$host" --cross-prefix="$tools" --prefix="$prefix" \
        --enable-static --enable-pic --disable-cli --disable-opencl --bit-depth=8 --chroma-format=420
    quiet make -j"$JOBS" install

    log "$target: dav1d"
    cd "$dir/dav1d"
    local cpu=$arch system=${os/mingw32/windows}
    local words=() word
    for word in $cc; do words+=("'$word'"); done
    cat >cross.txt <<EOF
[binaries]
c = [$(IFS=,; echo "${words[*]}")]
ar = '${tools}ar'
strip = '${tools}strip'
[host_machine]
system = '$system'
cpu_family = '$cpu'
cpu = '$cpu'
endian = 'little'
EOF
    quiet meson setup build --cross-file cross.txt --prefix="$prefix" --libdir=lib --buildtype=release \
        --default-library=static -Denable_tools=false -Denable_tests=false -Denable_examples=false
    quiet ninja -C build install

    log "$target: libvpx"
    cd "$dir/libvpx"
    local cxx=${cc/clang/clang++}
    CC="$cc" CXX="${cxx/gcc/g++}" LD="$cc" CROSS="$tools" quiet ./configure --target="$vpx" --prefix="$prefix" \
        --enable-static --disable-shared --enable-pic --disable-vp8 --disable-vp9-decoder --disable-webm-io --disable-libyuv \
        --disable-examples --disable-tools --disable-docs --disable-unit-tests
    quiet make -j"$JOBS"
    quiet make install

    log "$target: $FFMPEG"
    cd "$dir/$FFMPEG"
    export PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig"
    quiet ./configure --prefix="$prefix" --enable-cross-compile --target-os="$os" --arch="$arch" \
        --cc="$cc" --cross-prefix="$tools" --pkg-config=pkg-config --pkg-config-flags=--static \
        --extra-cflags="-I$prefix/include" \
        --enable-gpl --enable-version3 --enable-static --disable-shared --disable-autodetect \
        --disable-everything --disable-doc --disable-debug --disable-network \
        --disable-programs --enable-ffmpeg --disable-avdevice \
        --enable-libx264 --enable-libvpx --enable-libmp3lame --enable-libdav1d --enable-protocol=file,pipe \
        --enable-decoder="$(list "${DECODERS[@]}")" --enable-encoder="$(list "${ENCODERS[@]}")" \
        --enable-demuxer="$(list "${DEMUXERS[@]}")" --enable-muxer="$(list "${MUXERS[@]}")" \
        --enable-parser="$(list "${PARSERS[@]}")" --enable-bsf="$(list "${BSFS[@]}")" \
        --enable-filter="$(list "${FILTERS[@]}")" "$@" --extra-ldflags="-L$prefix/lib ${LINK:-}"
    grep -q '^#define CONFIG_LIBX264_ENCODER 1' config_components.h || die "no H.264 encoder"
    grep -q '^#define CONFIG_LIBVPX_VP9_ENCODER 1' config_components.h || die "no VP9 encoder"
    grep -q '^#define CONFIG_LIBDAV1D_DECODER 1' config_components.h || die "no AV1 decoder"
    grep -q '^#define CONFIG_PAM_ENCODER 1' config_components.h || die "no PAM encoder"
    quiet make -j"$JOBS" "ffmpeg$exe"

    mkdir -p "$OUT"
    cp "ffmpeg$exe" "$OUT/filekit-ffmpeg-$target$exe"
    "${tools}strip" "$OUT/filekit-ffmpeg-$target$exe"
    cd "$HERE"
}

[[ $OS =~ ^(linux|windows|macos)$ ]] || die "usage: build.sh linux|windows|macos"
log "sources"
fetch "https://ffmpeg.org/releases/$FFMPEG.tar.xz" "$FFMPEG.tar.xz" "$FFMPEG_SHA256"
fetch "https://downloads.sourceforge.net/project/lame/lame/${LAME#lame-}/$LAME.tar.gz" "$LAME.tar.gz" "$LAME_SHA256"
quiet git clone --branch stable https://code.videolan.org/videolan/x264.git "$WORK/x264"
quiet git -C "$WORK/x264" checkout "$X264_COMMIT"
quiet git clone --depth 1 --branch "$VPX" https://github.com/webmproject/libvpx.git "$WORK/libvpx"
[[ $(git -C "$WORK/libvpx" rev-parse HEAD) == "$VPX_COMMIT" ]] || die "libvpx $VPX is not the pinned commit"
quiet git clone --depth 1 --branch "$DAV1D" https://code.videolan.org/videolan/dav1d.git "$WORK/dav1d"
[[ $(git -C "$WORK/dav1d" rev-parse HEAD) == "$DAV1D_COMMIT" ]] || die "dav1d $DAV1D is not the pinned commit"

case "$OS" in
    linux)
        build x86_64-unknown-linux-gnu x86_64-linux-gnu linux x86_64 gcc "" --enable-pthreads ;;
    windows)
        # One .exe that needs nothing but Windows itself.
        LINK=-static build x86_64-pc-windows-msvc x86_64-w64-mingw32 mingw32 x86_64 \
            x86_64-w64-mingw32-gcc x86_64-w64-mingw32- --enable-w32threads
        ! x86_64-w64-mingw32-objdump -p "$OUT"/*.exe | grep -iE 'DLL Name: (lib|zlib)' || die "it needs a DLL that Windows does not have" ;;
    macos)
        build aarch64-apple-darwin aarch64-apple-darwin darwin aarch64 "clang -arch arm64 -mmacosx-version-min=11.0" "" --enable-pthreads
        build x86_64-apple-darwin x86_64-apple-darwin darwin x86_64 "clang -arch x86_64 -mmacosx-version-min=10.13" "" --enable-pthreads
        # A universal app needs all three.
        lipo -create "$OUT"/filekit-ffmpeg-{aarch64,x86_64}-apple-darwin -output "$OUT/filekit-ffmpeg-universal-apple-darwin"
        codesign --force --sign - "$OUT"/filekit-ffmpeg-*-apple-darwin # stripping broke the signature
        ;;
esac
ls -l "$OUT"
