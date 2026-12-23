import Foundation

struct ServiceError: LocalizedError {
    let status: Int
    private let reason: String?

    init(status: Int, body: Data? = nil) {
        self.status = status
        let json = body.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
        let detail = json?["error"] as? [String: Any]
        switch detail?["code"] as? String {
        case "insufficient_quota": reason = "quota"
        case "model_not_found": reason = "model"
        default:
            let conflict = detail?["param"] as? String == "reasoning_effort" ||
                (detail?["message"] as? String)?.contains("reasoning_effort") == true
            reason = conflict ? "reasoning" : nil
        }
    }

    var diagnostic: [String: Any] {
        guard (100...599).contains(status) else { return ["kind": "network"] }
        var result: [String: Any] = ["kind": "http", "status": status]
        if let reason { result["reason"] = reason }
        return result
    }

    var errorDescription: String? {
        switch status {
        case 0: return "无法读取已保存的密钥，请重新填写。"
        case 401: return "API Key 无效，请检查后再试。"
        case 403: return "当前密钥没有读取模型列表的权限。"
        case 429: return "请求过于频繁，请稍后重试。"
        default: return "服务暂时不可用，请稍后重试。"
        }
    }
}

enum ModelCatalog {
    private struct Page: Decodable {
        struct Entry: Decodable {
            let id: String?
            let input_modalities, output_modalities: [String]?
        }
        let data: [Entry]
        let has_more: Bool?
        let last_id: String?
    }

    private static let nonChat = ["embedding", "moderation", "whisper", "dall-e", "tts", "transcribe",
                                  "realtime", "gpt-live-", "davinci", "babbage", "instruct", "audio", "image", "sora", "search-preview",
                                  "deep-research", "codex", "computer-use"]

    static func valid(_ id: String) -> Bool {
        (1...100).contains(id.utf8.count) && id.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func load(_ provider: Provider, draft: String) async throws -> [String] {
        guard let token = draft.isEmpty ? Profiles.read(provider) : draft else { throw ServiceError(status: 0) }
        return try await fetch(provider) { try await requestData($0, key: token) }
    }

    static func fetch(_ provider: Provider, get: (URL) async throws -> Data) async throws -> [String] {
        var models = [String]()
        var seen = Set<String>()
        var cursors = Set<String>()
        var cursor: String?
        for _ in 0..<20 {
            try Task.checkCancellation()
            // 分页只接收游标，不跟随响应中的地址。
            var url = provider.modelsURL
            if provider == .openai {
                url.append(queryItems: [URLQueryItem(name: "limit", value: "500")])
                if let cursor { url.append(queryItems: [URLQueryItem(name: "after", value: cursor)]) }
            }
            let bytes = try await get(url)
            let page = try JSONDecoder().decode(Page.self, from: bytes)
            for entry in page.data {
                guard let id = entry.id, valid(id),
                      entry.input_modalities?.contains("text") != false,
                      entry.output_modalities?.contains("text") != false else { continue }
                if provider == .openai && nonChat.contains(where: { id.lowercased().contains($0) }) { continue }
                if seen.insert(id).inserted { models.append(id) }
            }
            if provider != .openai || page.has_more != true {
                func rank(_ id: String) -> Int {
                    if id == provider.defaultModel { return 0 }
                    return id.contains("healthcare") || id.hasPrefix("ft:") ? 2 : 1
                }
                return models.sorted { rank($0) < rank($1) }
            }
            guard let next = page.last_id, !next.isEmpty, next.utf8.count <= 512,
                  cursors.insert(next).inserted else { throw URLError(.cannotParseResponse) }
            cursor = next
        }
        throw URLError(.dataLengthExceedsMaximum)
    }
}
