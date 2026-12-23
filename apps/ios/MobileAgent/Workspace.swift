import Foundation
import SwiftUI

struct ActivityLine: Codable {
    let text, label: String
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
        if current != job?.thread { mode = .ask }
        current = job?.thread
        kind = job?.kind ?? .work
    }

    func earlier(thread: Int, before: Int) async throws -> [Job] {
        let command: [String: Any] = ["v": 1, "op": "history", "thread": thread, "before": before]
        let data = try JSONSerialization.data(withJSONObject: command)
        return try await engine.execute(data).tasks
    }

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
        set {
            let selecting = prompt != nil || searchPrompt?.action.photos == false
            guard !busy, !writing, !waiting || (selecting && active?.thread == current) else { return }
            if folder != newValue { mode = .ask }
            folders[draftKey] = newValue == engine.defaultFolder ? nil : newValue
            if let search = searchPrompt, search.hits != nil, search.folder != newValue {
                resolveSearch(search, allow: false)
            }
        }
    }

    func resetFolder() { folder = engine.defaultFolder }
    @Published private(set) var searchPrompt: SearchPrompt?
    private var searchDecision: CheckedContinuation<Set<Int>?, Never>?

    func resolveSearch(_ request: SearchPrompt, allow: Bool, selected: Set<Int> = []) {
        guard request.id == searchPrompt?.id, active?.thread == current, !busy, waiting, !writing else { return }
        if allow, let hits = request.hits {
            guard hits.accepts(selected), request.action.photos || request.folder == folder else { return }
            writing = true
        }
        searchPrompt = nil
        searchDecision?.resume(returning: allow ? selected : nil)
        searchDecision = nil
    }

    @Published private(set) var prompt: FilePrompt?
    @Published private(set) var writing = false
    private struct Approval {
        let folder: LocalFolder
        var review: LocalFolder.Review?
        var destination: LocalFolder?
    }
    private var decision: CheckedContinuation<Approval?, Never>?

    func resolve(_ request: FilePrompt, allow: Bool, review: LocalFolder.Review? = nil,
                 destination: LocalFolder? = nil) {
        guard request.id == prompt?.id, active?.thread == current, !busy, waiting else { return }
        var approval: Approval?
        if allow {
            guard !request.action.existing || review?.source == folder,
                  request.action != .move || destination != nil else { return }
            approval = Approval(folder: folder, review: review, destination: destination)
        }
        writing = request.action.writes
        prompt = nil
        decision?.resume(returning: approval)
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
                command["platform"] = "ios"
                command["provider"] = provider.rawValue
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
                decision?.resume(returning: nil)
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
                begin(job.id)
                network = Task {
                    var response: Data?
                    var failure: [String: Any]?
                    do {
                        let endpoint = try provider.taskURL(api: snapshot.api)
                        let api = snapshot.api ?? ""
                        let attached = try await engine.archive(files, turn: job.id, body: body, api: api)
                        try Task.checkCancellation()
                        response = try await agent(job, provider, endpoint, token, attached, api: api)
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

    private func search(_ action: LocalSearch, job: Job, provider: Provider) async throws -> Data {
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
            let command: [String: Any] = ["v": 1, "op": "search_result", "id": job.id, "photos": action.photos,
                                          "status": status, "count": count, "partial": partial]
            _ = try await engine.execute(JSONSerialization.data(withJSONObject: command))
            return Data()
        }

        while true {
            if current != job.thread || mode != .full {
                guard try await ask(SearchPrompt(action: action, folder: folder, hits: nil)) != nil else {
                    return try await finish("denied")
                }
            }
            // 等待授权时可能切换会话，不能借用其他会话的工作区。
            guard current == job.thread else { return try await finish("denied") }
            let root = folder
            let hits: SearchHits
            do { hits = try await action.find(in: root, provider: provider) }
            catch is CancellationError { throw CancellationError() }
            catch CocoaError.fileReadNoPermission { return try await finish("no_access") }
            catch { return try await finish("unavailable") }
            if action.photos && hits.count == 0 { return try await finish("viewed", partial: hits.partial) }
            let review = SearchPrompt(action: action, folder: root, hits: hits)
            let chosen = try await ask(review)
            if !action.photos && folder != root { continue }
            guard let chosen else { return try await finish("viewed", count: hits.count, partial: hits.partial) }
            let status = await hits.delete(chosen, provider: provider)
            return try await finish(status, count: status == "deleted" ? chosen.count : 0)
        }
    }

    private func agent(_ job: Job, _ provider: Provider, _ endpoint: URL, _ token: String, _ body: Data, api: String) async throws -> Data {
        let responses = api == "responses"
        let key = responses ? "input" : "messages"
        let invalid = URLError(.cannotParseResponse)
        guard var request = try JSONSerialization.jsonObject(with: body) as? [String: Any],
              var input = request[key] as? [[String: Any]] else { throw invalid }
        var calls = Set<String>()
        var actions = Set<String>()
        while true {
            try Task.checkCancellation()
            let stream = WorkStream(api: api)
            let raw = try await transport(endpoint, token, JSONSerialization.data(withJSONObject: request)) { [self] seq, frame in
                try Task.checkCancellation()
                return try await stream.receive(seq, frame) { text in
                    if active?.id == job.id { update(text) }
                }
            }
            let data = await stream.response ?? raw
            let step = try await engine.inspect(data, api: api)
            try Task.checkCancellation()
            let final = request["tool_choice"] as? String == "none"
            if step["done"] as? Bool == true {
                guard !final || step["question"] as? Bool != true else { throw invalid }
                return data
            }
            guard !final, active?.id == job.id, !busy, waiting,
                  let call = step["callId"] as? String, calls.insert(call).inserted, calls.count <= 3,
                  let tool = step["name"] as? String, let rawArgs = step["args"] as? [String: Any] else { throw invalid }
            if let action = LocalSearch(tool: tool, args: rawArgs) {
                return try await search(action, job: job, provider: provider)
            }
            guard let action = FileAction(rawValue: tool),
                  let args = step["args"] as? [String: String],
                  let items = step["items"] as? [[String: Any]] else { throw invalid }
            let name = args["name"] ?? ""
            guard actions.insert(tool + "/" + name).inserted else { throw invalid }
            let question = FilePrompt(action: action, name: name, content: args["content"] ?? "", provider: provider)
            let approval: Approval?
            if current == job.thread, mode.allows(action) {
                approval = Approval(folder: folder)
                writing = action.writes
            } else {
                approval = await withCheckedContinuation { continuation in
                    prompt = question
                    decision = continuation
                }
            }
            try Task.checkCancellation()
            if action.writes {
                var status = "denied"
                if let approval {
                    status = await Task.detached {
                        do {
                            if action == .create {
                                return try approval.folder.create(name, content: question.content)
                            }
                            guard let review = approval.review else { return "denied" }
                            return try approval.folder.change(question, review: review, destination: approval.destination)
                        } catch { return "unverified" }
                    }.value
                }
                let result: String
                switch status {
                case "created", "overwritten", "moved", "deleted": result = "已完成"
                case "denied": result = "已拒绝"
                case "exists", "changed": result = "已跳过"
                default: result = "未完成"
                }
                try await record(job.id, result + " · " + question.label)
                let command: [String: Any] = ["v": 1, "op": "file_result", "id": job.id, "name": name, "status": status]
                _ = try await engine.execute(JSONSerialization.data(withJSONObject: command))
                return Data()
            }
            var receipt: [String: Any] = ["error": "permission_denied"]
            if let selected = approval?.folder {
                do {
                    if action == .list {
                        let files = try await Task.detached { try selected.entries() }.value
                        receipt = ["entries": files.prefix(100).map { ["name": $0.name, "directory": $0.directory] as [String: Any] },
                                   "truncated": files.count > 100]
                    } else {
                        receipt = ["text": try await Task.detached { try selected.read(name) }.value]
                    }
                } catch { receipt = ["error": "unavailable"] }
            }
            try Task.checkCancellation()
            let status = approval == nil ? "已拒绝" : (receipt["error"] == nil ? "已完成" : "未完成")
            try await record(job.id, status + " · " + question.label)
            let output = String(decoding: try JSONSerialization.data(withJSONObject: receipt), as: UTF8.self)
            input.append(contentsOf: items)
            input.append(responses ? ["type":"function_call_output", "call_id":call, "output":output]
                                   : ["role":"tool", "tool_call_id":call, "content":output])
            request[key] = input
            if calls.count == 3 || receipt["error"] != nil { request["tool_choice"] = "none" }
        }
    }
}
