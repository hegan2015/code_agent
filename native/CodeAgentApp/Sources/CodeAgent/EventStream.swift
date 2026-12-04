import Foundation

/// SSE 客户端：断线指数退避重连，用 Last-Event-ID 让后端补发漏掉的事件
/// （后端 `/api/sessions/{id}/events` 同时支持 header 与 `last_event_id` 查询参数）。
final class EventStream {
    /// 自检时打开：打印收到的原始行与事件，定位解析层问题
    static var verbose = false

    enum State: Equatable {
        case idle
        case connecting
        case open
        case closed(String)
    }

    private let backend: Backend
    private let session: URLSession
    private(set) var sessionID: String
    private var task: Task<Void, Never>?
    private var lastEventID: String?
    private var attempt = 0

    var onEvent: ((String, J) -> Void)?
    var onState: ((State) -> Void)?

    init(backend: Backend, sessionID: String) {
        self.backend = backend
        self.sessionID = sessionID
        let cfg = URLSessionConfiguration.default
        // 事件流是长连接，不能被资源超时切断
        cfg.timeoutIntervalForRequest = 300
        cfg.timeoutIntervalForResource = 60 * 60 * 24 * 7
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.waitsForConnectivity = true
        self.session = URLSession(configuration: cfg)
    }

    func start() {
        stop()
        task = Task { [weak self] in await self?.loop() }
    }

    func stop() {
        task?.cancel()
        task = nil
        onState?(.idle)
    }

    deinit { task?.cancel() }

    private func loop() async {
        while !Task.isCancelled {
            await connectOnce()
            if Task.isCancelled { return }
            attempt += 1
            let delay = min(20.0, pow(2.0, Double(min(attempt, 4))))
            onState?(.closed("\(Int(delay))s 后重连"))
            try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
        }
    }

    private func connectOnce() async {
        guard var comps = URLComponents(
            url: backend.base.appendingPathComponent("api/sessions/\(sessionID)/events"),
            resolvingAgainstBaseURL: false) else {
            onState?(.closed("URL 拼接失败"))
            return
        }
        if let id = lastEventID {
            comps.queryItems = [URLQueryItem(name: "last_event_id", value: id)]
        }
        guard let url = comps.url else { return }
        var req = URLRequest(url: url)
        req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        if let id = lastEventID { req.setValue(id, forHTTPHeaderField: "Last-Event-ID") }
        if let t = backend.token, !t.isEmpty { req.setValue("Bearer " + t, forHTTPHeaderField: "Authorization") }
        onState?(.connecting)
        do {
            let (bytes, resp) = try await session.bytes(for: req)
            guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
                onState?(.closed("HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)"))
                return
            }
            attempt = 0
            onState?(.open)
            var eventName = "message"
            var data: [String] = []
            /* URLSession 的 lines 会把空行吃掉，SSE 的事件分隔符（空行）靠不住；
               改成「读到下一个 event: 就把上一条冲出去」，流结束时再冲一次。 */
            func flush() {
                guard !data.isEmpty else { return }
                let payload = J.parse(Data(data.joined(separator: "\n").utf8))
                if Self.verbose { print("[sse-event] \(eventName) keys=\(payload.keys.joined(separator: ","))") }
                onEvent?(eventName, payload)
                data = []
            }
            for try await line in bytes.lines {
                if Task.isCancelled { return }
                if Self.verbose { print("[sse-line] \(line.prefix(90))") }
                if line.isEmpty {
                    flush()
                    eventName = "message"
                    continue
                }
                if line.hasPrefix(":") { continue }
                if line.hasPrefix("event:") {
                    flush()
                    eventName = Notifier.trimField(line, prefix: "event:")
                    continue
                }
                if line.hasPrefix("id:") {
                    lastEventID = Notifier.trimField(line, prefix: "id:")
                    continue
                }
                if line.hasPrefix("data:") {
                    data.append(Notifier.trimField(line, prefix: "data:"))
                }
            }
            flush()
            onState?(.closed("事件流结束"))
        } catch {
            if Task.isCancelled { return }
            onState?(.closed((error as NSError).localizedDescription))
        }
    }
}
