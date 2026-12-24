#!/usr/bin/env bash
# 校验 APK 签名证书与仓库固定指纹一致，防止发布包因随机调试签名导致无法覆盖安装。
set -euo pipefail
cd "$(dirname "$0")/.."
apk="${1:-target/docker/android/app-debug.apk}"
pin_file="apps/android/signing-cert.sha256"
expected="$(tr -d ' :\n\r' < "$pin_file" | tr 'A-F' 'a-f')"

signer=""
for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk"; do
  if [[ -n "$sdk" && -d "$sdk/build-tools" ]]; then
    signer="$(ls -d "$sdk"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n1 || true)"
    [[ -n "$signer" ]] && break
  fi
done
if [[ -z "$signer" ]] && command -v apksigner >/dev/null; then signer="$(command -v apksigner)"; fi
if [[ -z "$signer" ]]; then
  echo "找不到 apksigner，无法校验签名。" >&2
  exit 1
fi

actual="$("$signer" verify --print-certs "$apk" | sed -n 's/.*certificate SHA-256 digest: *//p' | head -n1 | tr -d ' :\n\r' | tr 'A-F' 'a-f')"
if [[ "$actual" != "$expected" ]]; then
  echo "::error::APK 签名指纹不一致：期望 $expected，实际 ${actual:-无}。发布包必须使用固定调试签名（ANDROID_DEBUG_KEYSTORE）。" >&2
  exit 1
fi
echo "APK 签名指纹已核对：$actual"
