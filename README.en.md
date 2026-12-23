<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="96" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

[简体中文](README.md) · **English**

Suyori is a personal assistant for Android and iOS. Ask follow-up questions, list files, summarize notes, and create text files in one conversation.

## Latest download · 0.1.0 preview · Build 11

- **[Download Android APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-android-debug.apk)** · Android 8.0+, debug-signed
- **[Download iPhone IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-ios-unsigned.ipa)** · iOS 17+, sign before installing

**[All versions, including the latest](docs/downloads.md)**

<p>
  <img src="docs/screenshots/ios-work.png" alt="iPhone work tab" width="23%">
  <img src="docs/screenshots/android-folder.png" alt="Android selected folder" width="23%">
  <img src="docs/screenshots/android-preview.png" alt="Android text preview" width="23%">
  <img src="docs/screenshots/android-choices.png" alt="Android simulated question" width="23%">
</p>

## Work with local files

1. Open **模型配置** (model settings), enter your OpenAI or DeepSeek API key, select a model that supports tools, and tap **保存并使用** (save and use).
2. In **工作** (Work), tap **+** → **选择文件夹** (choose folder). Select a folder in the system picker. Tap a file name to preview text locally.
3. Ask “Summarize notes.txt” and then “Save the summary as summary.txt”. Tap **允许一次** (allow once) to share the text, then review the new file and tap **确认新建** (confirm creation).

The agent works in the current folder only. Each approval shares up to 100 names and types or one UTF-8 text file up to 32 KiB with the model. The agent can create new TXT files. It cannot overwrite, move, or delete files.

Conversations are stored locally in plain text. Model requests may incur API charges.

[Development](docs/development.md) · [Architecture](docs/architecture.md) · [Runtime contracts](docs/contracts.md) · [Apache-2.0](LICENSE)
