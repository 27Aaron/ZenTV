#!/bin/sh
# 把 stub.cpp 编成两个 ABI 的 libstdcxxstub.so，放进 app 的 jniLibs。
#
# 需要 clang（带 lld）。macOS 自带的 clang 缺 Android 用的链接器，最省事的办法是用 Docker：
#
#   docker run --rm --platform linux/arm64 -v "$PWD/tools/libstdcxx-stub:/src:ro" \
#     -v "$PWD/app/src/main/jniLibs:/out" debian:bookworm-slim \
#     sh -c 'apt-get update -qq && apt-get install -y -qq clang lld >/dev/null && sh /src/build.sh /out'
#
# 产物是二进制，平时不用重新生成；改了 stub.cpp 才需要跑一遍。
# 输出目录下已有同名文件会先备份成 .bak，编完对比没问题再删。
set -eu
OUT="$1"
SRC="$(cd "$(dirname "$0")" && pwd)/stub.cpp"
cd "$OUT"
for abi in arm64-v8a armeabi-v7a; do
  test -d "$abi" || { echo "missing $OUT/$abi" >&2; exit 1; }
  test -f "$abi/libstdcxxstub.so" && cp "$abi/libstdcxxstub.so" "$abi/libstdcxxstub.so.bak"
done

COMMON="-nostdlib -shared -fPIC -fno-exceptions -fno-rtti -fno-builtin -fno-stack-protector -Oz \
  -fuse-ld=lld -Wl,-soname,libstdc++.so -Wl,--build-id=none -Wl,-s"

clang++ --target=aarch64-linux-android24 $COMMON \
  -Wl,--hash-style=both -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack \
  -o arm64-v8a/libstdcxxstub.so "$SRC"
clang++ --target=armv7a-linux-androideabi24 -march=armv7-a -mthumb $COMMON \
  -Wl,--hash-style=both -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack \
  -o armeabi-v7a/libstdcxxstub.so "$SRC"

echo "done:"
ls -l arm64-v8a/libstdcxxstub.so armeabi-v7a/libstdcxxstub.so
