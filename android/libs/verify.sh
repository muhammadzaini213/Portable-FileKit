#!/usr/bin/env bash
# Checks that the vendored jars are the ones published on Maven Central, byte for byte.
# Needs the internet; CI runs it. F-Droid can use it to fetch the jars instead of trusting ours:
#   ./verify.sh fetch DIR   downloads the jars into DIR (and checks them)
set -euo pipefail
cd "$(dirname "$0")"

# file  Maven path  sha256 (the same as the jar in this folder)
JARS=(
    "commons-compress-1.27.1.jar org/apache/commons/commons-compress/1.27.1 293d80f54b536b74095dcd7ea3cf0a29bbfc3402519281332495f4420d370d16"
    "commons-io-2.17.0.jar commons-io/commons-io/2.17.0 4aa4ca48f3dfd30b78220b7881d8cb93eac4093ec94361b6befa9487998a550b"
    "commons-lang3-3.17.0.jar org/apache/commons/commons-lang3/3.17.0 6ee731df5c8e5a2976a1ca023b6bb320ea8d3539fbe64c8a1d5cb765127c33b4"
    "xz-1.9.jar org/tukaani/xz/1.9 211b306cfc44f8f96df3a0a3ddaf75ba8c5289eed77d60d72f889bb855f535e5"
    "zip4j-2.11.5.jar net/lingala/zip4j/zip4j/2.11.5 fee9a941f286166d4a19719d818f20e9f3addb3cbd7291c08b67f0e0ce75a9fd"
)

dir="$(mktemp -d)"
[[ "${1:-}" == fetch ]] && dir="${2:?usage: verify.sh fetch DIR}" && mkdir -p "$dir"
bad=0
for line in "${JARS[@]}"; do
    read -r file path sum <<<"$line"
    curl -fsSL --retry 3 -o "$dir/$file" "https://repo1.maven.org/maven2/$path/$file"
    got="$(sha256sum "$dir/$file" | cut -d' ' -f1)"
    if [[ "$got" != "$sum" ]]; then echo "MISMATCH: $file from Maven Central"; bad=1; continue; fi
    if [[ "${1:-}" != fetch && "$(sha256sum "$file" | cut -d' ' -f1)" != "$sum" ]]; then
        echo "MISMATCH: $file in android/libs"; bad=1; continue
    fi
    echo "ok $file"
done
exit "$bad"
