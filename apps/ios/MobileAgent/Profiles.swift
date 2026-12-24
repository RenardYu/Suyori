import Foundation
import Security

enum Provider: String, CaseIterable, Identifiable {
    case openai, deepseek, custom
    var id: String { rawValue }
    var label: String {
        switch self {
        case .openai: "ChatGPT"
        case .deepseek: "DeepSeek"
        case .custom: "自定义兼容"
        }
    }
    var defaultModel: String {
        switch self {
        case .openai: "gpt-5.4-mini"
        case .deepseek: "deepseek-flash"
        case .custom: "gpt-4o-mini"
        }
    }
    static let customBaseURLKey = "custom.base_url"
    static var customBaseURL: String {
        UserDefaults.standard.string(forKey: customBaseURLKey) ?? "https://api.openai.com/v1"
    }
    var endpoint: URL {
        switch self {
        case .openai: return URL(string: "https://api.openai.com/v1/chat/completions")!
        case .deepseek: return URL(string: "https://api.deepseek.com/chat/completions")!
        case .custom:
            let base = Self.customBaseURL.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            let full = base.hasSuffix("/chat/completions") ? base : base + "/chat/completions"
            return URL(string: full) ?? URL(string: "https://api.openai.com/v1/chat/completions")!
        }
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
        switch self {
        case .openai: return URL(string: "https://platform.openai.com/api-keys")!
        case .deepseek: return URL(string: "https://platform.deepseek.com/api_keys")!
        case .custom: return URL(string: "https://openrouter.ai/keys")!
        }
    }
}

enum Profiles {
    private static let service = "dev.suyori.profiles"
    private static func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }
    private static func query(_ provider: Provider) -> [String: Any] { query(provider.rawValue) }

    static func has(_ provider: Provider) -> Bool {
        SecItemCopyMatching(query(provider) as CFDictionary, nil) == errSecSuccess
    }

    // 仅在用户主动查询模型或提交任务时读取密钥。
    static func read(_ provider: Provider) -> String? { readSecret(provider.rawValue) }

    static func readSecret(_ slot: String) -> String? {
        var spec = query(slot)
        spec[kSecReturnData as String] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(spec as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func saveSecret(_ secret: String, for slot: String) -> Bool {
        guard !secret.isEmpty else { return false }
        let spec = query(slot)
        let values: [String: Any] = [
            kSecValueData as String: Data(secret.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        ]
        let status = SecItemUpdate(spec as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            return SecItemAdd(spec.merging(values) { _, new in new } as CFDictionary, nil) == errSecSuccess
        }
        return status == errSecSuccess
    }

    static func removeSecret(_ slot: String) {
        _ = SecItemDelete(query(slot) as CFDictionary)
    }

    static func save(_ token: String, for provider: Provider) -> Bool {
        guard !token.isEmpty, token.utf8.allSatisfy({ (33...126).contains($0) }) else { return false }
        return saveSecret(token, for: provider.rawValue)
    }

    static func remove(_ provider: Provider) -> Bool {
        let status = SecItemDelete(query(provider) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}
