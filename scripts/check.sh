#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/env.sh

case "${1:-core}" in
  core)
    cargo fmt --all --check
    cargo clippy --locked --workspace --all-targets -- -D warnings
    cargo test --locked --workspace
    ;;
  android)
    cd apps/android
    ./gradlew :app:assembleDebug :app:bundleDebug :app:lintDebug :app:assembleDebugAndroidTest
    ;;
  android-test)
    cd apps/android
    ./gradlew :app:connectedDebugAndroidTest
    ;;
  ios)
    # 选择已安装的 iPhone 模拟器，允许开发者显式指定设备。
    device="${IOS_SIMULATOR_ID:-}"
    if [[ -z "$device" ]]; then
      device=$(xcrun simctl list devices available -j | python3 -c '
import json, sys
phones = [d for runtime, devices in json.load(sys.stdin)["devices"].items()
          if ".iOS-" in runtime for d in devices if d["name"].startswith("iPhone")]
if not phones:
    sys.exit("没有可用的 iPhone 模拟器")
print(next((d for d in phones if d["state"] == "Booted"), phones[0])["udid"])')
    fi
    xcodebuild -project apps/ios/MobileAgent.xcodeproj -scheme MobileAgent \
      -destination "platform=iOS Simulator,id=$device" -derivedDataPath target/ios \
      -parallel-testing-enabled NO test
    ;;
  *) echo "用法: $0 [core|android|android-test|ios]" >&2; exit 2 ;;
esac
