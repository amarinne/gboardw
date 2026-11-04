#!/usr/bin/env bash
set -euo pipefail
evaluation_dir=$(cd -- "$(dirname -- "$0")" && pwd)
source_dir=${1:?Usage: check.sh /absolute/path/to/pinned/Vikey}
scratch_dir=${2:?Provide a disposable build directory under /mnt/data/scratch}
"${PYTHON:-python3}" "$evaluation_dir/scripts/verify-engine.py" "$source_dir"
java_dir=${JAVA_HOME:?Set JAVA_HOME to JDK 21}
engine_dir=$source_dir/Engine
mkdir -p "$scratch_dir/classes"
g++ -std=c++17 -O2 -fPIC -shared -I "$java_dir/include" -I "$java_dir/include/linux" \
  -I "$engine_dir" -I "$engine_dir/platforms" "$evaluation_dir/engine_jni.cpp" \
  "$engine_dir/Engine.cpp" "$engine_dir/Vietnamese.cpp" "$engine_dir/SmartSwitchKey.cpp" \
  "$engine_dir/Driver.cpp" -o "$scratch_dir/libvikey.so"
"$java_dir/bin/javac" -d "$scratch_dir/classes" "$evaluation_dir/core/NativeEngine.java" \
  "$evaluation_dir/core/WordComposer.java" "$evaluation_dir/core/CallbackHost.java" "$evaluation_dir/core/GuardedHost.java" "$evaluation_dir/ComposerTest.java"
"$java_dir/bin/java" -Xcheck:jni -Djava.library.path="$scratch_dir" -cp "$scratch_dir/classes" com.ez.gboardw.engine.ComposerTest
