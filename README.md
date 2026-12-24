<p align="center">
  <img src="apps/android/app/src/main/res/drawable-nodpi/suyori.png" width="96" alt="Suyori">
</p>
<h1 align="center">Suyori</h1>

**简体中文** · [English](README.en.md)

**Suyori 是一款本地优先的手机 AI 助手。** 在 Android 和 iPhone 上，你可以直接提问，也可以让它读笔记、整理资料，再把结果写回手机。整个过程都在同一个对话里。

Suyori 直接连接你选择的模型，无需电脑常驻或自建服务器。对话记录和附件副本保存在手机上，文件操作也在本机执行。

## 下载最新版 · 0.1.0 预览版 · 构建 19

- **[下载 Android APK](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.19/suyori-0.1.0-19-android-debug.apk)**　Android 8.0+，固定调试签名
- **[下载 iPhone IPA](https://github.com/RenardYu/Suyori/releases/download/v0.1.0-preview.19/suyori-0.1.0-19-ios-unsigned.ipa)**　iOS 17+，安装前需自行签名

**[历史版本下载（含最新版）](docs/downloads.md)**

## 用 Suyori 做什么

首次使用时点「选择模型」，填入 OpenAI 或 DeepSeek 的 API Key。

- **直接聊天**　问「这段话怎么写更清楚？」然后接着修改。普通问答无需授权文件夹。
- **带着文件提问**　点「＋」→「添加文件」，选中会议记录，输入「提取每个人的待办和截止日期」，一起发送。
- **像 Codex 一样找和整理文件**　直接说「我 QQ 音乐下载的歌在哪」或「把 Download 里的 PDF 按月份整理」。Suyori 会自己查找、列目录、读文本，再用相对路径告诉你结果。Android 在「操作权限」里开启「所有文件访问权限」后可覆盖整个手机存储，iOS 限于工作区和你选的文件夹。
- **管理手机文件**　直接说「把刚才的待办写成待办.txt」，文件会存到本机的默认工作区。点「＋」→「工作区」，可以查看文件，也能为这段对话另选文件夹。
- **查找照片**　说「找一下今天的照片」，在对话里预览和勾选。删除前还需确认。

<p>
  <img src="docs/screenshots/android-attachment.png" alt="附件与文字一起发送" width="23%">
  <img src="docs/screenshots/android-folder.png" alt="本机文件夹" width="23%">
  <img src="docs/screenshots/ios-models.png" alt="选择模型" width="23%">
  <img src="docs/screenshots/ios-access.png" alt="操作权限" width="23%">
</p>

发送时，消息和所附文件会交给所选模型，可能产生 API 费用。添加附件不会授予目录权限。删除和覆盖文件前，Suyori 总会在输入框上方显示具体操作，等你批准。查找、读取、新建和移动是否自动执行取决于「操作权限」。

[文件与权限](docs/contracts.md#附件与操作权限) · [开发与构建](docs/development.md) · [架构](docs/architecture.md) · [Apache-2.0](LICENSE)
