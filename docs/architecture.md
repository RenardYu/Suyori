# 手机上的任务工作区

**SwiftUI 和 Compose 负责交互，Rust 在手机进程内负责消息和任务。** 对话回复按节奏显示，文件访问由系统和用户授权。手机不需要常驻电脑、远程桌面或自建中转服务。

## 统一对话与本机 Agent 模式（构建 14）

**一个会话可以多次追问，一次发送最多执行 16 步工具调用。** 模型像编码 Agent 一样自己查找、列目录、读文件，再按要求整理，回执逐步交回模型。 侧栏按首问分组，模型与工具之间的往返不产生额外任务。普通回答直接结束。必要追问显示选项，用户可以自己输入。工具能做什么由手机上的执行器决定。系统权限与模型调用授权分开检查。

```mermaid
sequenceDiagram
    actor U as 用户
    participant A as 手机工作区
    participant R as Rust / SQLite
    participant M as 已选模型
    participant S as 手机系统
    U->>A: 发送目标或追问
    alt Android 本机图片计数
        A->>S: 按需发起系统照片授权
        S-->>A: 异步返回全部、部分或拒绝
        A->>S: 授权后后台同步查询 MediaStore 入库时间
        S-->>A: 返回游标，原生按天汇总
        A->>R: JNI 同步 photo_count
        R-->>A: 事务提交后 ACK，原会话显示结果
    else 已配置模型的请求
        A->>R: JNI 或 C 同步 start，带会话 ID 和一次授权
        R-->>A: 提交后返回本轮 ID、历史及工具定义
        opt 用户主动添加附件
            A->>S: 原生端在私有目录写入本轮副本
            S-->>A: 写入后返回，内容加入最后一条用户消息
        end
        loop 最多 17 次推理、16 次工具调用
            A->>M: 异步 HTTPS POST，首次目标或附工具回执
            M-->>A: SSE 分片或完整 JSON
            A->>R: 同步解析工作流分片，终帧校验工具
            R-->>A: 正文增量或已验证提案
            alt 相册查找提案
                opt 未开启完全访问权限
                    A->>U: 请求查找指定范围
                    U-->>A: 允许查找或拒绝
                end
                opt 获批且已取得系统访问权
                    A->>S: 后台查询相册
                    S-->>A: 返回可访问条目，仅在手机显示
                    A->>U: 展示照片缩略图，默认不勾选
                    opt 用户选择并确认删除
                        U->>A: 确认指定条目
                        A->>S: 复核快照，照片另发系统确认请求
                        S-->>A: 系统操作结果，照片异步回调
                        A->>S: 按所选标识回读核验
                        S-->>A: 当前可见状态
                    end
                end
                A->>R: 同步 search_result，仅提交汇总
                R-->>A: SQLite 提交后 ACK，结束本轮
            else 文件或设备工具提案
                A->>A: 校验白名单、相对路径、调用 ID 和次数
                A->>A: 固定范围根目录，检查批准模式和系统权限
                opt 需要批准，含所有删除和覆盖
                    A->>U: 在输入框上方展示路径、操作和后果，缺权限时附「去开启」
                    U-->>A: 确认具体动作或拒绝
                end
                opt 允许
                    A->>S: 需要时申请权限，再调用系统 API
                    S-->>A: 文件内容、数值、写入回读或失败
                end
                A->>R: 同步记录一行进度
                R-->>A: SQLite 提交后 ACK
                A->>M: 回执交回模型，进入下一次推理
            else 文本或必要追问
                A->>R: JNI 同步 complete，结束循环
                R-->>A: 事务提交后 ACK，回答或问题及选项
            end
        end
    end
```

