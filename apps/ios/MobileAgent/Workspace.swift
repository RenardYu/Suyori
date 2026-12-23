import Foundation
import SwiftUI

struct Job: Decodable, Identifiable {
    let id, thread: Int
    let title: String
    let provider: String?
    let goal, model, status, text: String
    let kind: ActivityKind
    let created: TimeInterval
    let failure: String?

    var active: Bool { status == "planning" || status == "review" }
    var label: String {
        switch status {
        case "planning": return kind == .chat ? "回复中" : "规划中"
        case "review": return "等待确认"
        case "saved": return kind == .chat ? "已回复" : "已保存"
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
        guard !busy, !waiting || op == "cancel" else { return }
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
                if kind == .chat && provider == nil {
                    error = "聊天需要选择联网模型"
                    return
                }
                if let current { command["thread"] = current }
                if let active { command["replace"] = active.id }
                command["kind"] = kind.rawValue
                command["goal"] = goal
                command["model"] = provider?.model ?? ""
                if let provider {
                    // 点击发送只授权本次模型请求，清单依然要单独审阅。
                    command["grant"] = "once"
                    command["stream"] = true
                    command["provider"] = provider.rawValue
                    token = Profiles.read(provider)
                    guard token != nil else {
                        error = "无法读取密钥，请重新配置 \(provider.label)"
                        return
                    }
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
            if op == "cancel" { network?.cancel(); waiting = false }
            preview = ""
            if op == "clear" {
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
                network = Task {
                    var response: Data?
                    var failure: [String: Any]?
                    do {
                        let endpoint = try provider.taskURL(api: snapshot.api)
                        response = try await transport(endpoint, token, body) { [self] seq, frame in
                            try Task.checkCancellation()
                            let event = try await engine.receive(job.id, seq: seq, frame: frame)
                            if let text = event.preview, active?.id == job.id { preview = text }
                            return event.finished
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
