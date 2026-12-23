# Mobile Agent

[简体中文](README.md) · **English**　|　[Install on a phone](#install-on-a-phone) · [Quick start](#quick-start) · [Developer resources](#developer-resources)

Chat on your phone and turn a goal into a checklist you can review, edit, and save. You can organize an existing list offline without an API key. The native iOS and Android apps share a Rust core that runs on the phone. No desktop service is required.

**0.1.0 · Build 8 · Developer preview**　iOS 17+ · Android 8.0+ · [Apache-2.0](LICENSE)

<p>
  <img src="docs/screenshots/ios.png" alt="Work tab on iPhone" width="23%">
  <img src="docs/screenshots/ios-drawer.png" alt="Recent conversations on iPhone" width="23%">
  <img src="docs/screenshots/ios-access.png" alt="Permissions on iPhone" width="23%">
  <img src="docs/screenshots/android.png" alt="Checklist review on Android" width="23%">
</p>

## Install on a phone

### Android

**[Download the Android APK](https://github.com/RenardYu/mobile-agent/releases/download/v0.1.0-preview.8/mobile-agent-0.1.0-8-android-debug.apk)** · [Preview release](https://github.com/RenardYu/mobile-agent/releases/tag/v0.1.0-preview.8) · [SHA-256 checksums](https://github.com/RenardYu/mobile-agent/releases/download/v0.1.0-preview.8/SHA256SUMS)

Download and open the APK on your phone to try build 8. This is a locally built debug APK. Open Work (工作) to try it offline. Use a trusted device and avoid entering sensitive information.

<details>
<summary>Download a build for a specific commit from GitHub Actions</summary>

1. Sign in to GitHub and open [Mobile Agent workflow runs](https://github.com/RenardYu/mobile-agent/actions/workflows/ci.yml). Pick a run on `main` where the **android** job succeeded.
2. Under **Artifacts** at the bottom of the run summary, download `android-debug`. Extract the archive and open **`app-debug.apk`**. The archive includes `SHA256SUMS` for verification. The separate `android-development` artifact contains the test APK and app bundle.

</details>

The APK supports Android 8.0+ on `arm64-v8a` and `x86_64`. Different build environments or CI runs may use different keys, which can prevent an in-place update. Uninstalling removes local history. Share important content to a safe location first. If the artifact has expired, [build it locally](#build-with-docker). See [GitHub's artifact download guide](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/download-workflow-artifacts).

### iPhone

The preview is available as an Xcode project. There is no TestFlight or App Store download yet. On a Mac with Xcode and Rust, run `rustup target add aarch64-apple-ios` from the repository root. Open [MobileAgent.xcodeproj](apps/ios/MobileAgent.xcodeproj), select the MobileAgent app target, and choose your Team under **Signing & Capabilities**. Change the bundle identifier if needed. Connect your iPhone, select it as the run destination, and run the app. See [native development notes](docs/development.md) for simulator and toolchain setup.

## Quick start

The current interface is in Chinese. The labels below match the controls in the app.

### Make an offline checklist

1. In **Work** (工作), tap **+** and choose **Weekend trip** (周末出行), or type `Before leaving: book tickets, check the weather, pack a charger`.
2. Tap the up arrow and review the draft. Choose **Confirm save** (确认保存) or **Cancel task** (取消任务). You can close the app and resume the review later.
3. Open a saved checklist from the top-left menu. Choose **Share** (分享) or **Edit from checklist** (基于清单继续修改). Editing creates a new draft and keeps the original.

Offline mode splits existing items at commas, semicolons, Chinese list separators, or line breaks. For suggestions, configure a cloud model and try “Plan what I need for a two-day camping trip.”

### Configure a model

Tap the model name in the composer or **Model settings** (模型配置) in the sidebar. Tap **Add** (添加) next to a provider, paste your own API key, and use the default or choose **Fetch available models** (获取可用模型). Tap **Save and use** (保存并使用). Tap a provider name to switch providers. To change the model, use the management button and leave the key field blank to reuse the saved key.

| Provider | Access | Default model |
| --- | --- | --- |
| ChatGPT | [OpenAI API key](https://platform.openai.com/api-keys). [API billing is separate from ChatGPT subscriptions](https://help.openai.com/en/articles/9039756-managing-billing-for-chatgpt-and-the-api-platform). | [gpt-5.4-mini](https://developers.openai.com/api/docs/models/gpt-5.4-mini) |
| DeepSeek | [DeepSeek API key](https://platform.deepseek.com/api_keys) | [deepseek-flash](https://api-docs.deepseek.com/) |
| WorkBuddy | Reserved for [third-party app and OAuth integration](https://open.workbuddy.cn/docs/openapi). The app does not collect WorkBuddy credentials. | Unavailable |

Fetching the catalog does not send a task. Listed models may lack the tools required for checklists, and your account may need additional quota. Cancelling an edit or failing to load the catalog leaves your configuration intact. Model requests may incur API charges.

### Continue a conversation or start a new one

- Send your first message in **Chat** (聊天), then type your follow-up in the same conversation. Switching to Work and back preserves the thread. After a restart, open the first question in the sidebar to resume. Tap **New** (新建) in the top-right corner to start a separate topic.
- Each follow-up includes up to **12 completed exchanges** from that thread, capped at **128 KiB** of prior text. Longer context may cost more. Failed, cancelled, and incomplete replies are excluded. Checklist requests use only the current goal and fixed instructions.
- You can switch models within the same provider. Start a new conversation to change providers. Older single-turn chats remain separate and require the original model for the first follow-up.
- Only one request or draft review can be active at a time. After an interruption, you can read the local preview. The app cannot resume a server stream and never retries automatically.

More screenshots show [iOS checklist review](docs/screenshots/ios-review.png), [iOS model settings](docs/screenshots/ios-models.png), and [Android model settings](docs/screenshots/android-models.png).

## Permissions and data

| Control | Behavior |
| --- | --- |
| Standard (标准权限) | Tapping Send authorizes one request. Saving a checklist requires a separate confirmation. |
| Local only (仅本机) | Pauses online chat, cloud planning, and model queries. Offline lists still work. |
| System sharing (系统分享) | You choose the destination. Turning off the shortcut hides the in-app share buttons. |
| Recent history (最近记录) | The sidebar lists the latest 30 conversations or work tasks. Search covers titles and the latest exchange. Clearing history deletes all finished records and keeps the configuration. |

The first launch creates a private `agent.sqlite` database. Prompts, replies, and checklists are stored locally in plain text. Cancelling retains the prompt. Unsent text stays separate for each chat and the Work tab until the app exits. Models share the same database, with no cross-device sync. App updates apply bundled migrations on first open. Failed migrations roll back, and the app refuses to write to a newer schema. See [migration and recovery](docs/contracts.md#持久化与故障恢复).

Use a personal key on a trusted device. iOS stores it in Keychain. Android encrypts it with a key protected by Android Keystore. Removing a configuration deletes the local credential without revoking the provider's key. Before public distribution, plan server-side key management and authorization following [OpenAI's key safety guidance](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety).

## Build with Docker

Run these commands at the repository root. Rust, the JDK, Gradle, the Android SDK, and the NDK run in containers. The first build needs network access. Later builds reuse the BuildKit cache.

```bash
./scripts/docker.sh core       # Formatting, Clippy, and Rust tests
./scripts/docker.sh android    # APK, AAB, Lint, and test APK compilation
```

- Find the installable APK at `target/docker/android/app-debug.apk`. Android builds use `linux/amd64`, so the first build may take longer on Apple Silicon.
- Android builds reuse an accepted SDK license. An interactive terminal displays the terms if a record is missing. For unattended builds, set `ANDROID_LICENSE_FILE` to a valid license file or reuse the record under `ANDROID_HOME`.
- [CI](.github/workflows/ci.yml) uses the same container commands. iOS tests run in Xcode on macOS. The repository includes the Xcode project generated from [project.yml](apps/ios/project.yml) with XcodeGen 2.44.1.

## Local verification

| Platform | Build 8 coverage |
| --- | --- |
| Rust | Formatting, Clippy, 19 integration tests, and 5 migration tests passed in Docker. |
| iOS | 11 unit tests and 3 UI tests passed with Xcode 27.3 and an iOS 27.2 simulator. Database upgrades and scrolling to the latest turn were checked separately. |
| Android | Docker built the APK, AAB, and test APK and ran Lint. All 10 instrumentation tests passed on an API 35 emulator. |

Streaming and multi-turn tests used simulated responses. Earlier iPhone simulator checks queried the live OpenAI model catalog. Build 5 received a checklist draft from gpt-6.2-sol through a non-streaming Responses request. Physical-device validation, production signing, and store distribution are pending.

## Developer resources

- [Architecture and roadmap](docs/architecture.md) · [Runtime protocol](docs/contracts.md) · [Native development](docs/development.md) (Chinese)
- [Rust core](crates/agent-core/src) · [iOS](apps/ios/MobileAgent) · [Android](apps/android/app/src/main/java/dev/mobileagent) · [Regression tests](crates/agent-core/tests/flow.rs)

The first tool saves checklists. Planned work includes importing shared text, reviewing changes, approving calendar entries individually, and verifying saved events. Cross-app control, autonomous background actions, on-device language models, Skills, and MCP are not available yet.
