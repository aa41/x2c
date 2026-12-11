#!/usr/bin/env bash
# Rebuilds the prebuilt JNI libraries of the component-showcase fixture plugin.
#
# The binaries are checked in so that building and verifying X2C does not require the NDK. Run this
# only after editing fixtures/producer-secondary/src/main/cpp; requires NDK r28 or newer (16 KB
# page alignment by default).
#
# Usage: scripts/build-fixture-native.sh [path/to/ndk]
set -euo pipefail
task_root=$(cd "$(dirname "$0")/.." && pwd)
task_sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
task_ndk=${1:-${ANDROID_NDK_HOME:-$(ls -d "$task_sdk"/ndk/* 2>/dev/null | sort -V | tail -1)}}
[[ -d "$task_ndk" ]] || { echo "Android NDK not found; pass its path as the first argument" >&2; exit 1; }
task_bin=$(ls -d "$task_ndk"/toolchains/llvm/prebuilt/*/bin | head -1)
task_source="$task_root/fixtures/producer-secondary/src/main/cpp"
task_output="$task_root/fixtures/producer-secondary/src/main/jniLibs"
task_flags=(-shared -fPIC -Os -Wall -Werror \
    -Wl,--build-id=none -Wl,-z,max-page-size=16384 -Wl,--no-undefined)
for task_target in arm64-v8a:aarch64-linux-android21 armeabi-v7a:armv7a-linux-androideabi21 \
        x86:i686-linux-android21 x86_64:x86_64-linux-android21; do
    task_abi=${task_target%%:*}
    task_triple=${task_target##*:}
    task_directory="$task_output/$task_abi"
    rm -rf "$task_directory"
    mkdir -p "$task_directory"
    "$task_bin/clang" --target="$task_triple" "${task_flags[@]}" \
        -Wl,-soname,libx2c_native_math.so \
        -o "$task_directory/libx2c_native_math.so" "$task_source/x2c_native_math.c"
    "$task_bin/clang" --target="$task_triple" "${task_flags[@]}" \
        -Wl,-soname,libx2c_native_probe.so -L"$task_directory" -lx2c_native_math \
        -o "$task_directory/libx2c_native_probe.so" "$task_source/x2c_native_probe.c"
    "$task_bin/llvm-strip" --strip-unneeded "$task_directory"/*.so
done
find "$task_output" -name '*.so' -exec ls -l {} +
