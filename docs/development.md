# 原生调试与构建边界

日常测试和 Android 打包使用 [Docker 入口](../README.md#默认用-docker-构建)。构建上下文只包含共享核心、构建脚本、Android 源码和构建清单。宿主机的工作区数据库、调试密钥、SDK、Gradle 缓存及 iOS 工程均不参与镜像构建。SDK 许可由 BuildKit 临时挂载。

## iOS

Xcode 编译 SwiftUI，Rust 静态库需匹配目标 Apple SDK 与 CPU 架构。保留 macOS 原生构建阶段以复用本地 SDK、模拟器和签名环境。Rust 版本由 [rust-toolchain.toml](../rust-toolchain.toml) 固定。交叉目标按需启用。

```bash
rustup target add aarch64-apple-ios aarch64-apple-ios-sim
./scripts/check.sh ios
```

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

常规 Android 测试跳过交互式文件夹测试。要验证系统文件读写，在独立的 API 35 测试模拟器创建 Documents/Suyori11，放入包含 Suyori 字样的 UTF-8 文件 check.txt，安装调试 APK 和测试 APK 后执行以下命令。测试应用启动后，在 60 秒内点「＋」，选择这个测试目录并授予系统权限。测试在其中新建唯一命名的 TXT 文件，确认同名写入被拒绝，再回读原始文本。

```bash
adb shell am instrument -w -e folderTest Suyori11 dev.suyori.test/androidx.test.runner.AndroidJUnitRunner
```

### Android 版本检测与发布约定

构建 10 起显示名为 Suyori。Android applicationId 和 iOS Bundle ID 使用 dev.suyori，独立安装，不导入旧应用数据。Android 内部 Kotlin 命名空间和 JNI 桥仍为 dev.mobileagent，iOS 工程名仍为 MobileAgent。仓库改名后直接使用 [RenardYu/Suyori](https://github.com/RenardYu/Suyori)，不依赖旧地址跳转。

- [Updates.kt](../apps/android/app/src/main/java/dev/mobileagent/Updates.kt) 匿名 GET [最近 30 条发布](https://api.github.com/repos/RenardYu/Suyori/releases?per_page=30)。[GitHub 的 latest 接口](https://docs.github.com/en/rest/releases/releases#get-the-latest-release)不包含预发布。过滤草稿、无安装包或与标签不匹配的版本，按最大正整数构建号判断是否更新。
- 标签使用 `vX.Y.Z-preview.N` 或 `vX.Y.Z`，安装包使用 `suyori-X.Y.Z-N-android-debug.apk`，忽略旧版 Mobile Agent 安装包。N 必须与 APK 的 versionCode 相同，持续递增。发布前用 aapt 和 apksigner 核验包名、构建号和与上版证书的一致性。检测依赖文件名，安装由系统验证签名。
- 版本请求不携带模型凭据或会话内容，禁用重定向，响应上限 1 MiB。仅缓存检查时间、标签、构建号与失败标志。手动检查不受 24 小时限制。跳转目标只从固定仓库和已校验的标签构造，不执行静默下载或安装。

## 应用图标

[方形原稿](brand/suyori.png)为 2048 像素的 sRGB PNG。替换原稿后在 macOS 运行 `./scripts/app-icons.sh` 刷新两端资源。保留白底和完整画面，不预先绘制圆角。iOS 使用无透明通道的 1024 像素 AppIcon，侧栏使用独立的小图。Android 在 108 dp 自适应图层中居中放置约 72 dp 的方形图像，由桌面应用遮罩。Android 侧栏和 README 共用同一张 512 像素资源。

## 核心

有本机 Rust 和 C 工具链时可执行 `./scripts/check.sh core`。C 编译器用于构建 SQLite。所有 Rust 构建使用锁文件。项目内工具目录 `.tools/` 与构建产物均忽略，不应随提交归档。

### 模拟器中文输入排查

在 iOS 27.2 模拟器上，拼音输入 `nihao` 后按空格可以得到「你好」。按住 Option 依次输入 `H`、`A`、`L`、`=` 可复现 `˙å¬≠`。如果候选条已经出现这串符号，先松开左右 Option，重新聚焦输入框，再用拼音选词。可用屏幕键盘对照。此时文字仍在输入阶段，排查不需要发送消息或读取凭据。输入框应保留用户有意输入的特殊符号。
