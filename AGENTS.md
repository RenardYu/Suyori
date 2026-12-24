# Mobile Agent 协作约定

- 先读 README 与 docs/contracts.md，修改前核对当前分支、上游与本地变更。按当次授权提交、推送和发布。
- 优先使用 Docker，能在容器里完成的构建与测试不要求宿主机另装工具链。核心用 `./scripts/docker.sh core`，Android 用 `./scripts/docker.sh android`。保留 macOS 上的 Xcode 构建与设备调试路径。
- 模型只提出操作。变更工具时同时核对参数校验、原生权限、确认内容、执行回执与重复请求。禁止把 API Key 写入任务库、测试夹具、构建上下文和日志。
- 改协议时同步检查 Rust、Swift、Kotlin 和 docs/contracts.md。数据库变更须考虑已有任务。修改 iOS 工程结构时同步 project.yml 和生成的 Xcode 工程。
- Android 签名固定且不可变更：所有可分发 APK 必须用固定调试签名（CI 秘密 `ANDROID_DEBUG_KEYSTORE_B64`，本机 `~/.config/suyori/debug.keystore`），证书指纹锁定在 `apps/android/signing-cert.sha256` 并由 `scripts/verify-apk-signature.sh` 在 CI 与发布时强制校验。禁止更换签名、删除校验或发布随机签名包，避免用户覆盖安装时出现签名冲突。
- 代码注释用简洁中文。报告验收结果时区分模拟数据、真实服务、模拟器和物理设备。
