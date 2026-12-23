import Foundation
import Security

enum Provider: String, CaseIterable, Identifiable {
    case openai, deepseek
    var id: String { rawValue }
    var label: String { self == .openai ? "ChatGPT" : "DeepSeek" }
    var defaultModel: String { self == .openai ? "gpt-5.4-mini" : "deepseek-flash" }
    var endpoint: URL {
        URL(string: self == .openai ? "https://api.openai.com/v1/chat/completions" :
            "https://api.deepseek.com/chat/completions")!
    }
    func taskURL(api: String?) throws -> URL {
        switch (self, api) {
        case (_, "chat"): return endpoint
        case (.openai, "responses"): return URL(string: "https://api.openai.com/v1/responses")!
        default: throw URLError(.unsupportedURL)
        }
    }
    var modelPreference: String { "model." + rawValue }
    var model: String { UserDefaults.standard.string(forKey: modelPreference) ?? defaultModel }
    var modelsURL: URL {
        endpoint.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("models")
    }
    var keyPage: URL {
        URL(string: self == .openai ? "https://platform.openai.com/api-keys" :
            "https://platform.deepseek.com/api_keys")!
    }
}

enum Profiles {
    private static let service = "dev.mobileagent.profiles"
    private static func query(_ provider: Provider) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: provider.rawValue]
    }

    static func has(_ provider: Provider) -> Bool {
        SecItemCopyMatching(query(provider) as CFDictionary, nil) == errSecSuccess
    }

    // 仅在用户主动查询模型或提交任务时读取密钥。
    static func read(_ provider: Provider) -> String? {
        var spec = query(provider)
        spec[kSecReturnData as String] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(spec as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func save(_ token: String, for provider: Provider) -> Bool {
        guard !token.isEmpty, token.utf8.allSatisfy({ (33...126).contains($0) }) else { return false }
        let spec = query(provider)
        let values: [String: Any] = [
            kSecValueData as String: Data(token.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        ]
        let status = SecItemUpdate(spec as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            return SecItemAdd(spec.merging(values) { _, new in new } as CFDictionary, nil) == errSecSuccess
        }
        return status == errSecSuccess
    }

    static func remove(_ provider: Provider) -> Bool {
        let status = SecItemDelete(query(provider) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}
