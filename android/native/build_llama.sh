#!/usr/bin/env bash
# Builds llama.cpp's llama-server for Android phones (arm64) as fully static executables,
# without the Android NDK: Zig cross-compiles against musl, so the binary needs nothing from Android.
#   out/libllamaserver.so       ARMv8.2 + dot product + fp16 (most phones from 2018 on)
#   out/libllamaserver_base.so  plain ARMv8 (older phones)
# They're named lib*.so so Android unpacks them into the app's native-library folder, the one place
# an app may run programs from. The llama.cpp source comes from the llama-cpp-python release on PyPI.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${LLAMA_WORK:-$HOME/.cache/andrey-llama}"
LCP_VERSION="${LCP_VERSION:-0.3.38}"
mkdir -p "$WORK" "$HERE/out"
cd "$WORK"
if [ ! -d "llama_cpp_python-$LCP_VERSION" ]; then
  url=$(curl -fsSL "https://pypi.org/pypi/llama-cpp-python/$LCP_VERSION/json" | python3 -c "import json,sys; print([u['url'] for u in json.load(sys.stdin)['urls'] if u['packagetype']=='sdist'][0])")
  curl -fsSL -o lcp.tar.gz "$url" && tar xzf lcp.tar.gz
fi
SRC="$WORK/llama_cpp_python-$LCP_VERSION/vendor/llama.cpp"
[ -x "$WORK/zig/ziglang/zig" ] || pip install -q --target "$WORK/zig" ziglang==0.17.1
ZIG="$WORK/zig/ziglang/zig"
for t in cc c++; do
  printf '#!/bin/sh\nexec %s %s -target aarch64-linux-musl -mcpu=${ZIG_MCPU:-generic} "$@"\n' "$ZIG" "$t" > "$WORK/z$t"
done
printf '#!/bin/sh\nexec %s ar "$@"\n' "$ZIG" > "$WORK/zar"
printf '#!/bin/sh\nexec %s ranlib "$@"\n' "$ZIG" > "$WORK/zranlib"
chmod +x "$WORK"/zcc "$WORK"/zc++ "$WORK"/zar "$WORK"/zranlib
build() {
  name=$1; export ZIG_MCPU=$2; out=$3
  rm -rf "$WORK/build-$name"
  cmake -S "$SRC" -B "$WORK/build-$name" -G Ninja \
    -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
    -DCMAKE_C_COMPILER="$WORK/zcc" -DCMAKE_CXX_COMPILER="$WORK/zc++" -DCMAKE_AR="$WORK/zar" -DCMAKE_RANLIB="$WORK/zranlib" \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=ON -DLLAMA_BUILD_TOOLS=ON \
    -DLLAMA_BUILD_APP=OFF -DLLAMA_CONNECT=OFF -DLLAMA_USE_PREBUILT_UI=OFF -DLLAMA_BUILD_UI=OFF \
    -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DCMAKE_EXE_LINKER_FLAGS="-static" > "$WORK/cmake-$name.log"
  cmake --build "$WORK/build-$name" -j"$(nproc)" --target llama-server > "$WORK/make-$name.log"
  aarch64-linux-gnu-strip -o "$HERE/out/$out" "$WORK/build-$name/bin/llama-server"
  echo "built $out"
}
build dotprod cortex_a55 libllamaserver.so
build base generic libllamaserver_base.so
