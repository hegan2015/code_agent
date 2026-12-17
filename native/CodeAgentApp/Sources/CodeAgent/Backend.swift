import Foundation

enum APIError: LocalizedError {
    case http(Int, String)
    case transport(String)
    case offline

    var errorDescription: String? {
        switch self {
        case .http(let code, let msg): return "HTTP \(code)：\(msg)"
        case .transport(let msg): return "请求失败：\(msg)"
        case .offline: return "连不上 code-agent 后端（检查 8104 是否在跑）"
        }
    }
}

/// 后端 REST 客户端。地址与令牌都从 Keychain 取，不写配置文件。
final class Backend {
    static let defaultBase = "http://127.0.0.1:8104"

    let urlSession: URLSession
    private(set) var base: URL

    init(base: URL? = nil) {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 3600
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        urlSession = URLSession(configuration: config)
        self.base = base ?? Backend.storedBase()
    }

    static func storedBase() -> URL {
        if let s = Keychain.load(account: Keychain.Account.baseURL), let u = URL(string: s) { return u }
        return URL(string: defaultBase)!
    }

    func reloadBase() { base = Backend.storedBase() }

    var token: String? { Keychain.load(account: Keychain.Account.token) }

    /// 索引重建这类长请求走独立会话：默认 30s 请求超时会提前断开（服务端仍会跑完，但拿不到结果）。
    private lazy var longSession: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 3600
        config.timeoutIntervalForResource = 7200
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: config)
    }()

    // MARK: - 通用请求

    @discardableResult
    func request(_ path: String, method: String = "GET", query: [String: String] = [:],
                 body: [String: Any]? = nil, long: Bool = false) async throws -> J {
        var comps = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)
            ?? URLComponents(string: base.absoluteString + "/" + path)!
        if !query.isEmpty {
            comps.queryItems = query.map { URLQueryItem(name: $0.key, value: $0.value) }
        }
        guard let url = comps.url else { throw APIError.transport("URL 拼接失败：\(path)") }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        if let t = token, !t.isEmpty {
            req.setValue("Bearer " + t, forHTTPHeaderField: "Authorization")
        }
        if let body {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: body, options: [])
        }
        let data: Data
        let resp: URLResponse
        do {
            (data, resp) = try await (long ? longSession : urlSession).data(for: req)
        } catch let e as URLError where e.code == .cannotConnectToHost || e.code == .networkConnectionLost
                                        || e.code == .notConnectedToInternet || e.code == .cannotFindHost {
            throw APIError.offline
        } catch {
            throw APIError.transport((error as NSError).localizedDescription)
        }
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            let msg = J.parse(data)["message"].text.isEmpty ? String(data: data, encoding: .utf8) ?? "" : J.parse(data)["message"].text
            throw APIError.http(code, msg)
        }
        return J.parse(data)
    }

    // MARK: - 会话

    func sessions() async throws -> J { try await request("api/sessions") }
    func session(_ id: String) async throws -> J { try await request("api/sessions/\(id)") }
    func health() async throws -> J { try await request("api/health") }

    func createSession(workspace: String, mode: String, model: String, isolation: String?) async throws -> J {
        var body: [String: Any] = ["workspace": workspace, "mode": mode, "model": model]
        if let isolation, !isolation.isEmpty { body["isolation"] = isolation }
        return try await request("api/sessions", method: "POST", body: body)
    }

    func deleteSession(_ id: String) async throws -> J { try await request("api/sessions/\(id)", method: "DELETE") }
    /// 历史会话就地加载：原 id 续写同一轨迹，不复制新会话
    func reload(_ id: String) async throws -> J { try await request("api/sessions/\(id)/reload", method: "POST") }
    func archive(_ id: String) async throws -> J { try await request("api/sessions/\(id)/archive", method: "POST") }
    /// 从会话（含归档）派生 Side task：沿用原工作区/模式/模型，meta 记 side_of
    func sideTask(_ id: String, title: String? = nil) async throws -> J {
        var body: [String: Any] = [:]
        if let title, !title.trimmingCharacters(in: .whitespaces).isEmpty { body["title"] = title }
        return try await request("api/sessions/\(id)/side-task", method: "POST", body: body)
    }
    func unarchive(_ id: String) async throws -> J { try await request("api/sessions/\(id)/unarchive", method: "POST") }
    func deleteArchive(_ id: String) async throws -> J { try await request("api/archive/\(id)", method: "DELETE") }
    func interrupt(_ id: String) async throws -> J { try await request("api/sessions/\(id)/interrupt", method: "POST") }
    func exportTrajectory(_ id: String) async throws -> J { try await request("api/sessions/\(id)/export") }

    func resume(sourceID: String, body: [String: Any]) async throws -> J {
        var b = body
        b["source_id"] = sourceID
        return try await request("api/sessions/\(sourceID)/resume", method: "POST", body: b)
    }

    func message(_ id: String, text: String, priority: String = "NORMAL", images: [String] = []) async throws -> J {
        try await request("api/sessions/\(id)/message", method: "POST",
                          body: ["text": text, "priority": priority, "images": images])
    }

    func slash(_ id: String, input: String) async throws -> J {
        try await request("api/sessions/\(id)/commands", method: "POST", body: ["input": input])
    }

    func commands(_ id: String) async throws -> [J] {
        (try await request("api/commands", query: ["session_id": id]))["commands"].array
    }

    func settings(_ id: String) async throws -> J { try await request("api/sessions/\(id)/settings") }

    func updateSettings(_ id: String, body: [String: Any]) async throws -> J {
        try await request("api/sessions/\(id)/settings", method: "POST", body: body)
    }

    func setTitle(_ id: String, title: String) async throws -> J {
        try await request("api/sessions/\(id)/title", method: "POST", body: ["title": title])
    }

    func meta(_ id: String, body: [String: Any]) async throws -> J {
        try await request("api/sessions/\(id)/meta", method: "POST", body: body)
    }

    func queuedMessages(_ id: String, queueID: String, text: String) async throws -> J {
        try await request("api/sessions/\(id)/queue/\(queueID)", method: "PATCH", body: ["text": text])
    }

    func promoteQueued(_ id: String, queueID: String) async throws -> J {
        try await request("api/sessions/\(id)/queue/\(queueID)/promote", method: "POST")
    }

    func dropQueued(_ id: String, queueID: String) async throws -> J {
        try await request("api/sessions/\(id)/queue/\(queueID)", method: "DELETE")
    }

    // MARK: - 审批

    func approvals(_ id: String) async throws -> [J] {
        (try await request("api/sessions/\(id)/approvals")).array
    }

    func decide(_ id: String, requestID: String, decision: String, scope: String = "once",
                reason: String? = nil) async throws -> J {
        var body: [String: Any] = ["decision": decision, "scope": scope]
        if let reason, !reason.isEmpty { body["reason"] = reason }
        return try await request("api/sessions/\(id)/approvals/\(requestID)", method: "POST", body: body)
    }

    func planApprove(_ id: String, body: [String: Any]) async throws -> J {
        try await request("api/sessions/\(id)/plan/approve", method: "POST", body: body)
    }

    // MARK: - 提问（AskUserQuestion）

    func questions(_ id: String) async throws -> [J] {
        (try await request("api/sessions/\(id)/questions")).array
    }

    func answerQuestion(_ id: String, requestID: String, answers: [[String: Any]]) async throws -> J {
        try await request("api/sessions/\(id)/questions/\(requestID)", method: "POST",
                          body: ["answers": answers])
    }

    // MARK: - 观测与配置

    func models(_ sessionID: String? = nil) async throws -> J {
        try await request("api/models", query: sessionQuery(sessionID))
    }

    /// 跨会话用量（近 N 天）：totals / top_tools / top_read_files / 各会话成本
    func usage(days: Int = 30) async throws -> J {
        try await request("api/usage", query: ["days": String(days)])
    }

    /// 进程内结构化运行指标（/api/metrics 摘要）
    func metrics() async throws -> J { try await request("api/metrics") }

    // MARK: - 记忆治理

    private func memPath(_ scope: String, _ name: String) -> String {
        let file = name.hasSuffix(".md") ? name : name + ".md"
        // 不预编码：URL.appendingPathComponent 会统一编码，预编码会把 % 再转成 %25（中文文件名会 404）
        return "api/memory/\(scope)/\(file)"
    }

    func memoryList(sessionID: String?, scope: String = "", q: String = "") async throws -> J {
        var query: [String: String] = [:]
        if let sessionID, !sessionID.isEmpty { query["session_id"] = sessionID }
        if !scope.isEmpty { query["scope"] = scope }
        if !q.isEmpty { query["q"] = q }
        return try await request("api/memory", query: query)
    }

    func memoryGet(sessionID: String?, scope: String, name: String) async throws -> J {
        try await request(memPath(scope, name), query: sessionQuery(sessionID))
    }

    func memoryCreate(sessionID: String?, scope: String, title: String, type: String, body: String) async throws -> J {
        var b: [String: Any] = ["scope": scope, "title": title, "type": type, "body": body]
        if let sessionID, !sessionID.isEmpty { b["session_id"] = sessionID }
        return try await request("api/memory", method: "POST", body: b)
    }

    func memoryUpdate(sessionID: String?, scope: String, name: String, title: String, type: String,
                      body: String) async throws -> J {
        var b: [String: Any] = ["title": title, "type": type, "body": body]
        if let sessionID, !sessionID.isEmpty { b["session_id"] = sessionID }
        return try await request(memPath(scope, name), method: "PUT", body: b)
    }

    func memoryDelete(sessionID: String?, scope: String, name: String) async throws -> J {
        try await request(memPath(scope, name), method: "DELETE", query: sessionQuery(sessionID))
    }

    func indexStatus(_ sessionID: String? = nil) async throws -> J {
        try await request("api/index/status", query: sessionQuery(sessionID))
    }

    /// 全量重建可能跑几十秒到几十分钟（远端 embedding 逐批请求），必须走长超时会话
    func indexRefresh(_ sessionID: String? = nil) async throws -> J {
        try await request("api/index/refresh", method: "POST",
                          body: sessionID.map { ["session_id": $0] }, long: true)
    }

    func wikiStatus(_ sessionID: String? = nil) async throws -> J {
        try await request("api/wiki", query: sessionQuery(sessionID))
    }

    func lspStatus(_ sessionID: String? = nil) async throws -> J {
        try await request("api/lsp/status", query: sessionQuery(sessionID))
    }

    private func sessionQuery(_ id: String?) -> [String: String] {
        guard let id, !id.isEmpty else { return [:] }
        return ["session_id": id]
    }
    func globalSettings() async throws -> J { try await request("api/settings") }
    func updateGlobalSettings(_ body: [String: Any]) async throws -> J {
        try await request("api/settings", method: "POST", body: body)
    }
    func slashCommands() async throws -> J { try await request("api/commands") }
    func skills(_ id: String) async throws -> J { try await request("api/skills", query: ["session_id": id]) }
    func teams() async throws -> J { try await request("api/teams") }
    func mcp() async throws -> J { try await request("api/mcp") }
    func reconnectMCP(_ server: String) async throws -> J {
        try await request("api/mcp/\(server.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? server)/reconnect", method: "POST")
    }
    func upsertModel(_ body: [String: Any]) async throws -> J {
        try await request("api/models", method: "POST", body: body)
    }
    func deleteModel(_ name: String) async throws -> J {
        try await request("api/models/\(name.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? name)", method: "DELETE")
    }
    func upsertMCP(name: String, config: [String: Any]) async throws -> J {
        try await request("api/mcp", method: "POST", body: ["name": name, "config": config])
    }
    func deleteMCP(_ name: String) async throws -> J {
        try await request("api/mcp/\(name.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? name)", method: "DELETE")
    }
    func workspaceStatus() async throws -> J { try await request("api/workspace/status") }

    // MARK: - 代码与检查点

    func fileTree(_ id: String, path: String = "", depth: Int = 2, refresh: Bool = false) async throws -> J {
        try await request("api/files/tree",
                          query: ["session_id": id, "path": path, "depth": String(depth),
                                  "refresh": refresh ? "true" : "false"])
    }

    func fileSearch(_ id: String, q: String) async throws -> J {
        try await request("api/files/search", query: ["session_id": id, "q": q])
    }

    func fileContent(_ id: String, path: String) async throws -> J {
        try await request("api/files/content",
                          query: ["session_id": id, "path": path, "cap": "1000000"])
    }

    func checkpoints(_ id: String) async throws -> J {
        try await request("api/sessions/\(id)/checkpoints")
    }

    func revert(_ id: String, round: Int) async throws -> J {
        try await request("api/sessions/\(id)/checkpoints/\(round)/revert", method: "POST")
    }

    func gitCommit(_ id: String, body: [String: Any]) async throws -> J {
        try await request("api/sessions/\(id)/git/commit", method: "POST", body: body)
    }

    func worktree(_ id: String) async throws -> J { try await request("api/sessions/\(id)/worktree") }
    func worktreeMerge(_ id: String, body: [String: Any] = [:]) async throws -> J {
        try await request("api/sessions/\(id)/worktree/merge", method: "POST", body: body)
    }
    func worktreeDiscard(_ id: String, body: [String: Any] = [:]) async throws -> J {
        try await request("api/sessions/\(id)/worktree/discard", method: "POST", body: body)
    }

    func tasks(_ id: String) async throws -> J { try await request("api/sessions/\(id)/tasks") }
    func taskLedger(_ id: String) async throws -> J { try await request("api/sessions/\(id)/task-ledger") }

    /// 截图原始字节（后端已带 CSP，客户端直接取 data 即可）。
    func screenshot(_ id: String, name: String) async throws -> Data {
        let url = base.appendingPathComponent("api/sessions/\(id)/screenshots/\(name)")
        let (data, resp) = try await urlSession.data(from: url)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else { throw APIError.http(code, "截图 \(name)") }
        return data
    }

    /// 文件原文（/files/raw），给 Quick Look 与 diff 用。
    func rawFile(_ id: String, path: String) async throws -> Data {
        var comps = URLComponents(url: base.appendingPathComponent("api/files/raw"), resolvingAgainstBaseURL: false)!
        comps.queryItems = [URLQueryItem(name: "session_id", value: id), URLQueryItem(name: "path", value: path)]
        let (data, resp) = try await urlSession.data(from: comps.url!)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else { throw APIError.http(code, path) }
        return data
    }

    /// 工作区 vs HEAD 的逐文件前后内容（后端只读 git，路径限工作区）
    func gitDiff(_ id: String, path: String? = nil) async throws -> J {
        var q: [String: String] = [:]
        if let path, !path.isEmpty { q["path"] = path }
        return try await request("api/sessions/\(id)/git/diff", query: q)
    }

    /// 某一轮某个文件的写前快照内容，用来「回退前先看差异」
    func checkpointContent(_ id: String, round: Int, path: String) async throws -> J {
        try await request("api/sessions/\(id)/checkpoints/\(round)/content", query: ["path": path])
    }

    /// 会话截图清单（浏览器工具产出）
    func screenshots(_ id: String) async throws -> J {
        try await request("api/sessions/\(id)/screenshots")
    }
}
