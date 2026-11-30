#!/usr/bin/env bash
# Rebuild the arm64 FastRPC backend archive and the v79 DSP skeleton on Linux.
set -euo pipefail
: "${ANDROID_NDK_HOME:?use project NDK 25.2.9519653}" "${HEXAGON_SDK_ROOT:?use Hexagon SDK 6.7.0.0}"
engine=$(realpath "${1:?pass a clean checkout of the pinned MobiInfer source}")
out=$(realpath -m "${2:?pass a separate build directory}")
test "$(git -C "$engine" rev-parse HEAD)" = 230f08a87e1a3da980bf0a4dc799e4ab5aade132
git -C "$engine" diff --quiet HEAD --
root=$(cd "$(dirname "$0")" && pwd)
cmake -G Ninja -S "$engine" -B "$out" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF -DGGML_OPENMP=OFF \
    -DGGML_BACKEND_DL=OFF -DGGML_HEXAGON=ON -DHEXAGON_SDK_ROOT="$HEXAGON_SDK_ROOT" \
    -DPREBUILT_LIB_DIR=android_aarch64 -DGGML_HEXAGON_PREBUILT_LIB_DIR=android_aarch64 \
    -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF
cmake --build "$out" --target ggml-hexagon htp-v79 --parallel 4
lib="$out/ggml/src/ggml-hexagon"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" -g \
    -o "$root/src/main/cpp/hexagon/libggml-hexagon.a" "$lib/libggml-hexagon.a"
cp "$lib/libggml-htp-v79.so" "$root/src/main/assets/mobiinfer-hexagon/"
