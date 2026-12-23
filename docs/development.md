# 原生调试与构建边界

日常测试和 Android 打包使用 [Docker 入口](../README.md#默认用-docker-构建)。构建上下文只包含共享核心、构建脚本、Android 源码和构建清单。宿主机的工作区数据库、调试密钥、SDK、Gradle 缓存及 iOS 工程均不参与镜像构建。SDK 许可由 BuildKit 临时挂载。

## iOS

Xcode 编译 SwiftUI，Rust 静态库需匹配目标 Apple SDK 与 CPU 架构。保留 macOS 原生构建阶段以复用本地 SDK、模拟器和签名环境。Rust 版本由 [rust-toolchain.toml](../rust-toolchain.toml) 固定。交叉目标按需启用。

```bash
rustup target add aarch64-apple-ios aarch64-apple-ios-sim
./scripts/check.sh ios
```

界面测试会创建离线样例、操作权限和测试配置，建议用独立模拟器。测试使用随机临时凭据。iOS 通过注入模拟网络响应验证发送次数和清单审阅，Android 使用临时数据库和 JNI 验证消息请求。流式回放使用本地构造的帧，不访问真实服务。

Intel 模拟器使用 x86_64-apple-ios。测试脚本优先使用已启动的 iPhone 模拟器，可用 IOS_SIMULATOR_ID 指定测试设备。若 Xcode 已有运行时但设备显示 unavailable，可用 `xcrun simctl runtime list` 检查镜像，必要时执行 `xcrun simctl runtime scan-and-mount` 重新挂载。

## Android

[Android 工程](../apps/android) 使用 JDK 21、Gradle Wrapper、SDK 35、Build Tools 35.0.0、NDK 27.2.12479018。Android Studio 与原生命令行共用 Gradle 构建阶段。设备测试使用独立的临时数据库，建议只连接测试设备。

```bash
rustup target add aarch64-linux-android x86_64-linux-android
./scripts/check.sh android
./scripts/check.sh android-test
```

本地 SDK 由 ANDROID_HOME 指定。调试产物在 `apps/android/app/build/outputs/` 下。Gradle 预构建阶段生成两种 ABI 的 JNI 动态库，并按 [Android 内存页兼容指南](https://developer.android.com/guide/practices/page-sizes) 设置 16 KiB 对齐。

## 核心

有本机 Rust 和 C 工具链时可执行 `./scripts/check.sh core`。C 编译器用于构建 SQLite。所有 Rust 构建使用锁文件。项目内工具目录 `.tools/` 与构建产物均忽略，不应随提交归档。

### 模拟器中文输入排查

在 iOS 27.2 模拟器上，拼音输入 `nihao` 后按空格可以得到「你好」。按住 Option 依次输入 `H`、`A`、`L`、`=` 可复现 `˙å¬≠`。如果候选条已经出现这串符号，先松开左右 Option，重新聚焦输入框，再用拼音选词。可用屏幕键盘对照。此时文字仍在输入阶段，排查不需要发送消息或读取凭据。输入框应保留用户有意输入的特殊符号。
