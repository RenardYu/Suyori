#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-core}" in
  core)
    docker buildx build --target core --output type=cacheonly --progress=plain .
    ;;
  android)
    # 构建容器复用现有许可。新环境由使用者明确同意后才传入许可记录。
    license="${ANDROID_LICENSE_FILE:-.tools/android/licenses/android-sdk-license}"
    if [[ ! -s "$license" && -n "${ANDROID_HOME:-}" ]]; then
      license="$ANDROID_HOME/licenses/android-sdk-license"
    fi
    if [[ ! -s "$license" && -t 0 && -t 1 && -z "${ANDROID_LICENSE_FILE:-}" ]]; then
      # 在全新机器上让 SDK 管理器展示条款，用户自行决定是否接受。
      license=".tools/android/licenses/android-sdk-license"
      mkdir -p .tools/android/licenses
      docker buildx build --platform linux/amd64 --target android-cli --load -t mobile-agent-android-cli:local .
      docker run --rm -it --platform linux/amd64 \
        -v "$PWD/.tools/android/licenses:/opt/android/licenses" \
        mobile-agent-android-cli:local sdkmanager "platforms;android-35"
    fi
    if [[ ! -s "$license" ]]; then
      echo "缺少 Android SDK 许可。请在交互终端运行或指定 ANDROID_LICENSE_FILE。" >&2
      exit 1
    fi
    keystore="${ANDROID_DEBUG_KEYSTORE:-$HOME/.config/suyori/debug.keystore}"
    secret_args=(--secret "id=license,src=$license")
    if [[ -s "$keystore" ]]; then
      secret_args+=(--secret "id=debug_keystore,src=$keystore")
    else
      # 随机调试签名与发布包不同，装到已有 Suyori 的手机上会签名冲突。
      echo "警告：未找到固定调试签名 $keystore，本次 APK 不能覆盖安装发布版。" >&2
    fi
    docker buildx build --platform linux/amd64 --target packages --progress=plain "${@:2}" \
      "${secret_args[@]}" --output type=local,dest=target/docker/android .
    ;;
  *) echo "用法: $0 [core|android]" >&2; exit 2 ;;
esac
