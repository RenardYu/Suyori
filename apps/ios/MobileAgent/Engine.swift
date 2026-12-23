import Foundation

struct Snapshot {
    let tasks: [Job]
    let request: Data?
    let api: String?
}

// SQLite 和 JSON 处理在独立执行器上串行完成。
actor Engine {
    private let directory: URL

    init(directory: URL = .applicationSupportDirectory) {
        self.directory = directory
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

    func execute(_ command: Data) throws -> Snapshot {
        let (data, json) = try invoke(command)
        struct Reply: Decodable { let tasks: [Job] }
        let jobs = try JSONDecoder().decode(Reply.self, from: data).tasks
        let request = try (json?["request"] as? [String: Any]).map { try JSONSerialization.data(withJSONObject: $0) }
        return Snapshot(tasks: jobs, request: request, api: json?["api"] as? String)
    }
}
