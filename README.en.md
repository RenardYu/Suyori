<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="96" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

[简体中文](README.md) · **English**

**Suyori is a local-first AI assistant for Android and iPhone.** Ask a question, summarize notes and save the result to your phone, all in the same conversation.

Suyori connects directly to the model you choose. Conversations, attachment copies and file operations stay on your device. No desktop companion or self-hosted server is required.

## Latest download · 0.1.0 preview · Build 18

- **[Download Android APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.18/suyori-0.1.0-18-android-debug.apk)** · Android 8.0+, pinned debug signature
- **[Download iPhone IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.18/suyori-0.1.0-18-ios-unsigned.ipa)** · iOS 17+, sign before installing

**[All versions, including the latest](docs/downloads.md)**

## What you can do

Tap **选择模型** (choose model) and enter your OpenAI or DeepSeek API key to get started.

- **Chat** · Ask a question and follow up in the same conversation. No folder access is required.
- **Ask about a file** · Tap **+** → **添加文件** (attach files), choose meeting notes and send them with “List action items by owner and deadline.”
- **Find and organize files like Codex** · Ask “Where are the songs I downloaded in QQ Music?” or “Sort the PDFs in Download by month.” Suyori searches, lists folders and reads text on its own, then answers with relative paths. On Android, turn on **所有文件访问权限** (all-files access) in the approval sheet to cover the whole phone storage. On iOS it works inside the workspace and folders you pick.
- **Manage files** · Ask “Save those action items as tasks.txt.” The file goes into the default workspace on your phone. Tap **+** → **工作区** (workspace) to browse files or choose a folder for this conversation.
- **Find photos** · Ask “Show me today’s photos.” Preview and select them in the conversation. Deletion requires separate confirmation.

<p>
  <img src="docs/screenshots/android-attachment.png" alt="Message with an attachment" width="23%">
  <img src="docs/screenshots/android-folder.png" alt="Local folder" width="23%">
  <img src="docs/screenshots/ios-models.png" alt="Model selection" width="23%">
  <img src="docs/screenshots/ios-access.png" alt="Approval settings" width="23%">
</p>

Sending a message shares its contents and attachments with the selected model. API charges may apply. Attaching a file does not grant access to its folder. Suyori always asks for approval above the composer before deleting or overwriting a file. Whether searching, reading, creating and moving run automatically depends on the approval mode.

[Files and approvals](docs/contracts.md#附件与操作权限) · [Development](docs/development.md) · [Architecture](docs/architecture.md) · [Apache-2.0](LICENSE)
