#!/usr/bin/env bash
set -euo pipefail
cd "$SRCROOT/../.."
source scripts/env.sh
case "$PLATFORM_NAME" in
  iphoneos) target=aarch64-apple-ios ;;
  iphonesimulator)
    case "$ARCHS" in
      arm64) target=aarch64-apple-ios-sim ;;
      x86_64) target=x86_64-apple-ios ;;
      *) echo "请指定单个模拟器架构" >&2; exit 1 ;;
    esac ;;
  *) exit 1 ;;
esac
# 避免 Xcode 将目标 SDK 和编译选项传给宿主机构建脚本。
unset SDKROOT CC CXX CFLAGS CXXFLAGS LDFLAGS
export CARGO_TARGET_DIR="$ROOT/target"
cargo build --locked -p agent-core --lib --release --target "$target"
cp "target/$target/release/libagent_core.a" "$BUILT_PRODUCTS_DIR/libagent_core.a"
