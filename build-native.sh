#!/usr/bin/env bash
set -euo pipefail
evaluation_dir=$(cd -- "$(dirname -- "$0")" && pwd)
source_dir=${1:?Provide the pinned Vikey source directory}
ndk_dir=${2:?Provide Android NDK 27.0.12077973}
output_dir=${3:?Provide a disposable Android native output directory}
"${PYTHON:-python3}" "$evaluation_dir/scripts/verify-engine.py" "$source_dir"
engine_dir=$source_dir/Engine
for abi in arm64-v8a x86_64; do
    case "$abi" in arm64-v8a) triple=aarch64-linux-android;; x86_64) triple=x86_64-linux-android;; esac
    mkdir -p "$output_dir/$abi"
    "$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64/bin/${triple}31-clang++" \
        -std=c++17 -O2 -shared -fPIC -static-libstdc++ -fvisibility=hidden \
        -I "$engine_dir" -I "$engine_dir/platforms" "$evaluation_dir/engine_jni.cpp" \
        "$engine_dir/Engine.cpp" "$engine_dir/Vietnamese.cpp" "$engine_dir/SmartSwitchKey.cpp" \
        "$engine_dir/Driver.cpp" -o "$output_dir/$abi/libvikey.so"
done
