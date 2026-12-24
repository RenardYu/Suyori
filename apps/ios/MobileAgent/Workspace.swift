import Foundation
import SwiftUI

struct ActivityLine: Codable {
    let text, label: String
}

struct PlanStep: Codable, Hashable {
    let title, status: String
}

enum TimelineKind { case message, thought, tool }
enum TimelineStatus { case running, waitingConfirm, done, skipped, error }

struct TimelineNode: Identifiable {
    let id: String
    let kind: TimelineKind
    var title: String
    var toolTag: String = ""
    var inputPreview: String = ""
    var outputPreview: String = ""
    var badge: String = ""
    var status: TimelineStatus = .running
    var startedAt: Date = Date()
    var elapsedMs: Int?
}

struct Job: Decodable, Identifiable {
    let id, thread: Int
    let title: String
    let provider: String?
    let goal, model, status, text: String
    let kind: ActivityKind
    let created: TimeInterval
    let failure: String?
    let options: [String]
    let activity: [ActivityLine]
    let plan: [PlanStep]

    enum CodingKeys: String, CodingKey {
        case id, thread, title, provider, goal, model, status, text, kind, created, failure, options, activity, plan
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(Int.self, forKey: .id)
        thread = try c.decode(Int.self, forKey: .thread)
        title = try c.decode(String.self, forKey: .title)
        provider = try c.decodeIfPresent(String.self, forKey: .provider)
        goal = try c.decode(String.self, forKey: .goal)
        model = try c.decode(String.self, forKey: .model)
        status = try c.decode(String.self, forKey: .status)
        text = try c.decode(String.self, forKey: .text)
        kind = try c.decode(ActivityKind.self, forKey: .kind)
        created = try c.decode(TimeInterval.self, forKey: .created)
        failure = try c.decodeIfPresent(String.self, forKey: .failure)
        options = try c.decodeIfPresent([String].self, forKey: .options) ?? []
        activity = try c.decodeIfPresent([ActivityLine].self, forKey: .activity) ?? []
        plan = try c.decodeIfPresent([PlanStep].self, forKey: .plan) ?? []
    }

    var active: Bool { status == "planning" || status == "review" }
    var label: String {
        switch status {
        case "planning": return "回复中"
        case "review": return "等待确认"
        case "saved": return options.isEmpty ? "已回复" : "需要补充"
        case "cancelled": return "已取消"
        default: return "未完成"
        }
    }
}

@MainActor
final class Workspace: ObservableObject {
    @Published var tasks = [Job]()
    @Published var liveTimeline = [TimelineNode]()
    private var completedTimelines = [Int: [TimelineNode]]()
    func timeline(for taskId: Int) -> [TimelineNode] { completedTimelines[taskId] ?? [] }

    private func updateTimelineNode(_ id: String, _ transform: (inout TimelineNode) -> Void) {
        if let idx = liveTimeline.firstIndex(where: { $0.id == id }) {
            transform(&liveTimeline[idx])
        }
    }
    private enum Draft: Hashable {
        case work(Int?), chat(Int?)
    }
    @Published private var drafts = [Draft: String]()
    private var draftKey: Draft { kind == .chat ? .chat(current) : .work(current) }
    @Published private var pending = [Draft: [Attachment]]()
    var attachments: [Attachment] { pending[draftKey] ?? [] }

    func attach(_ urls: [URL]) async {
        guard !busy, !waiting else { return }
        busy = true
        defer { busy = false }
        let existing = attachments
        do {
            let files = try await Task.detached { try Attachment.pick(urls, existing: existing) }.value
            pending[draftKey] = existing + files
        } catch { self.error = error.localizedDescription }
    }

    func removeAttachment(_ file: Attachment) {
        if !busy { pending[draftKey]?.removeAll { $0.id == file.id } }
    }
    var input: String {
        get { drafts[draftKey] ?? "" }
        set { drafts[draftKey] = newValue }
    }
    @Published private(set) var configured = Provider.allCases.filter(Profiles.has)
    @Published private(set) var selected: Provider?
    @Published private(set) var mode = AccessMode.ask
    @Published private(set) var kind = ActivityKind.work
    @Published private(set) var current: Int?
    @Published private(set) var preview = ""
    @Published private(set) var playing: Int?
    @Published private(set) var activity = [ActivityLine]()
    @Published private(set) var livePlan = [PlanStep]()
    @Published private(set) var planMode = false
    private var sessionAllowedActions = Set<FileAction>()

