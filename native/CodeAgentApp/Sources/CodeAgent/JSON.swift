import Foundation

/// 后端 JSON 是持续演进的动态结构，这里用弱类型包装 + 访问器取值，
/// 避免为每个字段维护 Codable：字段增减不会让客户端编译失败或解码中断。
struct J {
    let raw: Any?

    init(_ raw: Any?) { self.raw = raw }

    /// 把 JSONSerialization 结果转成原生 Swift 容器，避免后续每次下标整层桥接。
    static func normalized(_ raw: Any?) -> J {
        guard let raw else { return J(nil) }
        return J(native(raw))
    }

    static func parse(_ data: Data) -> J {
        guard !data.isEmpty,
              let o = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) else {
            return J(nil)
        }
        return J(native(o))
    }

    /// JSONSerialization 返回的是 NSDictionary/NSArray。若原样持有，每次下标 `as? [String: Any]`
    /// 都要整层桥接一次——一条事件几十次取值就是几十次 O(字段数) 拷贝（回放 2.6 万条时主线程 6 秒）。
    /// 解析时一次性转成 Swift 原生容器，之后所有下标和 `.array` 都是零桥接。
    static func native(_ v: Any) -> Any {
        if let d = v as? [String: Any] {
            var out = [String: Any](minimumCapacity: d.count)
            for (k, x) in d { out[k] = native(x) }
            return out
        }
        if let a = v as? [Any] {
            return a.map(native)
        }
        return v
    }

    var exists: Bool { raw != nil }
    var isNull: Bool { raw == nil || raw is NSNull }

    var string: String? {
        if let s = raw as? String { return s }
        if let b = raw as? Bool { return String(b) }
        if let n = raw as? NSNumber { return n.stringValue }
        return nil
    }

    /// 取不到就返回空串，供 UI 直接拼接。
    var text: String { string ?? "" }

    var int: Int? {
        if let i = raw as? Int { return i }
        if let d = raw as? Double { return Int(d) }
        if let n = raw as? NSNumber { return n.intValue }
        if let s = raw as? String { return Int(s) }
        return nil
    }

    var double: Double? {
        if let d = raw as? Double { return d }
        if let i = raw as? Int { return Double(i) }
        if let n = raw as? NSNumber { return n.doubleValue }
        if let s = raw as? String { return Double(s) }
        return nil
    }

    var bool: Bool? {
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.boolValue }
        if let s = raw as? String { return Bool(s) }
        return nil
    }

    var array: [J] {
        guard let a = raw as? [Any] else { return [] }
        return a.map { J($0) }
    }

    var dict: [String: Any] { (raw as? [String: Any]) ?? [:] }

    var keys: [String] { dict.keys.sorted() }

    subscript(key: String) -> J {
        J(dict[key])
    }

    subscript(index: Int) -> J {
        guard let a = raw as? [Any], index >= 0, index < a.count else { return J(nil) }
        return J(a[index])
    }

    /// 数值兜底：不存在时给默认值，UI 不用到处写 ?? 。
    func intOr(_ fallback: Int = 0) -> Int { int ?? fallback }
    func doubleOr(_ fallback: Double = 0) -> Double { double ?? fallback }
    func boolOr(_ fallback: Bool = false) -> Bool { bool ?? fallback }

    /// 序列化成请求体用的字典。
    func jsonObject() -> Any? { raw }
}
