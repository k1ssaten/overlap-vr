#!/bin/sh
# Builds the native libraries. ANDROID_NDK is the folder of the NDK (r29 was used).
set -e
cd "$(dirname "$0")"
out=../app/src/main/jniLibs/arm64-v8a
mkdir -p "$out"
for name in headpose handles anchors; do
  flags=""
  if [ "$name" = anchors ]; then flags="-Wl,--exclude-libs,ALL -Wl,--gc-sections"; fi
  "$ANDROID_NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android33-clang++ -std=c++17 -O2 -Wall -Wextra \
    -static-libstdc++ -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,--strip-all $flags $name.cpp -o "$out/lib$name.so" -ldl
done