    func togglePlanMode() {
        guard !busy, !waiting else { return }
        planMode.toggle()
    }

    func openPathFromReply(_ relativePath: String) {
        guard LocalFolder.segments(relativePath, root: false) != nil else { return }
        let targetFolder = folder
        Task {
            let prompt = FilePrompt(action: .open, folder: targetFolder, path: relativePath, provider: effective ?? .deepseek)
            let receipt = await Task.detached { targetFolder.perform(prompt) }.value
            if let url = receipt.previewURL {
                openedFileURL = url
            } else {
                error = "无法预览「\(relativePath)」，请确认文件在当前工作区内。"
            }
        }
    }
    private var target = ""
    private var tail = -1
    private var tick: Task<Void, Never>?

    private func begin(_ id: Int?) {
        tick?.cancel()
        tick = nil
        playing = id
        preview = ""
        target = ""
        tail = -1
    }

    // 按完整字符显示。网络收包和渲染分开，积压较多时在 26 拍内收尾。
    private func update(_ text: String, final: Bool = false) {
        guard playing != nil else { return }
        if !text.hasPrefix(preview) { preview = "" }
        target = text
        if final { tail = 26 }
        guard tick == nil else { return }
        tick = Task { [weak self] in
            while !Task.isCancelled, let self {
                let remaining = self.target.count - self.preview.count
                if remaining <= 0 {
                    if self.tail >= 0 { self.playing = nil }
                    self.tick = nil
                    return
                }
                let divisor = self.tail > 0 ? self.tail : 18
                let count = max(2, (remaining + divisor - 1) / divisor)
                if self.tail > 0 { self.tail -= 1 }
                self.preview = String(self.target.prefix(self.preview.count + count))
                try? await Task.sleep(for: .milliseconds(32))
            }
        }
    }
    var effective: Provider? { selected }
    var cloud: Bool { effective != nil }

    func open(_ job: Job?) {
        guard !busy, !writing else { return }
        if current != job?.thread {
            mode = .ask
            sessionAllowedActions.removeAll()
        }
        current = job?.thread
        kind = job?.kind ?? .work
    }

    func earlier(thread: Int, before: Int) async throws -> [Job] {
        let command: [String: Any] = ["v": 1, "op": "history", "thread": thread, "before": before]
        let data = try JSONSerialization.data(withJSONObject: command)
        return try await engine.execute(data).tasks
    }

    func exportDiagnosticLogs(currentOnly: Bool) async throws -> String {
        try await engine.exportLogs(thread: currentOnly ? current : nil, limit: 300)
    }

    func listMemories() async -> [[String: Any]] { await engine.listMemories() }
    func saveMemory(key: String, content: String, kind: String) async -> [[String: Any]] {
        await engine.upsertMemory(key: key, content: content, kind: kind, thread: current)
    }
    func deleteMemory(key: String) async -> [[String: Any]] { await engine.deleteMemory(key: key) }
    func compactCurrentThread() async -> String {
        guard let tid = current else { return "当前无活跃会话" }
        let res = await engine.compactThread(tid)
        if let err = res["error"] as? String { return err }
        return "已压缩前 \(res["coveredTurns"] as? Int ?? 0) 轮上下文"
    }
    func listSkills() async -> [[String: Any]] { await engine.listSkills() }
    func saveSkill(name: String, description: String, body: String) async -> [[String: Any]] {
        await engine.upsertSkill(name: name, description: description, body: body)
    }
    func deleteSkill(name: String) async -> [[String: Any]] { await engine.deleteSkill(name: name) }
    func listMcpServers() async -> [[String: Any]] { await engine.listMcpServers() }
    func saveMcpServer(name: String, url: String, token: String) async -> (Bool, String, [[String: Any]]) {
        let rpc: [String: Any] = ["jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": [String: Any]()]
        let resp = await MobileWebAndOs.mcpRpc(url: url, token: token.isEmpty ? nil : token, payload: rpc)
        let tools = ((resp["result"] as? [String: Any])?["tools"] as? [[String: Any]]) ?? []
        let res = await engine.upsertMcpServer(name: name, url: url, tools: tools)
        if let err = res["error"] as? String { return (false, err, await engine.listMcpServers()) }
        if !token.isEmpty { _ = Profiles.saveSecret(token, for: "mcp.\(name)") }
        return (true, "已保存 \(name)（发现 \(tools.count) 个工具）", await engine.listMcpServers())
    }
    func deleteMcpServer(name: String) async -> [[String: Any]] {
        Profiles.removeSecret("mcp.\(name)")
        return await engine.deleteMcpServer(name: name)
    }

