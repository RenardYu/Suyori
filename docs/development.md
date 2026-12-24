# 原生调试与构建边界

## Docker 构建

在仓库根目录运行与 [CI](../.github/workflows/ci.yml) 相同的命令。首次构建需要联网，之后复用 BuildKit 缓存。

```bash
./scripts/docker.sh core       # 格式检查、Clippy 和 Rust 测试
./scripts/docker.sh android    # APK、AAB、Lint 和测试包编译
```

APK 位于 `target/docker/android/app-debug.apk`，支持 arm64-v8a 和 x86_64。Android 构建使用 linux/amd64。首次运行可在交互终端确认 SDK 许可，也可用 ANDROID_LICENSE_FILE 指定有效许可文件或复用 ANDROID_HOME 下的许可记录。

构建上下文只包含共享核心、构建脚本、Android 源码和构建清单。宿主机的工作区数据库、调试密钥、SDK、Gradle 缓存及 iOS 工程均不参与镜像构建。SDK 许可和可选的固定调试签名（`ANDROID_DEBUG_KEYSTORE`，默认 `~/.config/suyori/debug.keystore`）由 BuildKit 临时挂载。把调试签名固定在宿主机该路径并自行备份，可避免清理 Docker 缓存或换机后因签名变化导致无法覆盖安装。CI 与发布流水线从仓库秘密 `ANDROID_DEBUG_KEYSTORE_B64` 还原同一份签名，并用 `scripts/verify-apk-signature.sh` 核对 `apps/android/signing-cert.sha256` 中锁定的证书指纹，缺少秘密或指纹不符时直接失败，禁止发布随机签名的 APK。

## iOS

Xcode 编译 SwiftUI，Rust 静态库需匹配目标 Apple SDK 与 CPU 架构。保留 macOS 原生构建阶段以复用本地 SDK、模拟器和签名环境。Rust 版本由 [rust-toolchain.toml](../rust-toolchain.toml) 固定。交叉目标按需启用。

```bash
rustup target add aarch64-apple-ios aarch64-apple-ios-sim
./scripts/check.sh ios
```

真机调试时打开 [Xcode 工程](../apps/ios/MobileAgent.xcodeproj)，在 MobileAgent 目标的 Signing & Capabilities 中选择 Team，连接并选中 iPhone 后运行。工程由 [project.yml](../apps/ios/project.yml) 和 XcodeGen 2.44.1 生成。

在 Apple Silicon 上也可以解压[模拟器包](downloads.md)，启动 iOS 模拟器后运行 `xcrun simctl install booted MobileAgent.app`。

界面测试会打开文件面板、操作权限和测试配置，建议用独立模拟器。测试使用随机临时凭据。iOS 通过注入模拟网络响应验证流式输出、追问和文件授权拒绝，Android 使用临时数据库和 JNI 验证消息请求。流式回放使用本地构造的帧，不访问真实服务。

Intel 模拟器使用 x86_64-apple-ios。测试脚本优先使用已启动的 iPhone 模拟器，可用 IOS_SIMULATOR_ID 指定测试设备。若 Xcode 已有运行时但设备显示 unavailable，可用 `xcrun simctl runtime list` 检查镜像，必要时执行 `xcrun simctl runtime scan-and-mount` 重新挂载。

## Android

[Android 工程](../apps/android) 使用 JDK 21、Gradle Wrapper、SDK 35、Build Tools 35.0.0、NDK 27.2.12479018。Android Studio 与原生命令行共用 Gradle 构建阶段。设备测试使用独立的临时数据库，建议只连接测试设备。

```bash
rustup target add aarch64-linux-android x86_64-linux-android
./scripts/check.sh android
./scripts/check.sh android-test
```

