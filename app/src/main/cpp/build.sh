#!/usr/bin/env bash
set -euo pipefail
native_dir=$(cd -- "$(dirname -- "$0")" && pwd)
ndk_dir=${1:?Provide the Android NDK directory}
output_dir=${2:?Provide the native output directory}
engine_dir=$native_dir/vikey/Engine
mapfile -t engine_sources < "$native_dir/engine-sources.txt"
engine_sources=("${engine_sources[@]/#/$engine_dir/}")
for abi in arm64-v8a x86_64; do
    case "$abi" in arm64-v8a) triple=aarch64-linux-android;; x86_64) triple=x86_64-linux-android;; esac
    mkdir -p "$output_dir/$abi"
    "$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64/bin/${triple}31-clang++" \
        -std=c++17 -O2 -ffunction-sections -fdata-sections -shared -fPIC -static-libstdc++ \
        -fvisibility=hidden -fvisibility-inlines-hidden \
        -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--version-script="$native_dir/exports.map" -Wl,-s \
        -I "$engine_dir" -I "$engine_dir/platforms" "$native_dir/engine_jni.cpp" \
        "${engine_sources[@]}" -o "$output_dir/$abi/libvikey.so"
done
