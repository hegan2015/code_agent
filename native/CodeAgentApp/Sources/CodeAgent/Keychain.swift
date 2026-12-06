import Foundation
import Security

/// Keychain 存取：后端地址、访问令牌、模型 API Key 都不落盘。
enum Keychain {
    static let service = "com.codeagent.native"
    /// 探针/验收实例（第二个进程）不碰真实 Keychain：重签名的副本读条目会弹授权框打断用户
    static let disabled = ProcessInfo.processInfo.environment["CA_NO_KEYCHAIN"] == "1"

    enum Account {
        static let baseURL = "base.url"
        static let token = "auth.token"
        /// 模型 key 按名字分开存，取的时候再拼前缀。
        static func modelKey(_ model: String) -> String { "model.key." + model }
    }

    static func save(_ value: String, account: String) throws {
        if disabled { return }
        let data = Data(value.utf8)
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        let status = SecItemCopyMatching(query as CFDictionary, nil)
        if status == errSecSuccess {
            let attrs: [String: Any] = [kSecValueData as String: data]
            let upd = SecItemUpdate(query as CFDictionary, attrs as CFDictionary)
            if upd != errSecSuccess { throw keychainError("更新失败", upd) }
            return
        }
        query[kSecValueData as String] = data
        // 菜单栏常驻场景下不能因为锁屏而拿不到 key
        query[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlocked
        let add = SecItemAdd(query as CFDictionary, nil)
        if add != errSecSuccess { throw keychainError("写入失败", add) }
    }

    static func load(account: String) -> String? {
        if disabled { return nil }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func delete(account: String) {
        if disabled { return }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }

    /// 列出本服务下所有条目名（调试与设置页用）。
    static func accounts() -> [String] {
        if disabled { return [] }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecReturnAttributes as String: true,
            kSecMatchLimit as String: kSecMatchLimitAll,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let rows = item as? [[String: Any]] else { return [] }
        return rows.compactMap { ($0[kSecAttrAccount as String] as? String) }.sorted()
    }

    static func keychainError(_ what: String, _ status: OSStatus) -> Error {
        let msg = SecCopyErrorMessageString(status, nil) as String? ?? "OSStatus \(status)"
        return NSError(domain: "CodeAgentKeychain", code: Int(status),
                       userInfo: [NSLocalizedDescriptionKey: "Keychain \(what)：\(msg)"])
    }
}
