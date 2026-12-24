import Foundation

struct Snapshot {
    let tasks: [Job]
    let request: Data?
    let api: String?
}

// SQLite 和 JSON 处理在独立执行器上串行完成。
actor Engine {
    private let directory: URL
    nonisolated let defaultFolder: LocalFolder

    init(directory: URL = .applicationSupportDirectory) {
        self.directory = directory
        self.defaultFolder = LocalFolder(appDirectory: directory)
    }

    private func invoke(_ command: Data) throws -> (Data, [String: Any]?) {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var db = directory.appending(path: "agent.sqlite")
        guard let result = ma_call(db.path, String(decoding: command, as: UTF8.self)) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        defer { ma_free(result) }
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try db.setResourceValues(flags)
        let data = Data(String(cString: result).utf8)
        let json = try JSONSerialization.jsonObject(with: data) as? [String: Any]
        if let message = json?["error"] as? String {
            throw NSError(domain: "Core", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
        }
        return (data, json)
    }

    struct Event: Decodable {
        let finished: Bool
        let preview: String?
    }

    func receive(_ id: Int, seq: Int, frame: String) throws -> Event {
        let command: [String: Any] = ["v": 1, "op": "event", "id": id, "seq": seq, "frame": frame]
        let (data, _) = try invoke(JSONSerialization.data(withJSONObject: command))
        return try JSONDecoder().decode(Event.self, from: data)
    }

    func archive(_ attachments: [Attachment], turn: Int, body: Data, api: String) throws -> Data {
        guard !attachments.isEmpty else { return body }
        var base = directory.appending(path: "attachments", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try base.setResourceValues(flags)
        for file in attachments {
            let folder = base.appending(path: String(turn)).appending(path: file.id.uuidString)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try file.data.write(to: folder.appending(component: file.name), options: .withoutOverwriting)
        }
        return try Attachment.inserting(attachments, into: body, api: api)
    }

    func clearAttachments() throws {
        let base = directory.appending(path: "attachments")
        if FileManager.default.fileExists(atPath: base.path) { try FileManager.default.removeItem(at: base) }
    }

    func execute(_ command: Data) throws -> Snapshot {
        let (data, json) = try invoke(command)
        struct Reply: Decodable { let tasks: [Job] }
        let jobs = try JSONDecoder().decode(Reply.self, from: data).tasks
        let request = try (json?["request"] as? [String: Any]).map { try JSONSerialization.data(withJSONObject: $0) }
        return Snapshot(tasks: jobs, request: request, api: json?["api"] as? String)
    }
}

extension Engine {
    func progress(id: Int, index: Int, line: ActivityLine) throws {
        let command: [String: Any] = ["v": 1, "op": "progress", "id": id, "index": index,
                                      "text": line.text, "label": line.label]
        let (_, reply) = try invoke(JSONSerialization.data(withJSONObject: command))
        guard reply?["recorded"] as? Bool == true else { throw URLError(.cannotParseResponse) }
    }

    func inspect(_ response: Data, api: String) throws -> [String: Any] {
        let command: [String: Any] = ["v": 1, "op": "inspect", "api": api,
            "response": try JSONSerialization.jsonObject(with: response)]
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let step = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              step["error"] == nil else { throw URLError(.cannotParseResponse) }
        return step
    }

    func harnessStep(_ response: Data, api: String, state: [String: Any]?) throws -> [String: Any] {
        var command: [String: Any] = ["v": 1, "op": "harness_step", "api": api,
            "response": try JSONSerialization.jsonObject(with: response)]
        if let state { command["state"] = state }
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let step = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              step["error"] == nil else { throw URLError(.cannotParseResponse) }
        return step
    }

    func harnessAppend(
        api: String, request: [String: Any], state: [String: Any], items: [[String: Any]],
        callId: String, name: String, receipt: [String: Any]
    ) throws -> [String: Any] {
        let command: [String: Any] = [
            "v": 1, "op": "harness_append", "api": api, "request": request,
            "state": state, "items": items, "callId": callId, "name": name, "receipt": receipt
        ]
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let out = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              out["error"] == nil else { throw URLError(.cannotParseResponse) }
        return out
    }

    func logEvent(category: String, summary: String, level: String = "info",
                  thread: Int? = nil, task: Int? = nil, detail: [String: Any] = [:]) {
        var command: [String: Any] = [
            "v": 1, "op": "log_event", "category": category,
            "level": level, "summary": summary, "detail": detail
        ]
        if let thread { command["thread"] = thread }
        if let task { command["task"] = task }
        if let data = try? JSONSerialization.data(withJSONObject: command) {
            _ = try? invoke(data)
        }
    }

    func exportLogs(thread: Int? = nil, limit: Int = 300) throws -> String {
        var command: [String: Any] = ["v": 1, "op": "export_logs", "limit": limit]
        if let thread { command["thread"] = thread }
        let (_, json) = try invoke(JSONSerialization.data(withJSONObject: command))
        guard let report = json?["report"] as? String else { throw URLError(.cannotParseResponse) }
        return report
    }
}

// 工具推理的分片在内存中拼接。每次请求重置序号，只把公开正文给界面。
actor WorkStream {
    let api: String
    private var state: [String: Any]?
    private var text = ""
    private(set) var response: Data?
    init(api: String) { self.api = api }

    func receive(_ seq: Int, _ frame: String, update: @MainActor (String) -> Void) async throws -> Bool {
        var command: [String: Any] = ["v": 1, "op": "agent_frame", "api": api, "seq": seq, "frame": frame]
        if let state { command["state"] = state }
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let event = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              event["error"] == nil else { throw URLError(.cannotParseResponse) }
        state = event["state"] as? [String: Any]
        if let delta = event["delta"] as? String, !delta.isEmpty {
            text += delta
            guard text.utf8.count <= 65536 else { throw URLError(.dataLengthExceedsMaximum) }
            await update(text)
        }
        if let object = event["response"] {
            response = try JSONSerialization.data(withJSONObject: object)
            return true
        }
        return false
    }
}
