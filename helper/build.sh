#!/bin/sh
# Builds the read-only root helper for arm64 Android with the NDK's clang (API 28+).
#   ./build.sh [out dir]        (default: ./out)
# The NDK comes from $ANDROID_NDK_HOME, else the newest under $ANDROID_HOME/ndk.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/out}"
ndk="${ANDROID_NDK_HOME:-}"
if [ -z "$ndk" ]; then
  sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  ndk="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1)"
fi
[ -n "$ndk" ] && [ -d "$ndk" ] || { echo "No Android NDK found: set ANDROID_NDK_HOME" >&2; exit 1; }
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
mkdir -p "$out"
"$bin/aarch64-linux-android28-clang" -O2 -s -D_GNU_SOURCE -Wall -Wextra -Werror \
  -o "$out/viewer-helper" "$here/viewer-helper.c" -ldl
