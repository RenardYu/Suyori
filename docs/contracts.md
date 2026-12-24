# 运行时契约 v1

## 原生桥

一次调用接收应用私有数据库的文件路径和一个 UTF-8 JSON 对象。路径只由宿主提供，不能来自模型。同步调用在后台执行。iOS 通过 `ma_call` 取得 C 字符串，复制后用 `ma_free` 释放。Android 由 `dev.mobileagent.Core.call` 通过 JNI 传递字符串。空指针意味着桥接失败。所有操作都需要整数版本号 `v: 1`。

| op | 其余字段 | 迁移或可观察行为 |
| --- | --- | --- |
| list | 无 | 按最新一轮 ID 降序列出 30 个会话或工作任务，包含活动任务 |
| history | thread、before | 本地读取指定会话中 ID 小于 before 的最近 30 轮，按 ID 升序返回 |
| start | goal、model、kind、provider、grant、stream、thread、replace、agent、platform、today、plan_mode、gui_agent_enabled（后三项可选） | kind 默认 work。model 为空时拒绝创建。联网必须提供 grant。provider 支持 openai / deepseek / custom（自定义 OpenAI 兼容 HTTPS）。plan_mode 开启只读规划态；gui_agent_enabled 仅 Android 实验室显式开启时注入混合 GUI 工具 |
| photo_count | kind、goal、thread、replace、limited、days | 原生本机按天计数，写入一条只读回答，不生成联网请求 |
| agent_frame | api、seq、frame、state（首帧省略） | 工作模式按单次推理从 1 计数，支持单轮最多 8 条并行 tool_calls，终帧返回 response。无数据库操作 |
| inspect | api、response | 校验完整模型回复（兼容旧单调用）。done 为假时返回调用 ID、回传项、工具名及参数 |
| tool_catalog | platform（android/ios）、gui_agent_enabled（可选） | 返回 Rust 工具注册表元数据 `{"v":1,"platform","tools":[{"name","effect","parallel","planBlocked","alwaysConfirm"}]}`，与模型可见工具一一对应。宿主据此渲染确认与权限，无数据库操作 |
| harness_step | api、response、state、plan_mode（后两项可选） | Rust 驱动的 Agent 多工具批次状态机。统一执行响应校验、并行只读判定、Plan Mode 写拦截、callId 去重、重复动作检测、步数与熔断判定，返回 calls / parallel / state。无数据库操作 |
| harness_append / harness_append_batch | api、request、state、items、results（或单条 callId/name/receipt） | 将批次或单条工具回执按预算裁剪后追加进 request，步内压缩历史大回执；触及 20 步、权限拒绝、敏感界面拦截、GUI 画面 3 步停滞或同工具连续 3 次报错时自动置 tool_choice=none |
| set_plan | id、steps | 持久化当前任务的实时步骤清单 `plan_json`（1–12 步） |
| record_undo / mark_undone / list_undo | task、thread、scope、action、path、target_path、backup_key | 记录、查询和标记本地文件变更的软撤销快照元数据 |
| list_memories / upsert_memory / delete_memory | key、content、kind（user_rule/auto_memory）、thread | 管理跨会话用户规则与设备习惯记忆，自动注入系统提示词尾段 |
| compact_thread / context_stats | thread、summary（可选） | 非破坏性影子区间压缩（不删原始任务历史）与上下文用量查询 |
| list_skills / load_skill / upsert_skill / delete_skill | name、description、triggers、body | 管理内置与自定义 `SKILL.md` 技能（仅指令，不执行原生代码），按需载入正文 |
| list_mcp_servers / upsert_mcp_server / delete_mcp_server / mcp_rpc_request | name、url、enabled、tools | 管理公网 HTTPS Remote MCP 服务（严格 SSRF 校验，Token 仅存 Keystore/Keychain）与 JSON-RPC 2.0 载荷生成 |
| run_data_query | rows_json、sql | 零权限内存 SQLite 只读 SELECT/WITH 沙箱计算（表名 `data`，最多 2000 行） |
| check_gui_screen | package、summary | Rust 统一判定 Android 前台界面是否命中银行/支付/密码/验证码敏感拦截红线 |
| progress | id、index、text、label | 仅接受进行中的工作请求。index 从 0 递增，最多 21 行（0–20）。提交后返回 recorded |
| log_event | category、summary、level、thread、task、detail（后四项可选） | 记录脱敏诊断事件到 SQLite `diagnostic_events`（自动过滤 Bearer/sk- 与正文并滚动保留最近 2000 条） |
| export_logs | thread、limit（可选） | 导出脱敏诊断日志文本 report 与事件/轮次元数据，供用户排查上下文、工具调用和错误原因 |
| search_result | id、photos、status、count、partial | 记录本机相册查找或删除的汇总，结束本轮，不再次请求模型 |
| file_result | id、name、status | 旧版宿主核验变更后结束当前 Agent 轮次，重复回调无效。构建 14 起文件变更回执直接交回模型，不再调用 |
| event | id、seq、frame | 只处理启用 stream 的 planning，校验顺序后更新预览或完成任务 |
| complete | id, response, failure（可选） | 只接受 planning 的回调。有效文本回复进入 saved，有效工作提案进入 review，网络失败传 null，无效提案或 null 进入 failed |
| approve | id | 只允许 review → saved。在同一事务中将 draft 移到 artifact |
| cancel | id | planning 或 review → cancelled，清除 draft、接收进度和预览。已经发出的请求可能计费 |
| clear | 无 | 删除所有已结束任务，包括 30 条以外的记录。保留活动任务 |

