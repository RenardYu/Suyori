import Contacts
import EventKit
import Foundation
import Photos
import UIKit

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

    func harnessStep(_ response: Data, api: String, state: [String: Any]?, planMode: Bool = false) throws -> [String: Any] {
        var command: [String: Any] = ["v": 1, "op": "harness_step", "api": api,
            "plan_mode": planMode,
            "response": try JSONSerialization.jsonObject(with: response)]
        if let state { command["state"] = state }
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let step = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              step["error"] == nil else { throw URLError(.cannotParseResponse) }
        return step
    }

    func harnessAppendBatch(
        api: String, request: [String: Any], state: [String: Any], items: [[String: Any]],
        results: [[String: Any]]
    ) throws -> [String: Any] {
        let command: [String: Any] = [
            "v": 1, "op": "harness_append_batch", "api": api, "request": request,
            "state": state, "items": items, "results": results
        ]
        let data = try JSONSerialization.data(withJSONObject: command)
        guard let result = ma_call("", String(decoding: data, as: UTF8.self)) else { throw URLError(.cannotParseResponse) }
        defer { ma_free(result) }
        guard let out = try JSONSerialization.jsonObject(with: Data(String(cString: result).utf8)) as? [String: Any],
              out["error"] == nil else { throw URLError(.cannotParseResponse) }
        return out
    }

    func setPlan(id: Int, steps: [[String: String]]) {
        let command: [String: Any] = ["v": 1, "op": "set_plan", "id": id, "steps": steps]
        if let data = try? JSONSerialization.data(withJSONObject: command) {
            _ = try? invoke(data)
        }
    }

    func recordUndo(task: Int?, thread: Int?, scope: String, action: String, path: String,
                    targetPath: String?, backupKey: String?) -> Int? {
        var command: [String: Any] = [
            "v": 1, "op": "record_undo", "scope": scope, "action": action, "path": path
        ]
        if let task { command["task"] = task }
        if let thread { command["thread"] = thread }
        if let targetPath { command["target_path"] = targetPath }
        if let backupKey { command["backup_key"] = backupKey }
        guard let data = try? JSONSerialization.data(withJSONObject: command),
              let (_, json) = try? invoke(data) else { return nil }
        return json?["id"] as? Int
    }

    func markUndone(id: Int) {
        let command: [String: Any] = ["v": 1, "op": "mark_undone", "id": id]
        if let data = try? JSONSerialization.data(withJSONObject: command) {
            _ = try? invoke(data)
        }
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

    func listMemories() -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "list_memories"]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return [] }
        return items
    }

    func upsertMemory(key: String, content: String, kind: String = "user_rule", thread: Int? = nil) -> [[String: Any]] {
        var cmd: [String: Any] = ["v": 1, "op": "upsert_memory", "key": key, "content": content, "kind": kind]
        if let thread { cmd["thread"] = thread }
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return listMemories() }
        return items
    }

    func deleteMemory(key: String) -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "delete_memory", "key": key]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return listMemories() }
        return items
    }

    func compactThread(_ thread: Int, summary: String? = nil) -> [String: Any] {
        var cmd: [String: Any] = ["v": 1, "op": "compact_thread", "thread": thread]
        if let summary, !summary.isEmpty { cmd["summary"] = summary }
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data), let json else { return ["error": "压缩失败"] }
        return json
    }

    func listSkills() -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "list_skills"]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return [] }
        return items
    }

    func loadSkill(name: String) -> [String: Any] {
        let cmd: [String: Any] = ["v": 1, "op": "load_skill", "name": name]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data), let json else { return ["error": "not_found"] }
        return json
    }

    func upsertSkill(name: String, description: String, body: String) -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "upsert_skill", "name": name, "description": description, "body": body]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return listSkills() }
        return items
    }

    func deleteSkill(name: String) -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "delete_skill", "name": name]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return listSkills() }
        return items
    }

    func listMcpServers() -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "list_mcp_servers"]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return [] }
        return items
    }

    func upsertMcpServer(name: String, url: String, tools: [[String: Any]]) -> [String: Any] {
        let cmd: [String: Any] = ["v": 1, "op": "upsert_mcp_server", "name": name, "url": url, "enabled": true, "tools": tools]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data), let json else { return ["error": "保存失败"] }
        return json
    }

    func deleteMcpServer(name: String) -> [[String: Any]] {
        let cmd: [String: Any] = ["v": 1, "op": "delete_mcp_server", "name": name]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let (_, json) = try? invoke(data),
              let items = json?["items"] as? [[String: Any]] else { return listMcpServers() }
        return items
    }

    func runDataQuery(rowsJson: String, sql: String) -> [String: Any] {
        let cmd: [String: Any] = ["v": 1, "op": "run_data_query", "rows_json": rowsJson, "sql": sql]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let raw = ma_call("", String(decoding: data, as: UTF8.self)) else { return ["error": "unavailable"] }
        defer { ma_free(raw) }
        return (try? JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String: Any]) ?? ["error": "unavailable"]
    }

    func buildMcpRpc(id: Int, tool: String, argumentsJson: String) -> [String: Any]? {
        let cmd: [String: Any] = ["v": 1, "op": "mcp_rpc_request", "id": id, "tool": tool, "arguments_json": argumentsJson]
        guard let data = try? JSONSerialization.data(withJSONObject: cmd),
              let raw = ma_call("", String(decoding: data, as: UTF8.self)) else { return nil }
        defer { ma_free(raw) }
        return try? JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String: Any]
    }
}

