#!/usr/bin/env bash
set -euo pipefail
evaluation_dir=$(cd -- "$(dirname -- "$0")/.." && pwd)
source_dir=${1:?Provide the pinned Vikey source directory}
scratch=${2:?Provide disposable scratch under /mnt/data/scratch}
bash "$evaluation_dir/check.sh" "$source_dir" "$scratch/host-jni"
engine_dir=$source_dir/Engine
g++ -std=c++17 -O2 -w -I "$engine_dir" -I "$engine_dir/platforms" \
    "$evaluation_dir/claims/claim_driver.cpp" "$engine_dir/Driver.cpp" "$engine_dir/Engine.cpp" \
    "$engine_dir/Vietnamese.cpp" "$engine_dir/SmartSwitchKey.cpp" -o "$scratch/driver"
"${JAVA_HOME:?Set JAVA_HOME to JDK 21}/bin/javac" -cp "$scratch/host-jni/classes" \
    -d "$scratch/host-jni/classes" "$evaluation_dir/claims/AdapterClaims.java"
"${PYTHON:-python3}" "$evaluation_dir/gaps/check-parity.py" "$scratch"
