#!/usr/bin/env bash
# Build the ffmpeg command-line tool for the Media plugin, with LAME for MP3.
#
# Usage: plugins/media/native/build-ffmpeg.sh [abi ...]     (default: arm64-v8a armeabi-v7a x86_64)
#
# Output: plugins/media/native/out/lib/<abi>/libffmpeg.so — the ffmpeg executable, named like
# a library so Android installs it into the app's native library folder, the only place an
# app may run a binary from. build-plugin.sh packs it into the APK.
#
# GitHub Actions runs this (.github/workflows/android.yml).
# Sources are pinned by SHA-256 and cached in $FFMPEG_CACHE (default /tmp/opencode/ffmpeg-build).
# Only the decoders, encoders and containers FileKit uses are enabled, to keep the plugin small.
# Video is encoded with Android's own codecs through ffmpeg's *_mediacodec encoders: without a
# JVM ffmpeg uses the NDK MediaCodec API (configure still wants --enable-jni), so no x264 or
# libvpx is bundled. LGPL v3 build (--enable-version3), compatible
# with FileKit's GPL-3.0-or-later.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CACHE="${FFMPEG_CACHE:-/tmp/opencode/ffmpeg-build}"
OUT="$HERE/out"
API=26
if [[ $# -gt 0 ]]; then ABIS=("$@"); else ABIS=(arm64-v8a armeabi-v7a x86_64); fi

FFMPEG_VERSION=8.0.4
FFMPEG_SHA256=4ac09a40b68b0d5328c195b264ed92021d821bfc26dfba80c3be25c47aec2e3a
LAME_VERSION=3.100
LAME_SHA256=ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e

ANDROID_HOME="${ANDROID_HOME:-$HOME/SDKs/android}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
JOBS="$(nproc)"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }
[[ -x "$TC/bin/clang" ]] || die "Android NDK not found (looked in $ANDROID_HOME/ndk)"

fetch() { # url file sha256
    local file="$CACHE/src/$2"
    mkdir -p "$CACHE/src"
    [[ -f "$file" ]] || { log "download $2"; curl -sSfL --retry 5 --retry-all-errors -o "$file.part" "$1" && mv "$file.part" "$file"; }
    echo "$3  $file" | sha256sum -c --quiet || die "checksum mismatch: $file"
}
fetch "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz" "ffmpeg-$FFMPEG_VERSION.tar.xz" "$FFMPEG_SHA256"
fetch "https://downloads.sourceforge.net/project/lame/lame/$LAME_VERSION/lame-$LAME_VERSION.tar.gz" "lame-$LAME_VERSION.tar.gz" "$LAME_SHA256"

DECODERS=(
    aac aac_latm ac3 alac flac mp1 mp2 mp3 mp3float opus vorbis
    wmav1 wmav2 wmapro wmalossless wmavoice adpcm_ima_wav adpcm_ms gsm_ms
    pcm_alaw pcm_mulaw pcm_u8 pcm_s8 pcm_s16le pcm_s16be pcm_s24le pcm_s24be pcm_s32le pcm_s32be
    pcm_f32le pcm_f32be pcm_f64le pcm_f64be
    h263 h264 hevc mpeg1video mpeg2video mpeg4 msmpeg4v1 msmpeg4v2 msmpeg4v3 flv vp6f vp8 vp9
    wmv1 wmv2 wmv3 vc1 mjpeg theora gif png rawvideo
)
ENCODERS=(
    libmp3lame vorbis opus flac aac pcm_s16le gif
    h264_mediacodec hevc_mediacodec vp8_mediacodec vp9_mediacodec mpeg4
)
DEMUXERS=(mov matroska avi flv asf aiff wav mp3 ogg flac aac ac3 gif mpegps mpegts)
MUXERS=(mp3 ogg opus flac mp4 ipod mov matroska webm gif wav adts)
PARSERS=(aac ac3 flac h263 h264 hevc mpeg4video mpegaudio mpegvideo opus vorbis vp8 vp9 gif mjpeg vc1)
BSFS=(aac_adtstoasc h264_mp4toannexb hevc_mp4toannexb vp9_superframe extract_extradata h264_metadata hevc_metadata)
FILTERS=(aresample aformat anull atrim asetpts null format scale fps trim setpts split palettegen paletteuse transpose)

list() { local IFS=,; echo "$*"; }

build_abi() {
    local abi="$1" triple host arch cpu extra=()
    case "$abi" in
        arm64-v8a) triple=aarch64-linux-android; host=aarch64-linux-gnu; arch=aarch64; cpu=armv8-a ;;
        # 32-bit phones. The NDK's compiler has another name than its libraries, and every ARM phone
        # with Android 8 has NEON.
        armeabi-v7a) triple=armv7a-linux-androideabi; host=arm-linux-gnueabi; arch=arm; cpu=armv7-a; extra=(--enable-neon) ;;
        x86_64)    triple=x86_64-linux-android;  host=x86_64-linux-gnu;  arch=x86_64;  cpu=x86-64; extra=(--disable-x86asm) ;;
        *) die "unsupported ABI $abi (arm64-v8a, armeabi-v7a, x86_64)" ;;
    esac
    local cc="$TC/bin/$triple$API-clang"
    local work="$CACHE/build/$abi"
    local prefix="$work/prefix"
    rm -rf "$work" && mkdir -p "$work" "$prefix"

    log "$abi: LAME $LAME_VERSION"
    tar -xzf "$CACHE/src/lame-$LAME_VERSION.tar.gz" -C "$work"
    (cd "$work/lame-$LAME_VERSION" \
        && CC="$cc" AR="$TC/bin/llvm-ar" RANLIB="$TC/bin/llvm-ranlib" CFLAGS="-O2 -fPIC" \
           ./configure --host="$host" --prefix="$prefix" \
               --disable-shared --enable-static --disable-frontend --disable-decoder >/dev/null \
        && make -j"$JOBS" >/dev/null 2>&1 && make install >/dev/null)

    log "$abi: ffmpeg $FFMPEG_VERSION"
    tar -xJf "$CACHE/src/ffmpeg-$FFMPEG_VERSION.tar.xz" -C "$work"
    (cd "$work/ffmpeg-$FFMPEG_VERSION" && ./configure \
        --prefix="$prefix" --target-os=android --arch="$arch" --cpu="$cpu" --enable-cross-compile \
        --cc="$cc" --cxx="$cc++" --ar="$TC/bin/llvm-ar" --nm="$TC/bin/llvm-nm" \
        --ranlib="$TC/bin/llvm-ranlib" --strip="$TC/bin/llvm-strip" \
        --extra-cflags="-O2 -fPIC -I$prefix/include" --extra-ldflags="-L$prefix/lib" \
        --enable-version3 --disable-shared --enable-static --enable-pic \
        --disable-autodetect --enable-pthreads --enable-jni --enable-mediacodec --enable-libmp3lame \
        --disable-everything --disable-doc --disable-debug --disable-network \
        --disable-programs --enable-ffmpeg --disable-avdevice \
        --enable-protocol=file,pipe \
        --enable-decoder="$(list "${DECODERS[@]}")" --enable-encoder="$(list "${ENCODERS[@]}")" \
        --enable-demuxer="$(list "${DEMUXERS[@]}")" --enable-muxer="$(list "${MUXERS[@]}")" \
        --enable-parser="$(list "${PARSERS[@]}")" --enable-bsf="$(list "${BSFS[@]}")" \
        --enable-filter="$(list "${FILTERS[@]}")" \
        "${extra[@]}" >"$work/configure.log" || { tail -20 "$work/configure.log"; tail -30 ffbuild/config.log; exit 1; })
    (cd "$work/ffmpeg-$FFMPEG_VERSION" && make -j"$JOBS" ffmpeg >"$work/make.log" 2>&1) || { tail -30 "$work/make.log"; die "ffmpeg build failed ($abi)"; }

    mkdir -p "$OUT/lib/$abi"
    "$TC/bin/llvm-strip" -o "$OUT/lib/$abi/libffmpeg.so" "$work/ffmpeg-$FFMPEG_VERSION/ffmpeg"
    # Android starts a program only if every library it needs is on the phone and its code needs no
    # changes while loading (no text relocations).
    local dynamic needed
    dynamic="$("$TC/bin/llvm-readelf" -d "$OUT/lib/$abi/libffmpeg.so")"
    ! grep -q TEXTREL <<< "$dynamic" || die "$abi: ffmpeg has text relocations"
    needed="$(sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' <<< "$dynamic" | sort | tr '\n' ' ')"
    log "$abi: needs $needed"
    for lib in $needed; do
        [[ $lib =~ ^lib(c|m|dl|z|log|android|mediandk)\.so$ ]] || die "ffmpeg needs $lib, which Android does not have"
    done
    log "$abi: $(du -h "$OUT/lib/$abi/libffmpeg.so" | cut -f1) $OUT/lib/$abi/libffmpeg.so"
}

for abi in "${ABIS[@]}"; do build_abi "$abi"; done

# Licence texts travel with the binary.
mkdir -p "$OUT/licenses"
cp "$CACHE/build/${ABIS[0]}/ffmpeg-$FFMPEG_VERSION/COPYING.LGPLv3" "$OUT/licenses/ffmpeg-COPYING.LGPLv3"
cp "$CACHE/build/${ABIS[0]}/lame-$LAME_VERSION/COPYING" "$OUT/licenses/lame-COPYING"
log "done"