除 agent_frame、inspect、progress、event、history 外，成功响应形如 `{"v":1,"tasks":[],"request":null,"api":null}`，失败返回 `{"error":"可展示的错误信息"}`。history 仅返回 v 和 tasks。任务字段包括 id、thread、title、provider、kind、goal、model、status、text、failure、photoCount、options、activity 和 created（Unix 秒）。text 按状态取草稿、成果、未完成预览或空串。输入上限 1 MiB，目标最多 8000 字。明文输入会在 start 时保存在应用私有目录，**取消不会清除原始输入**。

## Provider 与授权

构建 12 起使用单一对话入口。新会话写入 kind=work，既有会话的 kind 和 thread 不变。两端都以 agent=true 发送，普通回答和清单直接结束。浏览本机文件和 Android 相册直接计数不调用 start。

### 附件与操作权限

点「＋」后可选择两种独立操作。

- **添加文件**只读取系统选择器返回的文件。支持一条消息带文字和最多 4 个文件，合计不超过 8 MiB。单个 UTF-8 文本上限 128 KiB，也可发送 PNG、JPEG、WebP。PDF 限 OpenAI。图片和 PDF 需要所选模型支持。服务协议见 [OpenAI 文件输入](https://developers.openai.com/api/docs/guides/file-inputs) 和 [DeepSeek 消息格式](https://api-docs.deepseek.com/api/create-chat-completion/)。
- **工作区**默认使用本机应用私有的 workspace 目录，独立于附件和数据库，支持子文件夹。未指定目录的对话共用默认工作区，清空对话不会删除其中的文件。通过「＋」→「工作区」→「选择文件夹」为当前对话单独指定系统目录。进入子目录会切换操作范围，点「恢复默认」可切回。重启应用后所有对话回到默认工作区，外部目录需重新选择。工具执行期间不能切换工作区。文件提供方可能连接云盘。
- **手机存储**（仅 Android）是共享存储根目录，含 Download、Music、Documents、DCIM 和 qqmusic 等应用文件夹。用户在「操作权限」页或工具提示中开启系统的[所有文件访问权限](https://developer.android.com/training/data-storage/manage-all-files)后可读写。Android 10 及以下使用旧版存储读写权限。未开启时，查找可退回系统媒体库，仅含音频、图片和视频且只读。Android/data 和 Android/obb 始终跳过。

| 操作权限 | 自动执行 | 需要确认 |
| --- | --- | --- |
| 请求批准（默认） | 无 | 所有文件工具、打开文件和相册查找 |
| 帮我批准 | 工作区内 list_files、search_files，发送名称、大小和修改时间 | 手机存储内的列出和查找、读正文、新建、移动、编辑、覆盖、删除、打开文件、相册查找 |
| 完全访问权限 | 两种范围内的列出、查找、读正文、新建文本、新建文件夹、移动或重命名，相册查找 | 编辑、覆盖、删除、打开文件 |

自动执行仅限当前工作区、已开启的手机存储和系统允许访问的相册。切换对话、目录、模型或重启时恢复「请求批准」。系统授权始终由用户完成，缺少所有文件访问权限时，工具提示同时展示具体操作和「去开启」，开启后视为同意该次调用，覆盖和删除仍单独确认。Android 的电量、存储空间、打开设置和向模型返回相册统计仍需单独批准。点击发送即同意把本条文字和主动添加的附件发送给所选模型。

未发送的附件快照按会话暂存在内存中。发送时原生端在应用私有的 attachments 目录按轮次和随机子目录归档副本，不上传到中转服务器。SQLite 的 goal 只附加文件名。原生端将文件内容放入本轮最后一条用户消息，模型工具回合可能重复携带。追问不自动重新附加文件，但会话历史可能包含文件名和模型引用的片段。清空历史会移除本机附件副本，不影响原件。

### 本机 Agent 模式（构建 14）

模型像在代码仓库里一样处理手机文件：自己查找、列目录、读正文，再按用户要求新建、移动、覆盖或删除。直接说「我 QQ 音乐下载的歌在哪」，模型会在手机存储中按名称和类型查找，再用相对路径回答，不再要求用户先选文件夹。

- 工具参数都带 scope 和 path。workspace 为当前对话工作区，device 为 Android 手机存储。iOS 的工具定义只含 workspace，收到 device 时返回 unsupported。path 是相对于范围根目录、用 / 分隔的路径，空串表示根目录，最多 32 段、1024 字节。每段须是可见名称，不允许绝对路径、..、隐藏项、控制字符和双向覆盖字符。Rust 和宿主各校验一次，宿主逐段拒绝符号链接。根目录在每次调用开始时于主线程固定。
- 工具定义以 Rust 工具注册表（`harness/tools/registry.rs` + `catalog/`）为唯一事实来源：每个工具声明平台、副作用（read/state/interact/external/mutating）与审批级别（按访问模式/每次确认），schema、并发、Plan Mode 拦截和 `alwaysConfirm` 均由此派生。Kotlin `DeviceAction.alwaysConfirm` 与 Swift `FileAction.alwaysConfirm` 须与注册表的 EveryTime 集合一致。
- 回执被 24 KiB 预算裁剪列表时，Rust 同步改写 `returned`、`next_offset`、`has_more` 并附 hint，模型按游标续页，不会跳过被裁掉的条目。
- 列出、查找、读取和变更的回执都交回模型，进入下一次推理。一次发送最多 20 次工具调用（Rust `harness::AGENT_STEPS`），由 `harness_step` 与 `harness_append_batch` 统一执行步数、重复检测（连续 2 次 `duplicate_call` 立即熔断收尾）、同一检索工具连调防空转（连续 6 次注入 `loop_hint`，10 次强制收尾）、24 KiB 回执裁剪、步内旧回执压缩和同工具连续 3 次报错熔断；第 20 次后或收到 permission_denied、no_access 时要求模型用文字结束。并行只读批次在宿主层用互斥锁串行化设备确认框（防止覆盖死锁）并二次检查会话放行状态。每次调用记一行 activity 并在界面以实时时间线展示思考耗时与脱敏 IN/OUT 摘要。
- 查找支持空格分隔的多关键词在文件名和相对路径上同时匹配（并内置音乐/微信/下载/截图/相册/文档等中英文目录别名召回），支持按类型、`modified_within_days`（最近 N 天）、排序（`relevance`/`modified`/`size`/`name`）与分页（`offset`/`limit`）。手机存储最多检查 50000 项、进入 4000 个文件夹，工作区和所选目录为 10000 项、512 个文件夹，在扫描预算内返回精确 `total_matches` 并按相关性/时间排序后分页。`type=audio` 含 mflac/mflac0/mgg/mgg0..2/qmc*/kgm/kgma/kwm/ncm/uc 等音乐应用格式。媒体库退回时 `source` 为 `media_index`。
- 局部编辑（`edit_text_file`）、覆盖和删除先在本机取快照（身份、大小、修改时间，编辑/覆盖含原文），确认后执行前再次比对，不一致返回 `changed`。`edit_text_file` 要求 `old_text` 在原文中唯一匹配，找不到返回 `not_found_in_file`，多处命中返回 `ambiguous_match`。删除只接受一个文件或空文件夹，含隐藏项的文件夹视为非空。移动不替换已有项目。`open_file` 经用户确认后调用系统应用打开/播放或 QuickLook 预览，不把文件内容发给模型。手机存储中的变更完成后通知媒体库重新扫描。
- 路径、大小、修改时间和正文只在本次内存中的工具回合使用，不写入 SQLite 或诊断日志。最终回答可能引用路径并进入后续上下文，客户端以原生 Markdown（含横向可滚表格、代码块和行内代码）渲染展示。

### 相册查找与删除

直接说「帮我删除今天的照片」。模型调用 search_photos，系统授权和应用内批准分别检查。请求批准和帮我批准会在输入框上方询问「允许查找」。完全访问权限跳过这一步，仍需手机系统授权。

- 照片结果在本机展示，缩略图和系统标识不作为工具回执发送。不会自动判断照片重复、模糊或是否值得删除。
- 照片按本地自然日查找，默认不勾选，最多显示最近的 100 张。部分授权时只列可见照片。Android 按加入媒体库的日期，iOS 按创建日期。勾选后点删除按钮，复核所选标识和修改信息，再交给系统确认。Android 11 起使用 [MediaStore 回收站](https://developer.android.com/training/data-storage/shared/media#manage-groups-files)，Android 8–10 仅在相册中预览，可经授权的文件夹逐项删除。iOS 使用 [PhotoKit 照片变更请求](https://developer.apple.com/documentation/photos/phassetchangerequest)，删除可能同步到 iCloud。
- search_result 的 photos 为 true。viewed 记录展示数和是否部分结果，trashed、deleted 分别记录移入回收站和已删除的数量。denied、no_access、unavailable、changed、unverified 分别表示取消、未授权、无法读取、目标变化和无法核验。系统返回成功后还会按所选标识核验，失败不重试。模型不能提交标识符、路径、选中项或批准状态。

### 会话和轮次

构建 8 区分任务 id 和会话 thread。聊天首轮不带 thread，Rust 以首轮 id 作为会话标识。追问带 thread，新增的任务 id 只标识本轮，流式帧、完成和取消仍按本轮 id 处理。侧栏读取每组最新任务，以第一轮的 goal 作为 title，搜索标题及最新一轮的输入和回复。打开时用最新任务 id 作为 before 读取更早记录，继续向前翻页时传已加载的最小 id。构建 9 的工作轮次也传同类型首轮 thread。旧任务保持各自独立，不能按标题合并。新一轮可用 replace 指定同会话当前待审 ID。事务成功后旧稿转为 cancelled，只读预览仍可回看。直接取消仍清除预览。

Rust 在同一事务内检查会话存在、服务商匹配、授权及活动任务限制。从本会话的联网 saved 问答及本次替换的联网 review 中共取最近 12 轮。非 Agent 模式保持 128 KiB 原始整轮预算；Agent 模式由 Harness `context::assemble` 动态装配（96 KiB 分层预算）：最近 2 轮高保真保留、更早轮次自动折叠冗长表格与明细；当检测到无延续指代词的跨领域话题切换（如从音乐切换到图片/电量/文档）时，自动将旧话题压为极简摘要并在系统尾段注入当前焦点提醒，阻断旧话题劫持。历史只读本机 SQLite，不接收界面拼接的角色或消息。不同会话互相隔离。离线清单、本机直接计数的输入和结果不自动回传。失败、取消和流式预览不进上下文。

V4 记录没有 provider，首次追问要求模型 ID 一致，之后绑定该次选中的服务商。服务商相同的情况下可以切换模型。清空历史会删除已结束轮次，仍在进行的追问成为独立首轮。

### 工具与追问

start 使用 agent=true、grant=once、非空 model。platform 省略时为 android，iOS 传 ios，today 可选传本地 YYYY-MM-DD。核心在供应商请求中自动设置 stream=true，原生端通过 agent_frame 处理每次推理各自的 SSE 序列，兼容完整 JSON 回包。一次发送最多 21 次推理、20 次串行工具调用（Rust `harness::AGENT_STEPS`，两端同值）。只有终帧通过 `harness_step` / `inspect` 后，宿主才可展示授权提示。Agent 不声明或接受 save_checklist。

| 工具 | 参数与回执 |
| --- | --- |
| ask_user | question 最多 240 字，options 为 2 至 4 个互异的单行选项，每项最多 80 字。以 saved 结束当前轮，不占活动任务。原生菜单追加「自己输入」。下一次提问携带问题和选项，关闭菜单不发请求 |
| search_files | scope、path（可空）、query（空格多词，可空，不能含路径）、type（any/folder/audio/image/video/document）、modified_within_days（0–3650，默认 0）、sort（relevance/modified/size/name）、offset（默认 0）、limit（1–100，默认 50）。回执含 `total_matches`、`offset`、`limit`、`returned`、`has_more`、`next_offset`、`truncated`、`scanned`、`source`、`matches` |
| list_files | scope、path（可空）、type（默认 any）、sort（name/modified/size）、order（asc/desc）、offset（默认 0）、limit（1–200，默认 100）。回执含精确统计 `total`、`files`、`folders`、`total_size` 与分页 `offset`、`limit`、`returned`、`has_more`、`next_offset`、`entries`，文件夹在前 |
| read_text_file | scope、path、start_line（>=1，默认 1）、max_lines（1–500，默认 200）。回执 `{"path","text","start_line","end_line","total_lines","has_more","size","truncated"}`，单次最多读开头 64 KiB，截断时去掉末尾不完整的字符。二进制或无效 UTF-8 返回 not_text |
| create_text_file | scope、path、content（不超过 64 KiB，不含 NUL）。任意扩展名，上一级须已存在，不覆盖，写入后回读比对 |
| edit_text_file | scope、path、old_text（1–32 KiB）、new_text（0–32 KiB，不同于 old_text）。局部唯一替换，确认时展示替换前后内容，核对快照后覆盖并回读，成功返回 `edited` |
| overwrite_text_file | scope、path、content。原文和新内容均为 64 KiB 以内的 UTF-8，确认时展示原文与新文，核对快照后覆盖并回读 |
| make_folder | scope、path。新建一个文件夹，上一级须已存在 |
| move_file | scope、path、to。to 为同一范围内含新名称的完整路径，可移动或重命名文件和文件夹。不能原地移动或移进自身，不替换已有项目 |
| delete_file | scope、path。删除一个文件或空文件夹，始终确认，不递归 |
| open_file | scope、path、app（可选，首选应用名或包名，空串表示系统默认）。Rust 规范化后附带 `app` 与 `package_name`；未指定时为音乐 App 加密下载格式（.mgg/.mgg2.flac/.mflac/.qmc*/.ncm/.kgm/.kwm）推断来源应用。按访问模式审批（完全访问自动执行）。Android 先定向投递给首选应用，不接受外部文件时启动该应用并返回 `app_only`，未安装首选应用时退回系统默认（附 `preferred_app_missing`）；iOS 忽略首选应用，用 QuickLook 预览。不发送文件内容给模型，无兼容应用返回 `no_app` |
| open_app | app（应用显示名或包名，1–60 字）。Rust 用内置别名表解析常见应用包名（QQ音乐、微信、抖音等），输出 `{"app","package_name"}`（未知名称包名为空）。Android 先按包名启动，再按已安装应用标签精确/包含匹配；回执 `launched`，或 `not_installed`、`ambiguous`（附 candidates）。兼容旧参数 package_name。仅 Android |
| trash_media | ids（1–100 个互异正整数，来自 query_media kind=image 回执的 id）、reason（可选，≤200 字）。Android 按 ID 取回照片，在同一张卡片提供「AI 帮我删」（预选全部，一键确认）与「我自己挑」两种模式，确认后调用系统回收站（授予「管理媒体」后不再弹系统二次确认）并回读核验，以 search_result 结束本轮。始终确认。仅 Android |
| search_photos | days 为 1 至 31 的整数，offset 为结束日期距今天的天数（0 至 3650）。今天传 1 和 0，昨天传 1 和 1。手动挑选模式：结果只在本机供勾选，以 search_result 结束本轮 |
| query_media | kind、days、album、min_size_bytes、sort、limit。Android 返回精确总数 `total`、`total_size`、按目录聚合的 Top 15 `folders` 列表以及前 `limit` 条明细（image/video 条目附媒体库 `id`，供 trash_media 精确指定） |
| count_images | days 为 1 至 31 的整数。按本地自然日含今天，返回每日数量、入库时间口径和是否部分授权 |
| device_status | metric 只接受 battery 或 storage，返回电量百分比或内部可用字节 |
| open_settings | page 只接受 wifi、bluetooth、storage、app。只回报已请求打开或不可用，不确认修改 |

后三项设备工具和 device 范围仅 Android 开放。所选目录仅在本次运行中有效。文件名每段最多 255 字节。查找片段最多 255 字节，可带一个前导点（如 .pdf），其余部分遵循文件名校验。列表和查找的 modified 采用本地时间 yyyy-MM-dd HH:mm，文件夹不带 size，提供方未知的元数据可省略。Android 的私有工作区和手机存储用普通文件接口，所选目录通过 [DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract) 逐段解析。iOS 在作用域内协调读写，拒绝符号链接。系统权限和将数据发给模型的授权分开。工作流中的公开操作说明及短状态存入 activity，不将操作行、原始文件回执、推理或调用参数拼入下一轮。用户输入及回复中引用的内容仍会进入会话。

文件变更成功时回执 `{"status":..,"path":..}`，status 为 created、overwritten、folder_created、moved（另带 to）或 deleted。失败回执 `{"error":..}`：permission_denied 表示用户拒绝，no_access 表示缺少系统权限，not_found、exists、changed、not_text、too_large、not_empty、unsupported、invalid 分别表示找不到、重名、确认期间已变化、非文本、超限、文件夹非空、提供方不支持和参数无效，restored 表示写入失败后原内容仍在，unverified 表示结果不确定，unavailable 表示无法读取。变更不自动重试，文件写入与 SQLite 无法原子提交。旧版 file_result 结果码保持不变：created、moved、deleted、overwritten、exists、changed、denied、unsupported、restored、unverified。相册可多选，单独走 search_result。

Chat Completions 使用 tool_call_id，Responses 使用 function_call_output 和 call_id。拒绝未知操作、额外参数和重复 ID；DeepSeek 等不支持关闭并行调用的模型在同一次回复中发出多条 tool_calls 时，流式解码和 inspect 只保留第一条（index 0）并丢弃其余调用，对 search_files、list_files 省略的可选字段按根目录 / 空词 / any 补齐。拒绝授权或缺少系统权限时仅回传错误分类，下一步要求纯文本。中间回执仅在本次内存中使用，最终模型文字可能引用已授权的路径和数值并参与后续上下文。停止后不继续调用或自动重放。设置页已打开时停止不会关闭它。

Android 的简单计数可直接在本机执行。photo_count 接收按日期升序的 days 数组，每项为日期与非负数量，limited 表示只有部分访问权。计数时 MediaStore 只投影 DATE_ADDED，不读取图片、路径、文件名。拒绝授权时保留输入，不落零值或改发云端。设备工具分支只在用户明确允许回传后将按天汇总发给模型。

### 基础请求和授权

kind 取 chat 或 work，与传输协议 api 独立。未启用 agent 的 chat 不声明工具。Chat Completions 只接受 stop 和非空文本，Responses 只接受已完成的 assistant 文本消息，跳过推理项。拒答、工具和超出 64 KiB 的回复都不能当成完整回答。下表描述未启用 agent 的旧工作请求。

点击发送时，宿主使用 grant=once 创建一轮请求。此前暂停联网的设备需主动重选模型。系统分享只由用户发起，清空历史需明确确认。

云端模式由 Rust 选择协议并构造请求体。原生宿主按服务读取已选模型，未选择时沿用预设。服务地址与凭据标识固定。点击提交时读取对应密钥，固定 HTTPS POST 地址，拒绝重定向，单次成功响应最多 512 KiB。provider 省略时按 OpenAI 处理，未知服务拒绝。model 为空时不发请求。

| provider | 预设与请求 | 协议差异 |
| --- | --- | --- |
| openai · GPT-6 系列 | `gpt-6`、`gpt-6.*`、`gpt-6-*` · https://api.openai.com/v1/responses | [Responses 函数调用](https://developers.openai.com/api/docs/guides/function-calling)，使用 instructions、input、扁平工具定义，store=false |
| openai · 其余 | gpt-5.4-mini · https://api.openai.com/v1/chat/completions | [指定函数、严格结构化参数、关闭并行工具](https://developers.openai.com/api/docs/guides/function-calling?api-mode=chat) |
| deepseek | deepseek-flash · https://api.deepseek.com/chat/completions | [指定函数，关闭思考](https://api-docs.deepseek.com/api/create-chat-completion/)，标准地址不发送 strict 或 parallel_tool_calls |

云端 start 额外返回 api（chat 或 responses），与任务一起写入。客户端只允许固定端点，DeepSeek 仅允许 chat。对 gpt-6.2-sol 的实际请求显示 Chat 默认推理设置与函数工具冲突。[模型文档](https://developers.openai.com/api/docs/models/gpt-6.2-sol)说明该模型拒绝 none。预先选择 Responses，保留默认推理，禁止自动重发。固定清单模式下两种 OpenAI 协议都要求唯一的严格函数调用，关闭并行工具，保持用户审批。

清单提案的 complete 按发起时的协议解析。Responses 须为 completed 且没有 error 或 incomplete_details。忽略 reasoning 项，其余只能有一个有效的 function_call。Chat 仍须返回一个以 tool_calls 结束的选择和一次工具调用。原生失败时传 response=null 和 failure，例如 `{"kind":"http","status":400,"reason":"reasoning"}`。kind 可为 network、timeout、invalid、http，http 可附带 reason（reasoning、model、quota）。原生端最多检查 16 KiB 错误体，原始文本不入库。Rust 根据分类生成可展示的 failure 字段并禁止失败任务获批。旧版失败没有诊断信息。

服务各保留一份配置，当前选项保存在原生偏好中。iOS 按服务名区分钥匙串账号，只在本机解锁时访问。Android 的 Keystore 生成 AES 密钥，私有偏好保存随机 IV 和 GCM 密文，以服务标识为附加认证数据。应用不把 Key 传给 Rust，不把原始响应和请求头写入数据库。清空历史与移除配置互相独立。切换和保存配置都不会发出探测请求。

### 流式事件和恢复

仅非 Agent 的流式 start 使用 stream=true。原生传输层按空行切分 text/event-stream，保留完整 UTF-8 帧，seq 从 1 递增，逐帧等 Rust 事务提交。event 返回 `{"v":1,"finished":false,"preview":"已收到的文字"}`。重复或乱序帧不推进状态。终帧返回 `{"v":1,"finished":true}`，原生重新 list，避免再发 complete。服务若返回普通 JSON 则走 complete。

- [Responses](https://developers.openai.com/api/docs/guides/streaming-responses) 增量只用于展示。收到 response.completed 后用最终 response 校验完整结果。
- Chat Completions 累计文本或唯一工具参数，必须先有对应 finish_reason，再收到 [DONE]。中断或无效终帧不能保存成果。
- 进行中的 SQLite 记录保留序号、增量和可读预览。完成时清理增量。网络失败保留预览供查看，用户取消时一并丢弃。进程重启只恢复本机进度，不后台续传或重新计费。

### 获取模型

用户主动获取或刷新时，原生端使用新输入的 Key 或已保存的同服务密钥，向 [OpenAI](https://developers.openai.com/api/reference/resources/models/methods/list) 的 `GET https://api.openai.com/v1/models` 或 [DeepSeek](https://api-docs.deepseek.com/api/list-models/) 的 `GET https://api.deepseek.com/models` 发送 Bearer 认证。仅查询目录，不发送任务，也不创建 SQLite 记录。拒绝重定向，每页最多 512 KiB。OpenAI 每页请求 500 项，按 has_more 和 last_id 继续，遇到重复游标或超过 20 页时停止并提示失败。

从 data 读取模型 ID，去重，保留 1 到 100 字节的可见 ASCII 标识符。过滤明确不支持文本输入或输出的模型，按名称排除常见图像、音频等专用模型。可见性不等同于工具调用权限。列表仅在当前选择页使用，搜索在本机完成。重新编辑密钥后丢弃尚未保存的选择。点「保存并使用」后才按服务记录模型 ID。移除配置时同时清除模型偏好，历史任务保留当时实际使用的 ID。

### 旧版清单审批

清单工具 `save_checklist` 的 arguments 是下列对象编码成的 JSON 字符串。

```json
{"title":"出发前","items":["确认车次","带充电器"]}
```

标题 1–60 字，1–30 条单行事项，每条最多 240 字。额外字段、未知工具、多调用、截断和拒答均失败。模型只能提出内容，不能提供写入路径、任务 ID 或确认标志。用户确认后只保存被展示的文本，分享是另一项由用户发起的系统操作。执行结果直接来自本地事务，无第二次模型总结调用。

## 持久化与故障恢复

构建 11 的 SQLite V7 新增 options，V8 新增 activity，V9 新增脱敏诊断事件表 `diagnostic_events`（滚动保留最近 2000 条），V10 新增 `plan_json` 与 `undo_records` 撤销记录表，V11 新增 `memories` 长期记忆表与 `compaction_summaries` 非破坏性影子压缩表，V12 新增 `provider_ext`（支持 `custom` 端点）、`skills` 技能表与 `mcp_servers` 远端 MCP 配置表。旧数据平滑迁移兼容。工作流的中间文本分片仅在内存保留，工具进度和终态按事务持久化。活动任务中断不会自动重新操作。文件提供方与 SQLite 不共享事务，异常中断后应先检查所选目录。

Android 由 `Workspace` 使用 `noBackupFilesDir/agent.sqlite`，iOS 由 `Engine` 使用 `Application Support/agent.sqlite` 并标记排除备份。两端首次打开工作区都会调用 list，由共享核心打开或创建私有文件。每个应用沙箱一个库，同一安装中的多个模型共用任务历史。当前没有应用内多用户隔离。卸载或清除应用数据可能丢失本地记录。

应用构建号、桥接协议和数据库版本独立演进。构建 2 将 SQLite 从 V1 升至 V2。构建 3 和 4 的模型配置沿用 JSON v1 和 SQLite V2。构建 5 增加 SQLite V3 的 api 与 failure 两个可空列。构建 6 在 V4 新增 kind、stream_state、preview，历史记录默认归类为 work。构建 8 在 V5 新增 thread_id、provider 和会话索引。构建 9 在 V6 增加 work_thread、conversation 派生列和 photo_count、agent 标记，沿用 V5 的聊天约束。首轮及旧记录的 thread_id 为空，读取时用自身 id，旧聊天不会按内容或时间自动合并。自动迁移只处理已安装应用携带的数据库脚本，不通过网络拉取 SQL，也不负责安装新版 App。

| 时机 | 核心行为 |
| --- | --- |
| 编译 | [构建脚本](../crates/agent-core/build.rs) 核对文件清单、连续版本与 SHA-256，将 SQL 编进双端共享核心 |
| 空库 | 在写事务中按顺序执行全部脚本，登记历史和 user_version。版本为 0 但已有业务对象时停止 |
| 首次接管 V1 | 用原始 V1 SQL 在内存中生成参考结构，核对旧表和索引后从 V2 开始执行后续迁移，补记基线。记录时间是登记时间 |
| V2 及以后 | 核对历史记录中的版本、文件名和摘要，只执行后续脚本。同版本不会重放 |
| 版本过高或历史异常 | 拒绝业务写入并提示。保留原库，使用支持该库的版本或发布修复版，不手工降低版本号 |

[迁移执行器](../crates/agent-core/src/storage/migrations.rs) 在取得 SQLite 写事务后读取版本。所有待执行脚本、历史记录、版本号和该次业务操作共用一个事务。失败时整体回滚，下次打开重新检查。历史校验识别脚本变化，不能替代数据库加密、文件备份或完整性检查。

每个任务是一行。部分唯一索引限制一个活动任务，更新使用 ID 和原状态作为条件，阻止重复审批、越序和迟到响应。事务提交后才向界面返回结果。

重启可继续审阅。遇到中断的 planning，界面会提示取消并复用输入，避免自动重试产生第二次费用。当前只保留任务快照，后续接入外部写操作前须增加操作日志、幂等键和外部结果回读。SQLite 事务无法回滚外部系统的写入。

### 新增数据库变更

1. 在 [migrations](../crates/agent-core/migrations) 追加 `V<连续版本>__<年月日>_<用途>.sql`，例如 `V9__20261224_model_profiles.sql`。已发布脚本及其清单行保持不变。事务和 user_version 由执行器管理，脚本不要自行提交、修改版本号或包含 VACUUM 等不能在事务内执行的操作。
2. 在该目录用 `shasum -a 256 新文件名.sql >> SHA256SUMS` 追加新文件的校验值，保持版本号数值顺序。只记录文件名，使用 LF 行尾。
3. 运行 `./scripts/docker.sh core`，验证空库、旧库、跳版、重复打开及失败回滚。涉及任务字段时同时验证已保存内容和待审草稿。双端覆盖安装必须使用相同应用标识和兼容签名。