    @Published var openedFileURL: URL?

    func setAccess(_ option: AccessMode) {
        guard !busy, !waiting else { return }
        mode = option
    }

    typealias Transport = (URL, String, Data?, ((Int, String) async throws -> Bool)?) async throws -> Data
    private let transport: Transport
    private let engine: Engine

    init(engine: Engine = Engine(), transport: @escaping Transport = requestData) {
        self.engine = engine
        self.transport = transport
        // 曾暂停联网的设备需主动重选模型。
        if UserDefaults.standard.string(forKey: "access") != "local" {
            selected = configured.first { $0.rawValue == UserDefaults.standard.string(forKey: "provider") }
        }
    }

    func select(_ provider: Provider?) {
        if selected != nil { mode = .ask }
        UserDefaults.standard.removeObject(forKey: "access")
        selected = provider
        UserDefaults.standard.set(provider?.rawValue, forKey: "provider")
    }

    func save(_ token: String, model: String, for provider: Provider) -> Bool {
        guard ModelCatalog.valid(model) else { return false }
        if token.isEmpty {
            guard Profiles.has(provider) else { return false }
        } else if !Profiles.save(token, for: provider) {
            return false
        }
        UserDefaults.standard.set(model, forKey: provider.modelPreference)
        configured = Provider.allCases.filter(Profiles.has)
        select(provider)
        return true
    }

    func remove(_ provider: Provider) -> Bool {
        guard Profiles.remove(provider) else { return false }
        UserDefaults.standard.removeObject(forKey: provider.modelPreference)
        configured.removeAll { $0 == provider }
        if selected == provider { select(nil) }
        return true
    }
    // 每段对话单独保存本次运行的目录选择，系统授权不随聊天记录持久化。
    @Published private var folders = [Draft: LocalFolder]()
    var folder: LocalFolder {
        get { folders[draftKey] ?? engine.defaultFolder }
        // 回复期间不能更换工作区，工具调用的相对路径始终指向同一根目录。
        set {
            guard !busy, !writing, !waiting else { return }
            if folder != newValue {
                mode = .ask
                sessionAllowedActions.removeAll()
            }
            folders[draftKey] = newValue == engine.defaultFolder ? nil : newValue
        }
    }

    // 任务所属对话的工作区，不随当前显示的对话变化。
    private func root(of job: Job) -> LocalFolder {
        folders[job.kind == .chat ? .chat(job.thread) : .work(job.thread)] ?? engine.defaultFolder
    }

    func resetFolder() { folder = engine.defaultFolder }
    @Published private(set) var searchPrompt: SearchPrompt?
    private var searchDecision: CheckedContinuation<Set<Int>?, Never>?

    func resolveSearch(_ request: SearchPrompt, allow: Bool, selected: Set<Int> = []) {
        guard request.id == searchPrompt?.id, active?.thread == current, !busy, waiting, !writing else { return }
        if allow, let hits = request.hits {
            guard hits.accepts(selected) else { return }
            writing = true
        }
        searchPrompt = nil
        searchDecision?.resume(returning: allow ? selected : nil)
        searchDecision = nil
    }

    @Published private(set) var prompt: FilePrompt?
    @Published private(set) var writing = false
    private var decision: CheckedContinuation<Bool, Never>?

    func resolve(_ request: FilePrompt, allow: Bool, rememberSession: Bool = false) {
        guard request.id == prompt?.id, active?.thread == current, !busy, waiting else { return }
        // 批准写入后立即锁定，执行完成前不能取消或更换工作区。
        writing = allow && request.action.writes
        if allow && rememberSession && !request.action.alwaysConfirm {
            sessionAllowedActions.insert(request.action)
        }
        prompt = nil
        decision?.resume(returning: allow)
        decision = nil
    }

    @Published var error: String?
    @Published var busy = false
    @Published var waiting = false
    private var network: Task<Void, Never>?

    var active: Job? { tasks.first(where: \.active) }
    var ready: Bool { !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !attachments.isEmpty }

    var canSend: Bool {
        ready && !busy && !waiting && (active == nil || (active?.status == "review" && active?.thread == current))
    }

