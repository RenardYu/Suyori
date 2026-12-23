<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="132" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

**简体中文** · [English](README.en.md)　|　[手机试装](#手机试装) · [快速上手](#快速上手) · [开发文档](#开发文档)

Suyori 是手机上的个人助手。Android 和 iOS 都能在同一对话中回答问题、浏览授权目录、读取文本和新建文件。两端共用在手机上运行的 Rust 核心，无需电脑常驻。

在 Android 上问「最近一周新增了多少张图片？」并授权访问相册，Suyori 就会在本机统计。接着问「那昨天呢？」就能在同一个对话里看到结果。

**0.1.0 · 构建 11 · 开发预览版**　iOS 17+ · Android 8.0+ · [Apache-2.0](LICENSE)

<p>
  <img src="docs/screenshots/ios-work.png" alt="iPhone 工作页" width="23%">
  <img src="docs/screenshots/android-folder.png" alt="Android 授权目录" width="23%">
  <img src="docs/screenshots/android-preview.png" alt="Android 文本预览" width="23%">
  <img src="docs/screenshots/android-choices.png" alt="Android 模拟追问" width="23%">
</p>

## 手机试装

### Android

下载 **[Suyori 0.1.0 · 构建 11 APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-android-debug.apk)**，或查看[发布说明及校验和](https://github.com/RenardYu/Suyori/releases/tag/v0.1.0-preview.11)。从 GitHub 发布页安装过构建 10 的用户可直接覆盖更新。预览版为调试签名，请只在受信任设备上使用。

Suyori 使用独立的应用标识 `dev.suyori`。首次安装可与旧版 Mobile Agent 并存，需重新配置模型和授权。不会导入旧版会话、密钥或相册权限。如需保留旧记录，请在卸载旧应用前先分享留存。

<details>
<summary>也可以从 GitHub Actions 下载某次提交的构建</summary>

1. 登录 GitHub，打开 [Suyori 构建记录](https://github.com/RenardYu/Suyori/actions/workflows/ci.yml)，选择 `main` 上 **android** 任务成功的一次运行。
2. 在运行摘要底部的 **Artifacts** 下载 `android-debug`，解压后打开 **`app-debug.apk`**。同目录的 `SHA256SUMS` 可用于校验。另一个包 `android-development` 供开发和自动化测试使用。

</details>

支持搭载 Android 8.0 及以上版本的 `arm64-v8a` 和 `x86_64` 设备。不同构建环境或不同次 CI 运行的签名可能不同，导致无法覆盖安装。卸载会丢失本机记录，更新前请先分享留存重要内容。若构建产物已过期，可[自行构建](#默认用-docker-构建)。参见 [GitHub 构建产物下载说明](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/download-workflow-artifacts)。

### iPhone

发布页提供 **[未签名 iOS 真机 IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-ios-unsigned.ipa)**（需用自己的 Apple 开发证书及配置描述文件重新签名，**不能直接安装**），以及 **[Apple Silicon 模拟器包](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-ios-simulator-arm64.zip)**（解压后执行 `xcrun simctl install booted MobileAgent.app`，不能安装到 iPhone）。尚无 TestFlight 或 App Store 分发。也可从 Xcode 工程自行构建：使用 Mac 安装 Xcode 和 Rust，在项目根目录运行 `rustup target add aarch64-apple-ios`。打开 [MobileAgent.xcodeproj](apps/ios/MobileAgent.xcodeproj)，选择 MobileAgent 应用目标，在 **Signing & Capabilities** 选择自己的 Team，按需修改 Bundle Identifier。连接 iPhone，选择该设备并运行。模拟器与工具链配置见[开发说明](docs/development.md)。

## 检查更新

Android 构建 10 起，打开侧栏，点 **Suyori** 下方的版本号即可手动检查或打开 [GitHub 发布页](https://github.com/RenardYu/Suyori/releases)。标准权限下打开侧栏每 24 小时最多自动检查一次，发现新版时显示构建号。仅本机模式暂停检查，仍可手动在浏览器打开发布页。iOS 版本号链接仅用于查看发布说明。

以后更新 Suyori 时，下载包名和签名一致、构建号更高的 APK，打开后选择「更新」即可保留数据。若系统提示签名冲突，请保留原应用并核对安装包来源。卸载会清除本机记录。安装条件见 [Android 更新规则](https://developer.android.com/google/play/app-updates)。

## 工作对话

「工作」和「聊天」都会逐步显示回复。「工作」还能调用手机工具。回答结束后可以直接继续输入。遇到需要你决定的问题，选择一项即可在原会话继续，最后一项「自己输入」可以补充自己的答案。关闭菜单不会自动选择。清单直接显示在正文里，旧版草稿仍可查看或处理。

## 快速上手

### 让 Agent 操作文件

1. 点「＋」打开本机文件，在系统文件管理器中选择文件夹。进入子目录就会切换当前目录，点文件名可在本机预览小文本。点「断开」清除选择，重启后需重选。
2. 配置模型，在「工作」中输入「看看这个目录里有哪些文件」。核对目录和服务商后点「允许一次」。模型最多收到当前目录的前 100 项可见名称和类型。
3. 继续问「读一下笔记.txt，帮我总结」，允许后才会发送正文。支持 32 KiB 以内的 UTF-8 文本。选择系统提供的云盘时，文件提供方可能自行联网。
4. 输入「把摘要新建为 摘要.txt」。核对目录、名称和完整内容后点「确认新建」。应用只新建 TXT，回读后显示结果，不覆盖或删除文件。

每轮工作最多调用模型 4 次，可能分别计费。进度行显示操作结果，文件内容与工具参数不会作为原始回执加入后续会话。模型回复可能引用已授权的内容。详见[执行流程与权限](docs/architecture.md)。

Android 还可以直接问「最近一周有多少张图片」，再问「那昨天呢？」。按系统媒体库加入时间在本机汇总，最近一周含今天共 7 个自然日，部分授权会标明范围。相册统计不读图片和文件名，不支持批量删图。查询电量、可用空间或打开系统设置时，会先说明操作并请求确认。

### 配置模型

点输入栏的模型名或侧栏「模型配置」，选择服务后点「添加」。粘贴自己的 API Key，使用预设或点「获取可用模型」搜索，再点「保存并使用」。点服务名可切换服务，点管理按钮可更换模型，密钥框留空会沿用已保存的密钥。

| 服务 | 当前支持 | 预设模型 |
| --- | --- | --- |
| ChatGPT | 使用 [OpenAI API Key](https://platform.openai.com/api-keys)，[API 和 ChatGPT 订阅分开计费](https://help.openai.com/en/articles/9039756-managing-billing-for-chatgpt-and-the-api-platform) | [gpt-5.4-mini](https://developers.openai.com/api/docs/models/gpt-5.4-mini) |
| DeepSeek | 使用 [DeepSeek API Key](https://platform.deepseek.com/api_keys) | [deepseek-flash](https://api-docs.deepseek.com/) |
| WorkBuddy | 预留入口，等待[第三方应用和 OAuth 授权接入](https://open.workbuddy.cn/docs/openapi)，目前不收集凭据 | 暂未启用 |

获取模型只查询服务商目录，不发送任务。列表中的模型可能不支持工具调用，账号也可能需要额外额度。取消编辑或查询失败会保留原配置。发送请求可能产生 API 费用。

### 接着聊，或另开话题

- 在「聊天」发送第一条消息后，直接在下方追问。切到「工作」再回来仍是原会话。重启后可从侧栏点开首问标题继续，右上角「新建」另开话题。
- 每次追问最多带上本会话最近 **12 轮完整问答**，历史正文合计不超过 **128 KiB**，可能增加 API 费用。失败、取消和未完成的回复不参与后续请求。工作追问也会带上本会话内的联网记录，包括本次要修改的待审稿。
- 同一服务内可以换模型继续聊。换服务商请新建聊天。旧版单轮记录分别保留，首次续聊请选择原模型。
- 一次只处理一个请求。中断后可查看已保存的操作进度，不能从服务端断点续传。应用不会自动重发请求。

更多界面见 [iOS 模型配置](docs/screenshots/ios-models.png) 和 [Android 模型配置](docs/screenshots/android-models.png)。

## 权限和数据

| 选项 | 行为 |
| --- | --- |
| 标准权限 | 点击发送授权本轮模型请求。文件操作逐次确认。 |
| 仅本机 | 暂停模型请求，仍可浏览所选目录。 |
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

| 平台 | 构建 11 的验证范围 |
| --- | --- |
| Rust | Docker 中通过格式检查、Clippy、26 项流程测试和 5 项迁移测试 |
| iOS | Xcode 27.3、iOS 27.2 模拟器通过 13 项单元测试和 3 项界面测试 |
| Android | Docker 构建 APK、AAB 和测试包并通过 Lint，API 35 模拟器通过 20 项设备测试 |

Android 模拟器从构建 10 同签名升级后保留历史。系统文件选择器授权测试目录后，实际验证了列目录、中文预览、创建 TXT、回读与同名保护。追问截图和流式回复测试使用模拟数据。iOS 验证了文件入口、授权拒绝、追问和输出节奏。iOS 外部目录读写、真机、真实模型和正式签名尚待验证。

## 开发文档

- [架构与路线](docs/architecture.md) · [运行时协议](docs/contracts.md) · [原生调试](docs/development.md)
- [Rust 核心](crates/agent-core/src) · [iOS](apps/ios/MobileAgent) · [Android](apps/android/app/src/main/java/dev/mobileagent) · [回归测试](crates/agent-core/tests/flow.rs)

支持双端文件操作及上述 Android 原生工具。后续计划支持系统分享传入内容、对比修改、逐项确认写入日历并回读结果。通用跨应用控制、后台自主操作、端侧大模型、Skills 和 MCP 尚未实现。
