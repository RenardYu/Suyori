import Foundation

// 导入时只生成本机快照，点发送才归档并组装本轮请求。
struct Attachment: Identifiable {
    let id = UUID()
    let name: String
    let mime: String
    let data: Data
    static let limit = 8 * 1024 * 1024

    enum Problem: LocalizedError {
        case limit, format, name
        var errorDescription: String? {
            switch self {
            case .limit: "每条消息最多 4 个文件，合计不能超过 8 MiB。"
            case .format: "请选择 128 KiB 以内的 UTF-8 文本、PNG、JPG、WebP 或 PDF。"
            case .name: "请检查附件名称。"
            }
        }
    }

    init(name: String, data: Data) throws {
        guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              name.utf8.count <= 200, name != ".", name != "..",
              name.rangeOfCharacter(from: CharacterSet(charactersIn: "/\\:").union(.controlCharacters)) == nil else {
            throw Problem.name
        }
        guard data.count <= Self.limit else { throw Problem.limit }
        self.name = name
        self.data = data
        if data.starts(with: "%PDF-".utf8) { mime = "application/pdf" }
        else if data.starts(with: [255, 216, 255]) { mime = "image/jpeg" }
        else if data.starts(with: [137, 80, 78, 71, 13, 10, 26, 10]) { mime = "image/png" }
        else if data.starts(with: "RIFF".utf8), data.dropFirst(8).starts(with: "WEBP".utf8) { mime = "image/webp" }
        else {
            guard data.count <= 131072, !data.contains(0), String(data: data, encoding: .utf8) != nil else {
                throw Problem.format
            }
            mime = "text/plain"
        }
    }

    static func pick(_ urls: [URL], existing: [Attachment]) throws -> [Attachment] {
        guard urls.count + existing.count <= 4 else { throw Problem.limit }
        var remaining = limit - existing.reduce(0) { $0 + $1.data.count }
        return try urls.map { url in
            let granted = url.startAccessingSecurityScopedResource()
            defer { if granted { url.stopAccessingSecurityScopedResource() } }
            var error: NSError?
            var result: Result<Data, Error>?
            NSFileCoordinator().coordinate(readingItemAt: url, error: &error) { file in
                result = Result {
                    let info = try file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
                    guard info.isRegularFile == true, info.isSymbolicLink == false else { throw Problem.format }
                    let handle = try FileHandle(forReadingFrom: file)
                    defer { try? handle.close() }
                    var data = Data()
                    while let chunk = try handle.read(upToCount: min(65536, remaining + 1)), !chunk.isEmpty {
                        remaining -= chunk.count
                        guard remaining >= 0 else { throw Problem.limit }
                        data.append(chunk)
                    }
                    return data
                }
            }
            if let error { throw error }
            guard let result else { throw CocoaError(.fileReadUnknown) }
            return try Attachment(name: url.lastPathComponent, data: result.get())
        }
    }

    func part(responses: Bool) -> [String: Any] {
        if mime == "text/plain" {
            return ["type": responses ? "input_text" : "text", "text": "附件「" + name + "」\n" + String(decoding: data, as: UTF8.self)]
        }
        let url = "data:" + mime + ";base64," + data.base64EncodedString()
        if mime == "application/pdf" {
            if responses { return ["type": "input_file", "filename": name, "file_data": url] }
            return ["type": "file", "file": ["filename": name, "file_data": url]]
        }
        if responses { return ["type": "input_image", "image_url": url] }
        return ["type": "image_url", "image_url": ["url": url]]
    }

    static func inserting(_ files: [Attachment], into body: Data, api: String) throws -> Data {
        guard !files.isEmpty else { return body }
        let responses = api == "responses"
        let key = responses ? "input" : "messages"
        guard var request = try JSONSerialization.jsonObject(with: body) as? [String: Any],
              var messages = request[key] as? [[String: Any]], var user = messages.popLast(),
              user["role"] as? String == "user", let text = user["content"] as? String else {
            throw URLError(.cannotParseResponse)
        }
        let parts: [[String: Any]] = [["type": responses ? "input_text" : "text", "text": text]]
        user["content"] = parts + files.map { $0.part(responses: responses) }
        messages.append(user)
        request[key] = messages
        return try JSONSerialization.data(withJSONObject: request)
    }
}
