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
    private var last = [ActivityKind: Int]()
    var input: String {
        get { drafts[draftKey] ?? "" }
        set { drafts[draftKey] = newValue }
    }
    @Published private(set) var configured = Provider.allCases.filter(Profiles.has)
    @Published private(set) var selected: Provider?
    @Published private(set) var mode = AccessMode.restore(UserDefaults.standard.string(forKey: "access"))
    @Published var sharing = UserDefaults.standard.object(forKey: "sharing") as? Bool ?? true {
        didSet { UserDefaults.standard.set(sharing, forKey: "sharing") }
    }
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
    var effective: Provider? { mode == .local ? nil : selected }
    var cloud: Bool { effective != nil }

    func open(_ job: Job?, kind: ActivityKind? = nil) {
        guard !busy else { return }
        current = job?.thread
        self.kind = job?.kind ?? kind ?? self.kind
        last[self.kind] = current
    }

    func switchTab(_ type: ActivityKind) {
        let job = active?.kind == type ? active : tasks.first { $0.kind == type && $0.thread == last[type] }
        open(job, kind: type)
    }

    func earlier(thread: Int, before: Int) async throws -> [Job] {
        let command: [String: Any] = ["v": 1, "op": "history", "thread": thread, "before": before]
        let data = try JSONSerialization.data(withJSONObject: command)
        return try await engine.execute(data).tasks
    }

    func setAccess(_ option: AccessMode) {
        guard !busy, !waiting else { return }
        mode = option
        UserDefaults.standard.set(option.rawValue, forKey: "access")
    }

    typealias Transport = (URL, String, Data?, ((Int, String) async throws -> Bool)?) async throws -> Data
    private let transport: Transport
    private let engine: Engine

    init(engine: Engine = Engine(), transport: @escaping Transport = requestData) {
        self.engine = engine
        self.transport = transport
        selected = configured.first { $0.rawValue == UserDefaults.standard.string(forKey: "provider") }
    }

    func select(_ provider: Provider?) {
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
    @Published var folder: LocalFolder?
    @Published private(set) var prompt: FilePrompt?
    @Published private(set) var writing = false
    private var decision: CheckedContinuation<LocalFolder?, Never>?

    func resolve(_ request: FilePrompt, allow: Bool) {
        guard request.id == prompt?.id, !busy, waiting, !allow || folder != nil else { return }
        writing = request.create
        prompt = nil
        decision?.resume(returning: allow ? folder : nil)
        decision = nil
    }

    @Published var error: String?
    @Published var busy = false
    @Published var waiting = false
    private var network: Task<Void, Never>?

    var active: Job? { tasks.first(where: \.active) }
    var ready: Bool { !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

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
                command["goal"] = goal
                command["model"] = provider.model
                command["grant"] = "once"
                command[kind == .chat ? "stream" : "agent"] = true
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
                last.removeAll()
                current = active?.thread
                if let active { kind = active.kind }
            }
            if op == "start" || (op == "list" && current == nil && active != nil) {
                let remaining = op == "start" && input != goal ? input : ""
                if op == "start" { drafts[draftKey] = nil }
                current = tasks.first?.thread
                kind = tasks.first?.kind ?? .work
                last[kind] = current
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
                        if job.kind == .work {
                            response = try await agent(job, provider, endpoint, token, body, api: snapshot.api ?? "")
                        } else {
                            response = try await transport(endpoint, token, body) { [self] seq, frame in
                                try Task.checkCancellation()
                                let event = try await engine.receive(job.id, seq: seq, frame: frame)
                                if let text = event.preview, active?.id == job.id { update(text) }
                                return event.finished
                            }
                        }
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
                  let action = step["name"] as? String, ["list_files","read_text_file","create_text_file"].contains(action),
                  let args = step["args"] as? [String: String],
                  let items = step["items"] as? [[String: Any]] else { throw invalid }
            let name = args["name"] ?? ""
            guard actions.insert(action + "/" + name).inserted else { throw invalid }
            let question = FilePrompt(action: action, name: name, content: args["content"] ?? "", provider: provider)
            let selected = await withCheckedContinuation { continuation in
                prompt = question
                decision = continuation
            }
            try Task.checkCancellation()
            if question.create {
                var status = "denied"
                if let selected {
                    status = await Task.detached {
                        (try? selected.create(name, content: question.content)) ?? "unverified"
                    }.value
                }
                let result = ["denied": "已拒绝", "exists": "已跳过", "created": "已完成"][status] ?? "未完成"
                try await record(job.id, result + " · " + question.label)
                let command: [String: Any] = ["v": 1, "op": "file_result", "id": job.id, "name": name, "status": status]
                _ = try await engine.execute(JSONSerialization.data(withJSONObject: command))
                return Data()
            }
            var receipt: [String: Any] = ["error": "permission_denied"]
            if let selected {
                do {
                    if action == "list_files" {
                        let files = try await Task.detached { try selected.entries() }.value
                        receipt = ["entries": files.prefix(100).map { ["name": $0.name, "directory": $0.directory] as [String: Any] },
                                   "truncated": files.count > 100]
                    } else {
                        receipt = ["text": try await Task.detached { try selected.read(name) }.value]
                    }
                } catch { receipt = ["error": "unavailable"] }
            }
            try Task.checkCancellation()
            let status = selected == nil ? "已拒绝" : (receipt["error"] == nil ? "已完成" : "未完成")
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
