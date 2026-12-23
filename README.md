# Mobile Agent

**简体中文** · [English](README.en.md)　|　[手机试装](#手机试装) · [快速上手](#快速上手) · [开发文档](#开发文档)

在手机上连续聊天，把想做的事整理成一张可以检查、修改和保存的清单。没有 API Key 时，也能离线整理待办。iOS 和 Android 使用原生界面，共享一套在手机进程内运行的 Rust 核心，无需电脑端服务。

**0.1.0 · 构建 8 · 开发预览版**　iOS 17+ · Android 8.0+ · [Apache-2.0](LICENSE)

<p>
  <img src="docs/screenshots/ios.png" alt="iPhone 工作页" width="23%">
  <img src="docs/screenshots/ios-drawer.png" alt="iPhone 侧栏和最近记录" width="23%">
  <img src="docs/screenshots/ios-access.png" alt="iPhone 权限管理" width="23%">
  <img src="docs/screenshots/android.png" alt="Android 清单审阅" width="23%">
</p>

## 手机试装

### Android

**[直接下载 Android APK](https://github.com/RenardYu/mobile-agent/releases/download/v0.1.0-preview.8/mobile-agent-0.1.0-8-android-debug.apk)** · [预发布页](https://github.com/RenardYu/mobile-agent/releases/tag/v0.1.0-preview.8) · [SHA-256 校验文件](https://github.com/RenardYu/mobile-agent/releases/download/v0.1.0-preview.8/SHA256SUMS)

在手机上下载并打开上面的 APK，即可试装构建 8。它是本地构建的调试版，首次进入「工作」即可离线试用。请选择受信任的设备，避免输入敏感内容。

<details>
<summary>也可以从 GitHub Actions 下载某次提交的构建</summary>

1. 登录 GitHub，打开 [Mobile Agent 构建记录](https://github.com/RenardYu/mobile-agent/actions/workflows/ci.yml)，选择 `main` 上 **android** 任务成功的一次运行。
2. 在运行摘要底部的 **Artifacts** 下载 `android-debug`，解压后打开 **`app-debug.apk`**。同目录的 `SHA256SUMS` 可用于校验。另一个包 `android-development` 供开发和自动化测试使用。

</details>

支持搭载 Android 8.0 及以上版本的 `arm64-v8a` 和 `x86_64` 设备。不同构建环境或不同次 CI 运行的签名可能不同，导致无法覆盖安装。卸载会丢失本机记录，更新前请先分享留存重要内容。若构建产物已过期，可[自行构建](#默认用-docker-构建)。参见 [GitHub 构建产物下载说明](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/download-workflow-artifacts)。

### iPhone

当前提供 Xcode 工程，尚无 TestFlight 或 App Store 下载。使用 Mac 安装 Xcode 和 Rust，在项目根目录运行 `rustup target add aarch64-apple-ios`。打开 [MobileAgent.xcodeproj](apps/ios/MobileAgent.xcodeproj)，选择 MobileAgent 应用目标，在 **Signing & Capabilities** 选择自己的 Team，按需修改 Bundle Identifier。连接 iPhone，选择该设备并运行。模拟器与工具链配置见[开发说明](docs/development.md)。

## 快速上手

### 离线整理一张清单

1. 在「工作」页点输入栏左下角的加号，选择「周末出行」，或输入 `出发前：订票、确认天气、带充电器`。
2. 点向上箭头，检查草稿后点「确认保存」或「取消任务」。退出再打开也可以继续审阅。
3. 从左上角菜单打开已保存的清单，点「分享」或「基于清单继续修改」。修改会生成新草稿，旧版仍在。

离线整理只按顿号、逗号、分号和换行拆分已有事项。想让模型补充步骤，可以配置云端模型，再输入「帮我规划两天的露营准备工作」。

### 配置模型

点输入栏的模型名或侧栏「模型配置」，选择服务后点「添加」。粘贴自己的 API Key，使用预设或点「获取可用模型」搜索，再点「保存并使用」。点服务名可切换服务，点管理按钮可更换模型，密钥框留空会沿用已保存的密钥。

| 服务 | 当前支持 | 预设模型 |
| --- | --- | --- |
| ChatGPT | 使用 [OpenAI API Key](https://platform.openai.com/api-keys)，[API 和 ChatGPT 订阅分开计费](https://help.openai.com/en/articles/9039756-managing-billing-for-chatgpt-and-the-api-platform) | [gpt-5.4-mini](https://developers.openai.com/api/docs/models/gpt-5.4-mini) |
| DeepSeek | 使用 [DeepSeek API Key](https://platform.deepseek.com/api_keys) | [deepseek-flash](https://api-docs.deepseek.com/) |
| WorkBuddy | 预留入口，等待[第三方应用和 OAuth 授权接入](https://open.workbuddy.cn/docs/openapi)，目前不收集凭据 | 暂未启用 |

获取模型只查询服务商目录，不发送任务。列表中的模型可能不支持清单工具，账号也可能需要额外额度。取消编辑或查询失败会保留原配置。发送请求可能产生 API 费用。

### 接着聊，或另开话题

- 在「聊天」发送第一条消息后，直接在下方追问。切到「工作」再回来仍是原会话。重启后可从侧栏点开首问标题继续，右上角「新建」另开话题。
- 每次追问最多带上本会话最近 **12 轮完整问答**，历史正文合计不超过 **128 KiB**，可能增加 API 费用。失败、取消和未完成的回复不参与后续请求。工作清单只使用本次目标和固定指令。
- 同一服务内可以换模型继续聊。换服务商请新建聊天。旧版单轮记录分别保留，首次续聊请选择原模型。
- 一次只处理一个请求或待审草稿。中断后可查看本地预览，不能从服务端断点续传。应用不会自动重发请求。

更多界面见 [iOS 清单审阅](docs/screenshots/ios-review.png)、[iOS 模型配置](docs/screenshots/ios-models.png) 和 [Android 模型配置](docs/screenshots/android-models.png)。

## 权限和数据

| 选项 | 行为 |
| --- | --- |
| 标准权限 | 点击发送即授权这一次请求。工作清单须另点「确认保存」。 |
| 仅本机 | 暂停联网聊天、云端规划和模型查询，仍可离线整理。 |
| 系统分享 | 由用户主动选择接收方。关闭分享入口只隐藏应用内的分享按钮。 |
| 最近记录 | 侧栏显示最近 30 个会话或工作任务，可搜索标题和最新一轮内容。清空历史会删除全部已结束记录，保留配置。 |

首次打开自动创建应用私有的 `agent.sqlite`。输入、回复和清单以明文保存在本机，取消任务仍保留输入。各会话和工作页的未发送文字分别保留到本次运行结束。切换模型共用同一个库，不跨设备同步。新版应用首次打开时自动迁移旧库，失败会回滚，遇到过新的库会停止写入。详见[迁移与恢复](docs/contracts.md#持久化与故障恢复)。

预览版供个人在受信任设备上使用自己的密钥。iOS 使用钥匙串，Android 使用 Keystore 保护的密钥加密保存。移除配置只删除本机凭据，不撤销服务端密钥。正式分发前需按 [OpenAI 密钥安全建议](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety)设计后端托管和授权。

## 默认用 Docker 构建

在仓库根目录执行。Rust、JDK、Gradle、Android SDK 与 NDK 都在容器中运行。首次构建需要联网，之后复用 BuildKit 缓存。

```bash
./scripts/docker.sh core       # 格式检查、Clippy 和 Rust 测试
./scripts/docker.sh android    # APK、AAB、Lint 和测试包编译
```

- 手机安装包位于 `target/docker/android/app-debug.apk`。Android 构建使用 `linux/amd64`，Apple Silicon 首次构建会较慢。
- Android 构建复用已接受的 SDK 许可。没有记录时交互终端会显示条款。无人值守构建可用 `ANDROID_LICENSE_FILE` 指向有效许可文件，或复用 `ANDROID_HOME` 下的记录。
- [CI](.github/workflows/ci.yml) 使用相同的容器入口。iOS 在 macOS 上运行 Xcode 测试。工程由 [project.yml](apps/ios/project.yml) 和 XcodeGen 2.44.1 生成，已随仓库提供。

## 本地验证

| 平台 | 构建 8 的验证范围 |
| --- | --- |
| Rust | Docker 中通过格式检查、Clippy、19 项流程测试和 5 项迁移测试 |
| iOS | Xcode 27.3、iOS 27.2 模拟器通过 11 项单元测试和 3 项界面测试，验证旧库升级及长会话定位 |
| Android | Docker 构建 APK、AAB 和测试包并通过 Lint，API 35 模拟器通过 10 项设备测试 |

流式回复与多轮上下文用模拟数据验证。此前在 iPhone 模拟器验证过真实 OpenAI 模型目录，构建 5 使用 gpt-6.2-sol 非流式 Responses 返回待审草稿。尚未完成真机验收、正式签名和商店分发。

## 开发文档

- [架构与路线](docs/architecture.md) · [运行时协议](docs/contracts.md) · [原生调试](docs/development.md)
- [Rust 核心](crates/agent-core/src) · [iOS](apps/ios/MobileAgent) · [Android](apps/android/app/src/main/java/dev/mobileagent) · [回归测试](crates/agent-core/tests/flow.rs)

首个工具是保存清单。后续计划支持系统分享传入内容、对比修改、逐项确认写入日历并回读结果。跨应用控制、后台自主操作、端侧大模型、Skills 和 MCP 尚未实现。