    func reload() async { await run("list") }
    func clearHistory() async { await run("clear") }
    func approve(_ id: Int) async { await run("approve", id: id) }
    func cancel(_ id: Int) async { await run("cancel", id: id) }
    func send() async { await run("start") }

    private func run(_ op: String, id: Int? = nil, response: Data? = nil,
                     failure: [String: Any]? = nil) async {
        guard !busy, !writing, !waiting || op == "cancel" else { return }
        busy = true
        defer { busy = false }
        do {
            var command: [String: Any] = ["v": 1, "op": op]
            if let id { command["id"] = id }
            let provider = effective
            let goal = input
            let files = op == "start" ? attachments : []
            var token: String?
            if op == "start" {
                guard ready, active == nil || (active?.status == "review" && active?.thread == current) else { return }
                guard let provider else {
                    error = "请先选择模型"
                    return
                }
                if let current { command["thread"] = current }
                if let active { command["replace"] = active.id }
                command["kind"] = kind.rawValue
                if provider != .openai && files.contains(where: { $0.mime == "application/pdf" }) {
                    error = "当前服务不支持 PDF，请选择支持 PDF 的 OpenAI 模型，或发送文本。"
                    return
                }
                command["goal"] = ([goal] + files.map { "📎 " + $0.name }).filter { !$0.isEmpty }.joined(separator: "\n")
                command["model"] = provider.model
                command["grant"] = "once"
                command["agent"] = true
                command["plan_mode"] = planMode
                command["platform"] = "ios"
                command["provider"] = provider.rawValue
                let df = DateFormatter()
                df.locale = Locale(identifier: "en_US_POSIX")
                df.dateFormat = "yyyy-MM-dd"
                command["today"] = df.string(from: Date())
                token = Profiles.read(provider)
                guard token != nil else {
                    error = "无法读取密钥，请重新配置 \(provider.label)"
                    return
                }
            }
            if op == "complete" {
                let object = response.flatMap { try? JSONSerialization.jsonObject(with: $0) }
                command["response"] = object ?? NSNull()
                if let failure { command["failure"] = failure }
                else if object == nil { command["failure"] = ["kind": "invalid"] }
            }
            let data = try JSONSerialization.data(withJSONObject: command)
            let snapshot = try await engine.execute(data)
            tasks = snapshot.tasks
            if op == "cancel" {
                network?.cancel()
                searchPrompt = nil
                searchDecision?.resume(returning: nil)
                searchDecision = nil
                prompt = nil
                decision?.resume(returning: false)
                decision = nil
                waiting = false
            }
            if let playing, let turn = tasks.first(where: { $0.id == playing }), !turn.active {
                if turn.status == "saved" && turn.options.isEmpty { update(turn.text, final: true) }
                else { begin(nil) }
            }
            if op == "clear" {
                begin(nil)
                drafts = drafts.filter { $0.key == .work(nil) || $0.key == .chat(nil) }
                folders.removeAll()
                mode = .ask
                pending = pending.filter { $0.key == .work(nil) || $0.key == .chat(nil) }
                do { try await engine.clearAttachments() }
                catch { self.error = "部分附件副本未能清除。" }
                current = active?.thread
                if let active { kind = active.kind }
            }
            if op == "start" || (op == "list" && current == nil && active != nil) {
                let chosen = op == "start" && current == nil ? folders.removeValue(forKey: draftKey) : nil
                let remaining = op == "start" && input != goal ? input : ""
                if op == "start" { drafts[draftKey] = nil; pending[draftKey] = nil }
                current = tasks.first?.thread
                kind = tasks.first?.kind ?? .work
                if let chosen { folders[draftKey] = chosen }
                if !remaining.isEmpty { input = remaining }
            }
            if let body = snapshot.request, let job = active, let provider, let token {
                waiting = true
                activity = []
                livePlan = []
                liveTimeline = []
                let activePlanMode = planMode
                begin(job.id)
                network = Task {
                    var response: Data?
                    var failure: [String: Any]?
                    do {
                        let endpoint = try provider.taskURL(api: snapshot.api)
                        let api = snapshot.api ?? ""
                        let attached = try await engine.archive(files, turn: job.id, body: body, api: api)
                        try Task.checkCancellation()
                        response = try await agent(job, provider, endpoint, token, attached, api: api, planMode: activePlanMode)
                    } catch let service as ServiceError {
                        failure = service.diagnostic
                    } catch let url as URLError where url.code == .timedOut {
                        failure = ["kind": "timeout"]
                    } catch let url as URLError where [.dataLengthExceedsMaximum, .unsupportedURL, .cannotParseResponse].contains(url.code) {
                        failure = ["kind": "invalid"]
                    } catch {
                        failure = ["kind": "network"]
                    }
                    guard !Task.isCancelled, active?.id == job.id else { return }
                    if !liveTimeline.isEmpty {
                        let finalized = liveTimeline.map { node -> TimelineNode in
                            var n = node
                            if n.status == .running || n.status == .waitingConfirm {
                                n.status = .skipped
                                n.elapsedMs = n.elapsedMs ?? max(1, Int(Date().timeIntervalSince(n.startedAt) * 1000))
                            }
                            return n
                        }
                        completedTimelines[job.id] = finalized
                    }
                    writing = false
                    waiting = false
                    // 终帧已由 Rust 原子提交，无需再次完成同一任务。
                    if response?.isEmpty == true {
                        await run("list")
                    } else {
                        await run("complete", id: job.id, response: response, failure: failure)
                    }
                }
            }
        } catch {
            if op == "cancel", let snapshot = try? await engine.execute(Data(#"{"v":1,"op":"list"}"#.utf8)),
               !snapshot.tasks.contains(where: { $0.id == id && $0.status == "planning" }) {
                tasks = snapshot.tasks
                waiting = false
            } else {
                self.error = error.localizedDescription
            }
        }
    }
}

extension Workspace {
    private func record(_ id: Int, _ label: String) async throws {
        let line = ActivityLine(text: target, label: label)
        try await engine.progress(id: id, index: activity.count, line: line)
        try Task.checkCancellation()
        activity.append(line)
        begin(id)
    }

    private func search(_ action: LocalSearch, job: Job) async throws -> Data {
        func ask(_ request: SearchPrompt) async throws -> Set<Int>? {
            try Task.checkCancellation()
            let answer = await withCheckedContinuation { continuation in
                searchPrompt = request
                searchDecision = continuation
            }
            try Task.checkCancellation()
            return answer
        }

        func finish(_ status: String, count: Int = 0, partial: Bool = false) async throws -> Data {
            let label = switch status {
            case "denied": "已取消"
            case "viewed", "deleted": "已完成"
            default: "未完成"
            }
            try await record(job.id, label + " · " + action.label)
            let command: [String: Any] = ["v": 1, "op": "search_result", "id": job.id, "photos": true,
                                          "status": status, "count": count, "partial": partial]
            _ = try await engine.execute(JSONSerialization.data(withJSONObject: command))
            return Data()
        }

        if current != job.thread || mode != .full {
            guard try await ask(SearchPrompt(action: action, hits: nil)) != nil else {
                return try await finish("denied")
            }
        }
        guard current == job.thread else { return try await finish("denied") }
        let hits: SearchHits
        do { hits = try await action.find() }
        catch is CancellationError { throw CancellationError() }
        catch CocoaError.fileReadNoPermission { return try await finish("no_access") }
        catch { return try await finish("unavailable") }
        if hits.count == 0 { return try await finish("viewed", partial: hits.partial) }
        guard let chosen = try await ask(SearchPrompt(action: action, hits: hits)) else {
            return try await finish("viewed", count: hits.count, partial: hits.partial)
        }
        let status = await hits.delete(chosen)
        return try await finish(status, count: status == "deleted" ? chosen.count : 0)
    }

    // 执行一次文件工具：必要时留快照、按权限模式自动批准或询问，再在后台执行。
    private func operate(_ proposal: FilePrompt, job: Job) async throws -> FileReceipt {
        defer { writing = false }
        guard proposal.scope == "workspace" else { return FileReceipt(error: .unsupported) }
        var request = proposal
        if request.action.reviewed {
            let target = request
            let snapshot = await Task.detached { () -> Result<LocalFolder.Review, FileFailure> in
                do { return .success(try target.folder.review(target)) }
                catch { return .failure(FileFailure(error)) }
            }.value
            try Task.checkCancellation()
            switch snapshot {
            case .success(let review): request.review = review
            case .failure(let failure): return FileReceipt(error: failure)
            }
        }
        let allowed: Bool
        let sessionAllowed = !request.action.alwaysConfirm && sessionAllowedActions.contains(request.action)
        if current == job.thread, mode.allows(request.action) || sessionAllowed {
            allowed = true
            writing = request.action.writes
        } else {
            let question = request
            allowed = await withCheckedContinuation { continuation in
                prompt = question
                decision = continuation
            }
        }
        try Task.checkCancellation()
        guard allowed else { return FileReceipt(error: .permissionDenied) }
        let ready = request
        let work = Task.detached { ready.folder.perform(ready) }
        let receipt = await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
        if let url = receipt.previewURL {
            openedFileURL = url
        }
        return receipt
    }

    private func outcome(_ receipt: FileReceipt, _ request: FilePrompt) -> String {
        let word = switch receipt.error {
        case nil: "已完成"
        case "permission_denied"?: "已拒绝"
        case "exists"?, "changed"?, "not_found_in_file"?, "ambiguous_match"?, "plan_mode_blocked"?: "已跳过"
        default: "未完成"
        }
        let counted = receipt.error == nil && (request.action == .list || request.action == .search || request.action == .grep)
        return word + " · " + request.label + (counted ? "（共 \(receipt.count ?? 0) 项）" : "")
    }

    // 与 Rust AGENT_STEPS 一致。
    static let steps = 20

    private static func formatArgsPreview(_ args: [String: Any]) -> String {
        args.keys.sorted().compactMap { key -> String? in
            if key == "content" || key == "rows_json" {
                let len = (args[key] as? String)?.count ?? 0
                return "\(key)=(\(len) chars)"
            }
            if let s = args[key] as? String {
                guard !s.isEmpty else { return nil }
                return "\(key)=\(s.count > 64 ? String(s.prefix(64)) + "…" : s)"
            }
            if let a = args[key] as? [Any] { return "\(key)=[\(a.count) 项]" }
            if let b = args[key] as? Bool { return b ? "\(key)=true" : nil }
            if let n = args[key] as? Int { return n > 0 ? "\(key)=\(n)" : nil }
            return nil
        }.joined(separator: "  ·  ")
    }

    private static func formatReceiptPreview(_ raw: [String: Any]) -> String {
        if let err = raw["error"] as? String {
            let hint = raw["hint"] as? String ?? ""
            return hint.isEmpty ? "error: \(err)" : "error: \(err)\n\(hint)"
        }
        var lines = [String]()
        if let status = raw["status"] as? String {
            let path = raw["path"] as? String ?? ""
            lines.append(path.isEmpty ? status : "\(status) · \(path)")
        }
        if let total = raw["total"] as? Int {
            lines.append("共 \(total) 项")
        } else if let total = raw["total_matches"] as? Int {
            let plus = (raw["truncated"] as? Bool == true) ? "+" : ""
            lines.append("命中 \(total)\(plus) 项")
        }
        for key in ["entries", "matches", "items", "results"] {
            if let arr = raw[key] as? [[String: Any]], !arr.isEmpty {
                for item in arr.prefix(4) {
                    if let name = (item["path"] as? String) ?? (item["name"] as? String) ?? (item["title"] as? String) {
                        lines.append("• \(name)")
                    }
                }
                if arr.count > 4 { lines.append("… 其余 \(arr.count - 4) 项") }
                break
            }
        }
        return lines.isEmpty ? "已完成" : lines.joined(separator: "\n")
    }

    private func agent(_ job: Job, _ provider: Provider, _ endpoint: URL, _ token: String, _ body: Data, api: String, planMode: Bool = false) async throws -> Data {
        let invalid = URLError(.cannotParseResponse)
        guard var request = try JSONSerialization.jsonObject(with: body) as? [String: Any] else { throw invalid }
        var state: [String: Any]?
        var round = 0
        while true {
            round += 1
            try Task.checkCancellation()
            let inferStart = Date()
            let thoughtId = "thought-\(round)"
            liveTimeline.append(TimelineNode(id: thoughtId, kind: .thought, title: "思考中", status: .running, startedAt: inferStart))
            let stream = WorkStream(api: api)
            let raw = try await transport(endpoint, token, JSONSerialization.data(withJSONObject: request)) { [self] seq, frame in
                try Task.checkCancellation()
                return try await stream.receive(seq, frame) { text in
                    if active?.id == job.id { update(text) }
                }
            }
            let data = await stream.response ?? raw
            let step = try await engine.harnessStep(data, api: api, state: state, planMode: planMode)
            try Task.checkCancellation()
            state = step["state"] as? [String: Any]
            let done = step["done"] as? Bool == true
            let inferMs = max(1, Int(Date().timeIntervalSince(inferStart) * 1000))
            updateTimelineNode(thoughtId) {
                $0.status = .done
                $0.elapsedMs = inferMs
            }
            if done {
                return data
            }
            // 伴随工具调用的进度文字立刻冻结到时间线，再重置流式区，实现边调工具边说话。
            let spoken = target.trimmingCharacters(in: .whitespacesAndNewlines)
            if !spoken.isEmpty {
                liveTimeline.append(TimelineNode(id: "msg-\(round)", kind: .message, title: spoken, status: .done))
            }
            guard active?.id == job.id, !busy, waiting,
                  let calls = step["calls"] as? [[String: Any]], !calls.isEmpty,
                  let items = step["items"] as? [[String: Any]],
                  let currentState = state else { throw invalid }

            var batchResults = [[String: Any]]()
            for item in calls {
                guard let callId = item["callId"] as? String,
                      let tool = item["name"] as? String,
                      let args = item["args"] as? [String: Any] else { throw invalid }
                let duplicate = item["duplicate"] as? Bool == true
                let planBlocked = item["planBlocked"] as? Bool == true
                if !duplicate && !planBlocked && tool == "update_plan",
                   let rawSteps = args["steps"] as? [[String: String]] {
                    let parsed = rawSteps.compactMap { s -> PlanStep? in
                        guard let t = s["title"], let st = s["status"] else { return nil }
                        return PlanStep(title: t, status: st)
                    }
                    livePlan = parsed
                    await engine.setPlan(id: job.id, steps: rawSteps)
                    batchResults.append(["callId": callId, "name": tool, "receipt": ["status": "updated", "steps": parsed.count]])
                    continue
                }
                if !duplicate && !planBlocked, let action = LocalSearch(tool: tool, args: args) {
                    return try await search(action, job: job)
                }
                let nodeId = "tool-\(callId)"
                let toolStart = Date()
                let proposalOpt = (!duplicate && !planBlocked) ? FilePrompt(tool: tool, args: args, folder: root(of: job), provider: provider) : nil
                liveTimeline.append(TimelineNode(
                    id: nodeId,
                    kind: .tool,
                    title: proposalOpt?.label ?? tool,
                    toolTag: tool,
                    inputPreview: Self.formatArgsPreview(args),
                    status: .running,
                    startedAt: toolStart
                ))
                let receipt: FileReceipt
                if duplicate {
                    receipt = FileReceipt(error: .duplicateCall)
                } else if planBlocked {
                    receipt = FileReceipt([
                        "error": "plan_mode_blocked",
                        "hint": "当前处于只读规划模式，已阻止写操作。请先输出方案。"
                    ])
                } else {
                    if let handled = try await handleExtendedTool(tool: tool, args: args, job: job) {
                        receipt = FileReceipt(handled)
                    } else {
                        guard let proposal = proposalOpt else {
                            throw invalid
                        }
                        receipt = try await operate(proposal, job: job)
                        try Task.checkCancellation()
                        try await record(job.id, outcome(receipt, proposal))
                    }
                    await engine.logEvent(
                        category: "tool_exec",
                        summary: "\(tool) -> \(receipt.error ?? "ok")",
                        level: receipt.error == nil ? "info" : "warn",
                        task: job.id,
                        detail: ["count": receipt.count ?? -1]
                    )
                }
                let elapsedMs = max(1, Int(Date().timeIntervalSince(toolStart) * 1000))
                let nodeStatus: TimelineStatus = receipt.error == nil ? .done : (["duplicate_call", "plan_mode_blocked"].contains(receipt.error ?? "") ? .skipped : .error)
                let badge = (receipt.error == nil && receipt.count != nil) ? "共 \(receipt.count!) 项" : ""
                updateTimelineNode(nodeId) {
                    $0.status = nodeStatus
                    $0.elapsedMs = elapsedMs
                    $0.badge = badge
                    $0.outputPreview = Self.formatReceiptPreview(receipt.rawObject)
                }
                batchResults.append(["callId": callId, "name": tool, "receipt": receipt.rawObject])
            }
            let appended = try await engine.harnessAppendBatch(
                api: api, request: request, state: currentState, items: items, results: batchResults
            )
            guard let nextRequest = appended["request"] as? [String: Any],
                  let nextState = appended["state"] as? [String: Any] else { throw invalid }
            request = nextRequest
            state = nextState
        }
    }

    private func handleExtendedTool(tool: String, args: [String: Any], job: Job) async throws -> [String: Any]? {
        let out: [String: Any]
        switch tool {
        case "save_memory":
            guard let key = args["key"] as? String, let content = args["content"] as? String else { return nil }
            let kind = args["kind"] as? String ?? "auto_memory"
            _ = await engine.upsertMemory(key: key, content: content, kind: kind, thread: job.thread)
            out = ["status": "saved", "key": key]
        case "forget_memory":
            guard let key = args["key"] as? String else { return nil }
            _ = await engine.deleteMemory(key: key)
            out = ["status": "deleted", "key": key]
        case "run_data_query":
            guard let rows = args["rows_json"] as? String, let sql = args["sql"] as? String else { return nil }
            out = await engine.runDataQuery(rowsJson: rows, sql: sql)
        case "load_skill":
            guard let name = args["name"] as? String else { return nil }
            out = await engine.loadSkill(name: name)
        case "web_search":
            guard let q = args["query"] as? String else { return nil }
            out = await MobileWebAndOs.webSearch(q, limit: args["limit"] as? Int ?? 5)
        case "web_fetch":
            guard let u = args["url"] as? String else { return nil }
            out = await MobileWebAndOs.webFetch(u, maxChars: args["max_chars"] as? Int ?? 10000)
        case "clipboard_read":
            let text = UIPasteboard.general.string ?? ""
            out = ["text": String(text.prefix(16384)), "empty": text.isEmpty]
        case "clipboard_write":
            guard let text = args["text"] as? String else { return nil }
            UIPasteboard.general.string = text
            out = ["status": "copied", "length": text.count]
        case "calendar_query":
            out = await MobileWebAndOs.calendarQuery(days: args["days"] as? Int ?? 7, offsetDays: args["offset_days"] as? Int ?? 0)
        case "calendar_create":
            guard let title = args["title"] as? String, let s = args["start_iso"] as? String, let e = args["end_iso"] as? String else { return nil }
            out = await MobileWebAndOs.calendarCreate(title: title, startIso: s, endIso: e,
                                                      location: args["location"] as? String ?? "",
                                                      notes: args["notes"] as? String ?? "")
        case "set_alarm_timer":
            out = await MobileWebAndOs.createReminder(title: args["title"] as? String ?? "提醒")
        case "contacts_search":
            guard let q = args["query"] as? String else { return nil }
            out = await MobileWebAndOs.contactsSearch(query: q, limit: args["limit"] as? Int ?? 10)
        case "draft_message":
            guard let ch = args["channel"] as? String, let rec = args["recipient"] as? String else { return nil }
            let body = (args["body"] as? String ?? "").addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
            let sub = (args["subject"] as? String ?? "").addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
            let link = switch ch {
            case "sms": "sms:\(rec)&body=\(body)"
            case "email": "mailto:\(rec)?subject=\(sub)&body=\(body)"
            default: "tel:\(rec)"
            }
            out = await MobileWebAndOs.openExternalURL(link)
        case "open_url":
            guard let u = args["url"] as? String else { return nil }
            out = await MobileWebAndOs.openExternalURL(u)
        case "run_shortcut":
            guard let name = args["name"] as? String else { return nil }
            out = await MobileWebAndOs.runShortcut(name: name, input: args["input"] as? String ?? "")
        case "share_content":
            out = ["status": "use_share_button", "hint": "内容已在回复中展示，可点回复下方的系统分享按钮转发。"]
        case "query_media":
            out = ["error": "use_search_photos", "hint": "在 iOS 上请使用 search_photos 查看本机相册照片。"]
        case "mcp_call":
            guard let srv = args["server"] as? String, let t = args["tool"] as? String else { return nil }
            let argsJson = args["arguments_json"] as? String ?? "{}"
            let servers = await engine.listMcpServers()
            guard let found = servers.first(where: { ($0["name"] as? String) == srv && ($0["enabled"] as? Bool ?? true) }),
                  let url = found["url"] as? String,
                  let rpc = await engine.buildMcpRpc(id: Int(Date().timeIntervalSince1970), tool: t, argumentsJson: argsJson) else {
                out = ["error": "not_found"]
                break
            }
            let token = Profiles.readSecret("mcp.\(srv)")
            out = await MobileWebAndOs.mcpRpc(url: url, token: token, payload: rpc)
        default:
            return nil
        }
        let status = out["error"] == nil ? "已完成" : "未完成"
        try await record(job.id, "\(status) · \(tool)")
        return out
    }
}
