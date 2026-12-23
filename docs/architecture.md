# 手机上的任务工作区

**SwiftUI 和 Compose 负责交互，Rust 在手机进程内负责消息和任务。** 普通问答只产生文本，工作清单经过审阅才成为成果。手机不需要常驻电脑、远程桌面或自建中转服务。

## v1 调用路径

实线是进程内同步调用或用户动作，虚线是异步网络与回调。原生层在后台队列调用核心，界面等待结果。这里描述工程实现，实测范围见 README。

```mermaid
flowchart LR
  U[用户输入目标] --> N[SwiftUI / Compose]
  N -->|点击发送| G{仅本机或标准权限}
  G -->|离线清单或本次请求授权 · 同步 JSON v1 · C / JNI| R[Rust 消息与任务引擎]
  R -->|离线整理| V[工具参数校验]
  R -->|聊天追问 · 按会话和服务商同步读取| D[(SQLite)]
  D -->|最近完整问答 · 同步返回| R
  R -->|选择协议并生成请求体| H[原生网络层]
  H -. HTTPS POST .-> P[OpenAI 或 DeepSeek]
  N -. 用户主动获取 · 异步 HTTPS GET /models .-> P
  P -. 目录响应 · 选择后手动保存 .-> N
  P -. SSE 或完整 JSON .-> H
  H -->|同步 event 或 complete · 任务 ID| R
  R -->|SQLite 提交后 ACK · 预览或终态| N
  R -->|聊天 · 完整文本| T[本机记录]
  R -->|模型提案| V
  V -->|SQLite 提交草稿后返回| A{用户审阅}
  A -->|拒绝| C[已取消]
  A -->|确认当前任务 ID| W[保存清单]
  W -->|事务提交后 ACK| F[工作区成果]
  F -->|用户主动点击| S[系统分享面板]
  classDef gate fill:#fff0cd,stroke:#bc7a23,color:#442a0b
  classDef done fill:#ddf5ef,stroke:#207f6f,color:#17423e
  class A gate
  class F done
```

## 模块边界

- 界面按首页、侧栏、对话正文、输入栏、权限、模型配置拆分。Workspace 维护展示状态，向 Engine 提交命令。切换页面无需更换协议或迁移数据库。
- Engine 封装 C 或 JNI。Transport 负责 HTTPS、超时、SSE 切帧与响应大小限制。凭据只留在原生层，原始错误和推理内容不进数据库。
- Rust 的 lib.rs 负责命令分派与事务。messages.rs 决定授权要求和任务终态，conversations.rs 聚合侧栏记录、分页读取会话和选择上下文，provider.rs 负责协议、模型请求和结果校验，stream.rs 处理有序事件和预览，migrations.rs 管理数据库升级。
- 增加模型时核对服务端点、目录过滤、请求与终帧样例。增加工具时另行定义参数校验、权限、确认内容、幂等执行与回执。纯界面入口不能赋予工具执行权。

## 分工与取舍

| 位置 | 负责与依据 | 风险和替代 |
| --- | --- | --- |
| apps/ios 与 apps/android | SwiftUI、Compose 直接持有界面生命周期、网络、本机凭据和系统分享 | 两端有重复工作。若界面趋同再对比 KMP。iOS 后续用 App Intents、EventKit，Android 优先 Intent，逐项验证系统授权 |
| crates/agent-core | Rust 共用解析、策略、状态迁移和 SQLite 事务，保证审批语义一致 | 交叉编译有成本。先用一个 crate 分模块，在有独立调用者时再拆分。模型延迟单独测量 |
| 原生桥 | iOS 静态库配 C ABI，Android 动态库配 JNI，共用 UTF-8 JSON | 序列化有成本，接口增多或出现流式高频回调再比较 UniFFI。禁止跨边界持有数据库句柄和 UI 对象 |
| Provider | 离线整理、OpenAI Responses 或两家的 Chat Completions，按工具能力选择，原生端发起 HTTPS | 固定目的地避免密钥随重定向外发。每家一份本机配置，凭据由 Keychain 或 Keystore 保护。WorkBuddy 待授权，GPT-6 系列提前选择 Responses，其他模型的工具能力仍需逐一验证 |
| 本地工作区 | SQLite 将审批和成果绑定，同步提交后才显示成功 | 历史有隐私成本，设备沙箱内明文保存。多设备同步与长期记忆须另行设计；仅有偏好时用原生键值存储更轻 |

## 后续验收门槛

1. 在两端真机分别记录冷启动、首次打开工作区、连续 100 次离线任务的 p50/p95、峰值内存和包体积。区分桥接、SQLite、网络耗时，再决定是否缓存连接或改用类型化桥接。
2. 当前已支持把旧清单放回输入框生成新草稿。下一条链路支持系统分享传入、展示差异和撤销。增加日历工具前验证拒绝授权、撤销权限及进程中断后的幂等性。系统分享面板弹出不能推断消息已送达。
3. 再引入有步数、耗时和费用预算的多轮执行。Skills 仅声明指令与工具需求，MCP 连接按来源授权，扩展不得下载执行任意原生代码。
4. GitHub Actions 先跑测试与未签名模拟器构建、Android 调试构建和 Lint。后续发布单独审批带签名的 APK/AAB、TestFlight、校验和、版本清单和变更说明。更新入口按平台分流，发布与签名不属于普通 CI。