设置页只报告已请求打开。Android 没有返回用户是否修改设置的回执。电量、空间、相册直接计数与系统设置目前限于 Android。两端均支持[本机查找与删除确认](contracts.md#查找与删除构建-13)。模拟器与真实服务的验证范围分别记录，不能用模拟模型结果推断真机权限或服务兼容性。

### 文件与输出节奏

Android 的所选目录使用 [Storage Access Framework](https://developer.android.com/training/data-storage/shared/documents-files)，手机存储使用用户在系统设置中开启的[所有文件访问权限](https://developer.android.com/training/data-storage/manage-all-files)，未开启时只读查询媒体库。iOS 使用[系统目录选择器和文件协调](https://developer.apple.com/documentation/uikit/providing-access-to-directories)，不能读取其他应用的私有文件。未指定目录时使用应用私有的默认工作区，与数据库和附件隔离。模型只提供范围和相对路径，宿主固定根目录、逐段拒绝符号链接。应用不持久化目录授权，只在模型调用查找时按预算遍历。系统文件提供器可能连接云盘。[操作权限](contracts.md#附件与操作权限)决定何时可自动列目录、读文本或新建 TXT。删除和覆盖始终要逐次核对快照。所选目录内通过 [DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract) 请求提供方直接移动或重命名，iOS 使用 [NSFileCoordinator](https://developer.apple.com/documentation/foundation/nsfilecoordinator) 协调源和目标。文件写入和 SQLite 记录无法原子提交，异常中断后应核对目录。

两端以约 32 毫秒为刷新间隔，小批量显示正文，积压时加快。终帧后最多按 26 个刷新周期消化余量，实际时间受设备负载影响。仅正文进入缓冲。工具参数、推理和凭据不显示。已执行的操作保留简短状态，历史消息直接展示。应用直连所选模型，不依赖自建服务器。

### 参考实现与取舍

- [Codex 的执行循环](https://openai.com/index/unrolling-the-codex-agent-loop/)、[App Server 协议](https://github.com/openai/codex/blob/main/codex-rs/app-server/README.md)及[工具路由](https://github.com/openai/codex/blob/main/codex-rs/core/src/tools/router.rs)分别用于对照模型与工具交替、会话与轮次分离、工具分派。手机端复用项目已有 JNI 和 SQLite，不运行桌面 Codex 进程。
- [Open-AutoGLM 的执行器](https://github.com/zai-org/Open-AutoGLM/blob/main/phone_agent/agent.py)和 [Mobilerun](https://github.com/droidrun/mobilerun)提供受限步数和设备适配的参考。当前使用 [Android 照片授权](https://developer.android.com/about/versions/14/changes/partial-photo-video-access)与[系统设置 Intent](https://developer.android.com/reference/android/provider/Settings)，不需要 ADB、截屏、无障碍服务或后台常驻。没有通用跨应用点击能力。扩展前需核对[无障碍服务的分发限制](https://support.google.com/googleplay/android-developer/answer/10964491)。
- [OpenAI 函数调用](https://developers.openai.com/api/docs/guides/function-calling/)与 [DeepSeek 工具调用](https://api-docs.deepseek.com/guides/tool_calls/)使用不同回执格式。操作提案由 [DeviceAgent.kt](../apps/android/app/src/main/java/dev/mobileagent/DeviceAgent.kt) 校验，计数由 [PhotoCount.kt](../apps/android/app/src/main/java/dev/mobileagent/PhotoCount.kt) 执行。

## v1 基础调用路径

实线是进程内同步调用或用户动作，虚线是异步网络与回调。原生层在后台队列调用核心，界面等待结果。

```mermaid
flowchart LR
  U[用户输入目标] --> N[SwiftUI / Compose]
  N --> G{用户操作}
  G -->|点击发送 · 同步 JSON v1 · C / JNI| R[Rust 消息与任务引擎]
  G -->|本机浏览| B[默认工作区或系统授权目录]
  R -->|会话追问 · 按会话和服务商同步读取| D[(SQLite)]
  D -->|最近完整问答 · 同步返回| R
  R -->|选择协议并生成请求体| H[原生网络层]
  H -. HTTPS POST .-> P[OpenAI 或 DeepSeek]
  N -. 用户主动获取 · 异步 HTTPS GET /models .-> P
  P -. 目录响应 · 选择后手动保存 .-> N
  P -. SSE 或完整 JSON .-> H
  H -->|同步 event 或 complete · 任务 ID| R
  R -->|SQLite 提交后 ACK · 预览或终态| N
  R -->|聊天 · 完整文本| T[本机记录]
  R -->|模型提案| V[工具参数校验]
  V -->|核对参数与当前工作区| A{批准策略}
  A -->|拒绝| C[已取消]
  A -->|自动批准或用户确认| W[原生工具]
  W -->|回执及事务提交后 ACK| F[操作记录]
  F -->|用户主动点击| S[系统分享面板]
  classDef gate fill:#fff0cd,stroke:#bc7a23,color:#442a0b
  classDef done fill:#ddf5ef,stroke:#207f6f,color:#17423e
  class A gate
  class F done
```

## 模块边界

- 界面按首页、侧栏、对话正文、输入栏、权限、模型配置拆分。Workspace 维护展示状态，向 Engine 提交命令。切换页面无需更换协议或迁移数据库。
- Engine 封装 C 或 JNI。Transport 负责 HTTPS、超时、SSE 切帧与响应大小限制。凭据只留在原生层，原始错误和推理内容不进数据库。
- Rust 的 `crates/agent-core/src/` 按职责分为四层：`runtime/`（`bridge.rs`、`commands.rs`、`messages.rs` 负责 C/JNI 桥、JSON v1 命令分发与事务）、`harness/`（`context.rs` 上下文分层压缩与话题防串味、`prompt.rs` 前缀缓存友好提示词、`guard.rs` 步数与连续报错熔断、`session.rs` 统一 Agent 状态机、`telemetry.rs` 脱敏诊断报告、`tools/` 工具 Schema/校验/回执裁剪）、`protocol/`（`provider.rs` 与 `stream.rs` 负责 OpenAI/DeepSeek 协议与 SSE 解码）、`storage/`（`migrations.rs`、`conversations.rs`、`diagnostics.rs` 负责 SQLite 迁移、会话与诊断事件持久化）。
- 增加模型时核对服务端点、目录过滤、请求与终帧样例。增加工具时另行定义参数校验、权限、确认内容、幂等执行与回执。纯界面入口不能赋予工具执行权。

## 分工与取舍

| 位置 | 负责与依据 | 风险和替代 |
| --- | --- | --- |
| apps/ios 与 apps/android | SwiftUI、Compose 直接持有界面生命周期、网络、本机凭据和系统分享 | 两端有重复工作。若界面趋同再对比 KMP。iOS 后续用 App Intents、EventKit，Android 优先 Intent，逐项验证系统授权 |
| crates/agent-core | Rust 共用解析、策略、状态迁移和 SQLite 事务，保证审批语义一致 | 交叉编译有成本。先用一个 crate 分模块，在有独立调用者时再拆分。模型延迟单独测量 |
| 原生桥 | iOS 静态库配 C ABI，Android 动态库配 JNI，共用 UTF-8 JSON | 序列化有成本，接口增多或出现流式高频回调再比较 UniFFI。禁止跨边界持有数据库句柄和 UI 对象 |
| Provider | OpenAI Responses 或两家的 Chat Completions，按工具能力选择，原生端发起 HTTPS | 固定目的地避免密钥随重定向外发。每家一份本机配置，凭据由 Keychain 或 Keystore 保护。GPT-6 系列提前选择 Responses，其他模型的工具能力仍需逐一验证 |
| 本地工作区 | SQLite 将审批和成果绑定，同步提交后才显示成功 | 历史有隐私成本，设备沙箱内明文保存。多设备同步与长期记忆须另行设计；仅有偏好时用原生键值存储更轻 |

## 后续验收门槛

1. 在两端真机分别记录冷启动、首次打开工作区、连续 100 次本机文件操作的 p50/p95、峰值内存和包体积。区分桥接、SQLite、网络耗时，再决定是否缓存连接或改用类型化桥接。
2. 已支持单文件变更。下一条链路支持系统分享传入、展示差异和撤销。增加日历工具前验证拒绝授权、撤销权限及进程中断后的幂等性。系统分享面板弹出不能推断消息已送达。
3. 在现有调用次数限制外补充整轮耗时和费用预算。Skills 仅声明指令与工具需求，MCP 连接按来源授权，扩展不得下载执行任意原生代码。
4. GitHub Actions 先跑测试与未签名模拟器构建、Android 调试构建和 Lint。后续发布单独审批带签名的 APK/AAB、TestFlight、校验和、版本清单和变更说明。更新入口按平台分流，发布与签名不属于普通 CI。
