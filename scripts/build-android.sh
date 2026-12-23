#!/usr/bin/env bash
set -euo pipefail
source scripts/env.sh
ndk="${ANDROID_HOME:?请设置 ANDROID_HOME}/ndk/27.2.12479018"
case "$(uname)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "请在 macOS 或 Linux 构建" >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
export AR="$bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android26-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export CC_x86_64_linux_android="$CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
export CARGO_TARGET_DIR="$ROOT/target"
for abi in arm64-v8a x86_64; do
  target=aarch64-linux-android
  if [[ "$abi" == x86_64 ]]; then target=x86_64-linux-android; fi
  # 两种 ABI 都显式按 16 KiB 对齐，兼容较大内存页的设备。
  cargo rustc --locked -p agent-core --lib --release --target "$target" \
    -- -C link-arg=-Wl,-z,max-page-size=16384
  out="$ROOT/apps/android/app/build/rustLibs/$abi"
  mkdir -p "$out"
  "$bin/llvm-strip" -o "$out/libagent_core.so" "target/$target/release/libagent_core.so"
done
