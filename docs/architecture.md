# 手机上的任务工作区

**SwiftUI 和 Compose 负责交互，Rust 在手机进程内负责消息和任务。** 普通问答只产生文本，工作清单经过审阅才成为成果。手机不需要常驻电脑、远程桌面或自建中转服务。

## Android 工作会话（构建 9）

**一个会话可以多次追问，一次发送也可以执行多步。** 侧栏按首问分组，模型与工具之间的往返不产生额外任务。普通回答直接显示，清单仍需用户确认保存。工具能做什么由手机上的执行器决定。系统权限与模型调用授权分开检查。

```mermaid
sequenceDiagram
    actor U as 用户
    participant A as Android 工作区
    participant R as Rust / SQLite
    participant M as 已选模型
    participant S as Android 系统
    U->>A: 发送目标或追问
    alt 明确的本机图片计数
        A->>S: 按需发起系统照片授权
        S-->>A: 异步返回全部、部分或拒绝
        A->>S: 授权后后台同步查询 MediaStore 入库时间
        S-->>A: 返回游标，原生按天汇总
        A->>R: JNI 同步 photo_count
        R-->>A: 事务提交后 ACK，原会话显示结果
    else 已配置模型的工作请求
        A->>R: JNI 同步 start，带会话 ID 和一次授权
        R-->>A: 提交后返回本轮 ID、历史及工具定义
        loop 最多 4 次推理
            A->>M: 异步 HTTPS POST，首次目标或附工具回执
            M-->>A: 完整 JSON
            alt 原生工具提案
                A->>A: 校验白名单、参数、调用 ID 和次数
                A->>U: 在原对话展示操作及回传范围
                U-->>A: 允许一次或拒绝
                opt 允许
                    A->>S: 需要时申请权限，再调用系统 API
                    S-->>A: 数值、启动请求结果或失败
                end
            else 文本或清单
                A->>R: JNI 同步 complete，结束循环
                R-->>A: 事务提交后 ACK，回答或待审清单
            end
        end
    end
```

设置页只报告已请求打开。Android 没有返回用户是否修改设置的回执。设备工具目前限于 Android。模拟器与真实服务的验证范围分别记录，不能用模拟模型结果推断真机权限或服务兼容性。

### 参考实现与取舍

- [Codex 的执行循环](https://openai.com/index/unrolling-the-codex-agent-loop/)、[App Server 协议](https://github.com/openai/codex/blob/main/codex-rs/app-server/README.md)及[工具路由](https://github.com/openai/codex/blob/main/codex-rs/core/src/tools/router.rs)分别用于对照模型与工具交替、会话与轮次分离、工具分派。手机端复用项目已有 JNI 和 SQLite，不运行桌面 Codex 进程。
- [Open-AutoGLM 的执行器](https://github.com/zai-org/Open-AutoGLM/blob/main/phone_agent/agent.py)和 [Mobilerun](https://github.com/droidrun/mobilerun)提供受限步数和设备适配的参考。当前使用 [Android 照片授权](https://developer.android.com/about/versions/14/changes/partial-photo-video-access)与[系统设置 Intent](https://developer.android.com/reference/android/provider/Settings)，不需要 ADB、截屏、无障碍服务或后台常驻。没有通用跨应用点击能力。扩展前需核对[无障碍服务的分发限制](https://support.google.com/googleplay/android-developer/answer/10964491)。
- [OpenAI 函数调用](https://developers.openai.com/api/docs/guides/function-calling/)与 [DeepSeek 工具调用](https://api-docs.deepseek.com/guides/tool_calls/)使用不同回执格式。操作提案由 [DeviceAgent.kt](../apps/android/app/src/main/java/dev/mobileagent/DeviceAgent.kt) 校验，计数由 [PhotoCount.kt](../apps/android/app/src/main/java/dev/mobileagent/PhotoCount.kt) 执行。

## v1 基础调用路径

实线是进程内同步调用或用户动作，虚线是异步网络与回调。原生层在后台队列调用核心，界面等待结果。这里描述工程实现，实测范围见 README。

```mermaid
flowchart LR
  U[用户输入目标] --> N[SwiftUI / Compose]
  N -->|点击发送| G{仅本机或标准权限}
  G -->|离线清单或本次请求授权 · 同步 JSON v1 · C / JNI| R[Rust 消息与任务引擎]
  R -->|离线整理| V[工具参数校验]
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
3. 在现有调用次数限制外补充整轮耗时和费用预算。Skills 仅声明指令与工具需求，MCP 连接按来源授权，扩展不得下载执行任意原生代码。
4. GitHub Actions 先跑测试与未签名模拟器构建、Android 调试构建和 Lint。后续发布单独审批带签名的 APK/AAB、TestFlight、校验和、版本清单和变更说明。更新入口按平台分流，发布与签名不属于普通 CI。
