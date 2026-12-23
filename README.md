<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="96" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

**简体中文** · [English](README.en.md)

Suyori 是 Android 和 iOS 上的个人助手。你可以在同一段对话里追问、查找文件、总结笔记和新建文本。

## 下载最新版 · 0.1.0 预览版 · 构建 11

- **[下载 Android APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-android-debug.apk)**　Android 8.0+，调试签名
- **[下载 iPhone IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.11/suyori-0.1.0-11-ios-unsigned.ipa)**　iOS 17+，安装前需自行签名

**[历史版本下载（含最新版）](docs/downloads.md)**

<p>
  <img src="docs/screenshots/ios-work.png" alt="iPhone 工作页" width="23%">
  <img src="docs/screenshots/android-folder.png" alt="Android 授权目录" width="23%">
  <img src="docs/screenshots/android-preview.png" alt="Android 文本预览" width="23%">
  <img src="docs/screenshots/android-choices.png" alt="Android 模拟追问" width="23%">
</p>

## 在手机上操作文件

1. 打开「模型配置」，填入 OpenAI 或 DeepSeek 的 API Key，选择支持工具调用的模型，点「保存并使用」。
2. 在「工作」里点「＋」→「选择文件夹」，通过系统文件管理器授权。点文件名可在本机预览文本。
3. 输入「总结一下笔记.txt」，再追问「把摘要保存为摘要.txt」。读取前点「允许一次」，核对新文件的内容后点「确认新建」。

Agent 只操作当前目录。每次授权后，模型最多收到 100 项名称和类型，或一份 32 KiB 以内的 UTF-8 文本。写入仅支持新建 TXT，不能覆盖、移动或删除文件。

对话以明文保存在本机。调用模型可能产生 API 费用。

[开发与构建](docs/development.md) · [架构](docs/architecture.md) · [运行时协议](docs/contracts.md) · [Apache-2.0](LICENSE)
