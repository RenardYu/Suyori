<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="132" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

**简体中文** · [English](README.en.md)　|　[手机试装](#手机试装) · [快速上手](#快速上手) · [开发文档](#开发文档)

Suyori 是手机上的个人助手。Android 和 iOS 都支持连续对话、修改和保存清单。两端共用在手机上运行的 Rust 核心，无需电脑常驻。

在 Android 上问「最近一周新增了多少张图片？」并授权访问相册，Suyori 就会在本机统计。接着问「那昨天呢？」就能在同一个对话里看到结果。

**0.1.0 · 构建 10 · 开发预览版**　iOS 17+ · Android 8.0+ · [Apache-2.0](LICENSE)

<p>
  <img src="docs/screenshots/ios.png" alt="iPhone 工作页" width="23%">
  <img src="docs/screenshots/ios-drawer.png" alt="iPhone 侧栏和最近记录" width="23%">
  <img src="docs/screenshots/ios-access.png" alt="iPhone 权限管理" width="23%">
  <img src="docs/screenshots/android-photos.png" alt="Android 模拟器上的相册统计与追问入口" width="23%">
</p>

## 手机试装

### Android

下载 **[Suyori 0.1.0 · 构建 10 APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.10/suyori-0.1.0-10-android-debug.apk)**，或查看[发布说明及校验和](https://github.com/RenardYu/Suyori/releases/tag/v0.1.0-preview.10)。预览版为调试签名，请只在受信任设备上使用。

Suyori 使用独立的应用标识 `dev.suyori`。首次安装可与旧版 Mobile Agent 并存，需重新配置模型和授权。不会导入旧版会话、密钥或相册权限。如需保留旧记录，请在卸载旧应用前先分享留存。

<details>
<summary>也可以从 GitHub Actions 下载某次提交的构建</summary>

1. 登录 GitHub，打开 [Suyori 构建记录](https://github.com/RenardYu/Suyori/actions/workflows/ci.yml)，选择 `main` 上 **android** 任务成功的一次运行。
2. 在运行摘要底部的 **Artifacts** 下载 `android-debug`，解压后打开 **`app-debug.apk`**。同目录的 `SHA256SUMS` 可用于校验。另一个包 `android-development` 供开发和自动化测试使用。

</details>

支持搭载 Android 8.0 及以上版本的 `arm64-v8a` 和 `x86_64` 设备。不同构建环境或不同次 CI 运行的签名可能不同，导致无法覆盖安装。卸载会丢失本机记录，更新前请先分享留存重要内容。若构建产物已过期，可[自行构建](#默认用-docker-构建)。参见 [GitHub 构建产物下载说明](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/download-workflow-artifacts)。

### iPhone

发布页提供 **[未签名 iOS 真机 IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.10/suyori-0.1.0-10-ios-unsigned.ipa)**（需用自己的 Apple 开发证书及配置描述文件重新签名，**不能直接安装**），以及 **[Apple Silicon 模拟器包](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.10/suyori-0.1.0-10-ios-simulator-arm64.zip)**（解压后执行 `xcrun simctl install booted MobileAgent.app`，不能安装到 iPhone）。尚无 TestFlight 或 App Store 分发。也可从 Xcode 工程自行构建：使用 Mac 安装 Xcode 和 Rust，在项目根目录运行 `rustup target add aarch64-apple-ios`。打开 [MobileAgent.xcodeproj](apps/ios/MobileAgent.xcodeproj)，选择 MobileAgent 应用目标，在 **Signing & Capabilities** 选择自己的 Team，按需修改 Bundle Identifier。连接 iPhone，选择该设备并运行。模拟器与工具链配置见[开发说明](docs/development.md)。

## 检查更新

Android 构建 10 起，打开侧栏，点 **Suyori** 下方的版本号即可手动检查或打开 [GitHub 发布页](https://github.com/RenardYu/Suyori/releases)。标准权限下打开侧栏每 24 小时最多自动检查一次，发现新版时显示构建号。仅本机模式暂停检查，仍可手动在浏览器打开发布页。iOS 版本号链接仅用于查看发布说明。

以后更新 Suyori 时，下载包名和签名一致、构建号更高的 APK，打开后选择「更新」即可保留数据。若系统提示签名冲突，请保留原应用并核对安装包来源。卸载会清除本机记录。安装条件见 [Android 更新规则](https://developer.android.com/google/play/app-updates)。

## 工作对话

「工作」支持在原对话里追问，输入修改意见就能替换待审稿。旧稿可回看，只有点「确认保存」才会保存清单。需要另开话题时点右上角「新建」。旧版任务不会按标题自动合并。

Android 配好模型后，默认用「标准权限」直接提问。普通问题可以直接回答。

- 发送「统计最近一周的图片数量」，再问「那昨天呢？」。按系统媒体库加入时间统计，最近一周含今天共 7 个自然日。只在本机读时间字段，不读照片内容或文件名。部分授权会标明范围。仅本机模式也可用。
- 发送「检查手机剩余空间」或「打开蓝牙设置」。模型提议的手机操作会展示具体内容，允许一次后才能把查询数值发给模型或请求打开系统页面。设置由用户修改。工作模式每次发送最多调用模型 4 次，可能产生多次费用。
- Android 设备工具使用完整响应，聊天保留流式回复。iOS 工作仍用于清单，尚无手机工具。详见[执行循环和权限边界](docs/architecture.md)。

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
- 每次追问最多带上本会话最近 **12 轮完整问答**，历史正文合计不超过 **128 KiB**，可能增加 API 费用。失败、取消和未完成的回复不参与后续请求。工作追问也会带上本会话内的联网记录，包括本次要修改的待审稿。
- 同一服务内可以换模型继续聊。换服务商请新建聊天。旧版单轮记录分别保留，首次续聊请选择原模型。
- 一次只处理一个请求或待审草稿。中断后可查看本地预览，不能从服务端断点续传。应用不会自动重发请求。

更多界面见 [iOS 清单审阅](docs/screenshots/ios-review.png)、[Android 清单审阅](docs/screenshots/android.png)、[iOS 模型配置](docs/screenshots/ios-models.png) 和 [Android 模型配置](docs/screenshots/android-models.png)。

## 权限和数据

| 选项 | 行为 |
| --- | --- |
| 标准权限 | 点击发送即授权本轮模型请求。工作清单须另点「确认保存」。 |
| 仅本机 | 暂停联网聊天、云端规划和模型查询，仍可离线整理。 |
| 系统分享 | 由用户主动选择接收方。关闭分享入口只隐藏应用内的分享按钮。 |
| 最近记录 | 侧栏显示最近 30 个会话或工作任务，可搜索标题和最新一轮内容。清空历史会删除全部已结束记录，保留配置。 |

首次打开自动创建应用私有的 `agent.sqlite`。输入、回复和清单以明文保存在本机，取消任务仍保留输入。各会话的未发送文字分别保留到本次运行结束。切换模型共用同一个库，不跨设备同步。覆盖更新 Suyori 后，首次打开会自动升级已有的 Suyori 数据库，失败会回滚，遇到过新的库会停止写入。详见[迁移与恢复](docs/contracts.md#持久化与故障恢复)。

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

| 平台 | 构建 10 的验证范围 |
| --- | --- |
| Rust | Docker 中通过格式检查、Clippy、22 项流程测试和 5 项迁移测试 |
| iOS | Xcode 27.3、iOS 27.2 模拟器验证应用标识和图标，11 项单元测试和 3 项界面测试通过 |
| Android | Docker 构建 APK、AAB 和测试包并通过 Lint，API 35 模拟器通过 17 项设备测试 |

Android 模拟器验证了独立安装、同签名重装保留待审稿、手动与自动访问 GitHub、忽略旧包和打开新仓库发布页。相册测试使用模拟器媒体库中的两张测试图片，连续查询两次后侧栏只显示一个会话。新版提示使用模拟发布数据验证，模型调用手机工具的流程使用模拟响应验证。尚未完成真机、云端工具调用和正式签名验收。

## 开发文档

- [架构与路线](docs/architecture.md) · [运行时协议](docs/contracts.md) · [原生调试](docs/development.md)
- [Rust 核心](crates/agent-core/src) · [iOS](apps/ios/MobileAgent) · [Android](apps/android/app/src/main/java/dev/mobileagent) · [回归测试](crates/agent-core/tests/flow.rs)

支持保存清单及上述 Android 原生工具。后续计划支持系统分享传入内容、对比修改、逐项确认写入日历并回读结果。通用跨应用控制、后台自主操作、端侧大模型、Skills 和 MCP 尚未实现。
