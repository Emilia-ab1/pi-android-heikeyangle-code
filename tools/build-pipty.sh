#!/usr/bin/env bash
# 从源码构建 Pi 自研 POSIX PTY JNI 桥接库（app/src/main/cpp/pipty.c），产出 `libpipty.so`。
#
# 产物：arm64-v8a Android 动态库（ET_DYN，16 KB 页对齐），零第三方依赖，仅链接 bionic libc。
# 用法：
#   tools/build-pipty.sh [输出目录]
#   输出目录默认 app/src/main/jniLibs/arm64-v8a。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/app/src/main/cpp/pipty.c"
OUT="${1:-$ROOT/app/src/main/jniLibs/arm64-v8a}"

if [ ! -f "$SRC" ]; then
  echo "找不到源码：$SRC" >&2
  exit 1
fi

# ---------------------------------------------------------------- NDK
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  for base in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk" "/usr/local/lib/android/sdk"; do
    [ -n "$base" ] && [ -d "$base/ndk" ] || continue
    ANDROID_NDK_HOME="$(find "$base/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n1)"
    [ -n "$ANDROID_NDK_HOME" ] && break
  done
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  echo "需要 NDK：设 ANDROID_NDK_HOME，或让 \$ANDROID_HOME/ndk/ 下有一个 NDK（推荐 27.2.12479018）" >&2
  exit 2
fi

PREBUILT="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d | head -n1)"
CC="$PREBUILT/bin/aarch64-linux-android26-clang"
if [ ! -x "$CC" ]; then
  echo "找不到 NDK clang：$CC" >&2
  exit 2
fi

mkdir -p "$OUT"
TARGET="$OUT/libpipty.so"

"$CC" \
  -shared -fPIC -O2 -fvisibility=hidden \
  -Wall -Wextra -Werror \
  -Wl,-z,max-page-size=16384 \
  -Wl,--build-id=none \
  -s \
  -o "$TARGET" \
  "$SRC"

if ! file "$TARGET" | grep -q 'ELF 64-bit.*shared object.*ARM aarch64'; then
  echo "libpipty.so 产物架构或类型不对：$(file "$TARGET")" >&2
  exit 1
fi

# 校验 Android 15+ 16 KB 页对齐要求（所有 LOAD 段 Align >= 0x4000）
if command -v readelf >/dev/null 2>&1; then
  readelf -lW "$TARGET" | python3 -c '
import sys
for line in sys.stdin:
    parts = line.split()
    if parts and parts[0] == "LOAD":
        align = int(parts[-1], 0)
        if align < 16384:
            sys.stderr.write(f"libpipty.so 存在非 16 KB 对齐的 LOAD 段：{line}")
            sys.exit(1)
'
fi

chmod 0755 "$TARGET"
echo "已写入 $TARGET ($(stat -c %s "$TARGET") 字节)"
