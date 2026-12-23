#!/usr/bin/env bash
# Checks of the Transfer plugin's protocol on this computer, without a phone.
#
# Usage: ./run.sh [PEER]
#
# PEER is the desktop side (cargo build --example peer in desktop/wlan): then files also go between
# the two, in both directions and with TLS 1.3 and 1.2.
set -euo pipefail

peer=${1:+$(realpath "$1")}
cd "$(dirname "$0")/../../.."
out="android/build/transfer"
mkdir -p "$out"
kotlinc -jvm-target 11 -no-reflect -include-runtime -d "$out/checks.jar" \
    plugins/transfer/src/id/filekit/app/plugin/transfer/{Code,Identity,Link,Relay}.kt \
    android/src/id/filekit/app/core/transfer/Wire.kt android/plugin-api/src/id/filekit/plugin/TransferException.kt android/tests/transfer/Checks.kt
java -cp "$out/checks.jar" id.filekit.app.plugin.transfer.ChecksKt ${peer:+"$peer"}