本地 SDK 由 ANDROID_HOME 指定。调试产物在 `apps/android/app/build/outputs/` 下。Gradle 预构建阶段生成两种 ABI 的 JNI 动态库，并按 [Android 内存页兼容指南](https://developer.android.com/guide/practices/page-sizes) 设置 16 KiB 对齐。

### 文件测试

常规 Android 测试跳过交互式文件夹测试。要验证系统文件读写，在独立的 API 35 测试模拟器创建 Documents/Suyori11，放入包含 Suyori 字样的 UTF-8 文件 check.txt，安装调试 APK 和测试 APK 后执行以下命令。测试应用启动后，在 60 秒内点「＋」→「工作区」→「选择文件夹」，选择这个测试目录并授予系统权限。测试仅对随机新建的 TXT 执行覆盖、移动和删除，核对同名保护、过期授权拒绝、从默认工作区移出及回读结果。

```bash
adb shell am instrument -w -e folderTest Suyori11 dev.suyori.test/androidx.test.runner.AndroidJUnitRunner
```

### 相册测试

普通回归不会删除相册照片。交互验证请使用全新的 Android 15 测试模拟器，预先导入一张专用测试图片。第一条命令使用模拟模型发起相册查找，手动允许查找、授予照片权限、只勾选测试图并确认系统回收站操作。第二条命令复用已授权状态，验证普通权限拒绝查找、完全访问自动查找以及关闭预览不删除。

```bash
adb shell am instrument -w -e photoTest Suyori13 -e class 'dev.mobileagent.SearchTest#interactivePhotoReview' dev.suyori.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e photoTest Suyori13 -e class 'dev.mobileagent.SearchTest#fullAccessStillWaitsForPhotoSelection' dev.suyori.test/androidx.test.runner.AndroidJUnitRunner
```

iOS 的相册读取用例仅在名称以 Suyori-search-QA 开头、预先授权并已导入近 31 天测试图的模拟器运行。目录删除在临时目录验证。

### Android 版本检测与发布约定

Android applicationId 和 iOS Bundle ID 使用 dev.suyori。Kotlin 命名空间和 JNI 桥为 dev.mobileagent，iOS 工程名为 MobileAgent。

发布后核对 [GitHub Releases](https://github.com/RenardYu/Suyori/releases) 的实际附件，同步更新[中文首页](../README.md)、[英文首页](../README.en.md)和[历史版本下载](downloads.md)。最新构建放在清单首行，保留其余版本的下载链接。

- [Updates.kt](../apps/android/app/src/main/java/dev/mobileagent/Updates.kt) 匿名 GET [最近 30 条发布](https://api.github.com/repos/RenardYu/Suyori/releases?per_page=30)。[GitHub 的 latest 接口](https://docs.github.com/en/rest/releases/releases#get-the-latest-release)不包含预发布。过滤草稿、无安装包或与标签不匹配的版本，按最大正整数构建号判断是否更新。
- 标签使用 `vX.Y.Z-preview.N` 或 `vX.Y.Z`，安装包使用 `suyori-X.Y.Z-N-android-debug.apk`。N 必须与 APK 的 versionCode 相同，持续递增。发布前用 aapt 和 apksigner 核验包名、构建号和与上版证书的一致性。检测依赖文件名，安装由系统验证签名。
- 版本请求不携带模型凭据或会话内容，禁用重定向，响应上限 1 MiB。仅缓存检查时间、标签、构建号与失败标志。手动检查不受 24 小时限制。跳转目标只从固定仓库和已校验的标签构造，不执行静默下载或安装。

## 应用图标

[方形原稿](brand/suyori.png)为 2048 像素的 sRGB PNG。替换原稿后在 macOS 运行 `./scripts/app-icons.sh` 刷新两端资源。保留白底和完整画面，不预先绘制圆角。iOS 使用无透明通道的 1024 像素 AppIcon，侧栏使用独立的小图。Android 在 108 dp 自适应图层中居中放置约 72 dp 的方形图像，由桌面应用遮罩。Android 侧栏和 README 共用同一张 512 像素资源。

## 核心

有本机 Rust 和 C 工具链时可执行 `./scripts/check.sh core`。C 编译器用于构建 SQLite。所有 Rust 构建使用锁文件。项目内工具目录 `.tools/` 与构建产物均忽略，不应随提交归档。

### 模拟器中文输入排查

在 iOS 27.2 模拟器上，拼音输入 `nihao` 后按空格可以得到「你好」。按住 Option 依次输入 `H`、`A`、`L`、`=` 可复现 `˙å¬≠`。如果候选条已经出现这串符号，先松开左右 Option，重新聚焦输入框，再用拼音选词。可用屏幕键盘对照。此时文字仍在输入阶段，排查不需要发送消息或读取凭据。输入框应保留用户有意输入的特殊符号。
