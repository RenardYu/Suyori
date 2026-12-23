#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 同一张方形原稿只转换资源尺寸，圆角和桌面遮罩交给系统。
source_png=docs/brand/suyori.png
assets=apps/ios/MobileAgent/Assets.xcassets
sips -Z 1024 "$source_png" --out "$assets/AppIcon.appiconset/AppIcon.png"
sips -Z 192 "$source_png" --out "$assets/Suyori.imageset/Suyori.png"
sips -Z 512 "$source_png" --out apps/android/app/src/main/res/drawable-nodpi/suyori.png