// P1/P2 iOS 联网、MCP、系统日历/联系人/剪贴板/快捷指令工具。
enum MobileWebAndOs {
    private static func isPublicHttps(_ raw: String) -> URL? {
        guard let url = URL(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
              url.scheme?.lowercased() == "https",
              let host = url.host?.lowercased(), !host.isEmpty, host.contains("."),
              host != "localhost", !host.hasSuffix(".local"), !host.hasSuffix(".internal"),
              !host.hasPrefix("127."), !host.hasPrefix("10."), !host.hasPrefix("192.168."),
              !host.hasPrefix("169.254.") else { return nil }
        return url
    }

    static func webFetch(_ rawUrl: String, maxChars: Int) async -> [String: Any] {
        guard let url = isPublicHttps(rawUrl) else { return ["error": "blocked_url"] }
        var req = URLRequest(url: url, timeoutInterval: 20)
        req.setValue("Suyori/0.1 (Mobile Agent)", forHTTPHeaderField: "User-Agent")
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
                return ["error": "http_error"]
            }
            let capped = data.prefix(1024 * 1024)
            let raw = String(decoding: capped, as: UTF8.self)
            let cleaned = stripHtml(raw)
            let limit = max(500, min(24000, maxChars))
            let truncated = cleaned.count > limit
            return [
                "url": rawUrl,
                "truncated": truncated,
                "total_chars": cleaned.count,
                "text": String(cleaned.prefix(limit))
            ]
        } catch {
            return ["error": "network_error"]
        }
    }

    static func webSearch(_ query: String, limit: Int) async -> [String: Any] {
        guard let encoded = query.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "https://html.duckduckgo.com/html/?q=\(encoded)") else {
            return ["error": "invalid"]
        }
        var req = URLRequest(url: url, timeoutInterval: 20)
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)", forHTTPHeaderField: "User-Agent")
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else { return ["error": "search_unavailable"] }
            let html = String(decoding: data.prefix(512 * 1024), as: UTF8.self)
            let rx = try NSRegularExpression(pattern: #"<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>"#,
                                             options: [.caseInsensitive, .dotMatchesLineSeparators])
            let ns = html as NSString
            var results = [[String: Any]]()
            for m in rx.matches(in: html, range: NSRange(location: 0, length: ns.length)).prefix(limit) {
                let rawHref = ns.substring(with: m.range(at: 1))
                let title = stripHtml(ns.substring(with: m.range(at: 2))).trimmingCharacters(in: .whitespacesAndNewlines)
                let href = decodeDdg(rawHref)
                if !title.isEmpty, href.hasPrefix("https://") {
                    results.append(["title": title, "url": href])
                }
            }
            return ["query": query, "count": results.count, "results": results]
        } catch {
            return ["error": "search_unavailable"]
        }
    }

    static func mcpRpc(url rawUrl: String, token: String?, payload: [String: Any]) async -> [String: Any] {
        guard let url = isPublicHttps(rawUrl),
              let body = try? JSONSerialization.data(withJSONObject: payload) else {
            return ["error": "blocked_url"]
        }
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json, text/event-stream", forHTTPHeaderField: "Accept")
        if let token, !token.isEmpty { req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                return ["error": "mcp_http_error"]
            }
            let text = String(decoding: data.prefix(256 * 1024), as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
            let jsonLine = text.hasPrefix("{") ? text :
                (text.components(separatedBy: "\n").last(where: { $0.hasPrefix("data:") })?.dropFirst(5).trimmingCharacters(in: .whitespaces) ?? "")
            guard let obj = try? JSONSerialization.jsonObject(with: Data(jsonLine.utf8)) as? [String: Any] else {
                return ["error": "mcp_invalid_json"]
            }
            return obj
        } catch {
            return ["error": "mcp_network_error"]
        }
    }

    static func calendarQuery(days: Int, offsetDays: Int) async -> [String: Any] {
        let store = EKEventStore()
        let granted = (try? await store.requestFullAccessToEvents()) ?? false
        guard granted else { return ["error": "no_access"] }
        let cal = Calendar.current
        let start = cal.date(byAdding: .day, value: offsetDays, to: cal.startOfDay(for: Date())) ?? Date()
        let end = cal.date(byAdding: .day, value: days, to: start) ?? start.addingTimeInterval(86400)
        let pred = store.predicateForEvents(withStart: start, end: end, calendars: nil)
        let df = DateFormatter(); df.dateFormat = "yyyy-MM-dd HH:mm"
        let events: [[String: Any]] = store.events(matching: pred).prefix(60).map {
            ["title": $0.title ?? "", "start": df.string(from: $0.startDate), "end": df.string(from: $0.endDate), "location": $0.location ?? ""]
        }
        return ["count": events.count, "events": events]
    }

    static func calendarCreate(title: String, startIso: String, endIso: String, location: String, notes: String) async -> [String: Any] {
        let store = EKEventStore()
        let granted = (try? await store.requestFullAccessToEvents()) ?? false
        guard granted else { return ["error": "no_access"] }
        guard let startDate = parseDate(startIso) else { return ["error": "invalid_start_time"] }
        let endDate = parseDate(endIso) ?? startDate.addingTimeInterval(3600)
        let ev = EKEvent(eventStore: store)
        ev.title = title; ev.startDate = startDate; ev.endDate = endDate
        ev.location = location.isEmpty ? nil : location
        ev.notes = notes.isEmpty ? nil : notes
        ev.calendar = store.defaultCalendarForNewEvents
        do {
            try store.save(ev, span: .thisEvent)
            return ["status": "created", "title": title]
        } catch {
            return ["error": "unavailable"]
        }
    }

    static func createReminder(title: String) async -> [String: Any] {
        let store = EKEventStore()
        let granted = (try? await store.requestFullAccessToReminders()) ?? false
        guard granted else { return ["error": "no_access"] }
        let rem = EKReminder(eventStore: store)
        rem.title = title.isEmpty ? "提醒" : title
        rem.calendar = store.defaultCalendarForNewReminders()
        do {
            try store.save(rem, commit: true)
            return ["status": "created", "title": rem.title ?? ""]
        } catch {
            return ["error": "unavailable"]
        }
    }

    static func contactsSearch(query: String, limit: Int) async -> [String: Any] {
        let store = CNContactStore()
        let granted = (try? await store.requestAccess(for: .contacts)) ?? false
        guard granted else { return ["error": "no_access"] }
        let keys: [CNKeyDescriptor] = [CNContactGivenNameKey as CNKeyDescriptor, CNContactFamilyNameKey as CNKeyDescriptor, CNContactPhoneNumbersKey as CNKeyDescriptor]
        let pred = CNContact.predicateForContacts(matchingName: query)
        let found = (try? store.unifiedContacts(matching: pred, keysToFetch: keys)) ?? []
        let arr: [[String: Any]] = found.prefix(limit).map { c in
            let name = "\(c.familyName)\(c.givenName)".trimmingCharacters(in: .whitespaces)
            let phone = c.phoneNumbers.first?.value.stringValue ?? ""
            return ["name": name, "phone": phone]
        }
        return ["count": arr.count, "contacts": arr]
    }

    @MainActor
    static func openExternalURL(_ urlString: String) async -> [String: Any] {
        guard let url = URL(string: urlString) else { return ["error": "invalid"] }
        let ok = await UIApplication.shared.open(url)
        return ok ? ["status": "opened"] : ["error": "no_app"]
    }

    @MainActor
    static func runShortcut(name: String, input: String) async -> [String: Any] {
        guard let n = name.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) else { return ["error": "invalid"] }
        var link = "shortcuts://run-shortcut?name=\(n)"
        if !input.isEmpty, let inp = input.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
            link += "&input=text&text=\(inp)"
        }
        return await openExternalURL(link)
    }

    private static func parseDate(_ iso: String) -> Date? {
        let clean = iso.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: " ", with: "T")
        if let d = ISO8601DateFormatter().date(from: clean) { return d }
        let df = DateFormatter(); df.locale = Locale(identifier: "en_US_POSIX")
        for fmt in ["yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd"] {
            df.dateFormat = fmt
            if let d = df.date(from: clean) { return d }
        }
        return nil
    }

    private static func decodeDdg(_ raw: String) -> String {
        if let range = raw.range(of: "uddg=") {
            let tail = String(raw[range.upperBound...]).components(separatedBy: "&").first ?? raw
            return tail.removingPercentEncoding ?? raw
        }
        return raw.hasPrefix("//") ? "https:" + raw : raw
    }

    private static func stripHtml(_ html: String) -> String {
        var s = html
        for tag in ["script", "style", "noscript", "svg", "nav", "footer", "header"] {
            s = s.replacingOccurrences(of: "<\(tag)[^>]*>.*?</\(tag)>", with: " ", options: [.regularExpression, .caseInsensitive])
        }
        s = s.replacingOccurrences(of: "<[^>]+>", with: "\n", options: .regularExpression)
        s = s.replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&nbsp;", with: " ")
        return s.components(separatedBy: .newlines).map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }.joined(separator: "\n")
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
