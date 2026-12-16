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
    private(set) var lastEventID: String?
    /// 最近一个纯数字事件 id（服务端环形缓冲续传只认它；"fN" 走轨迹文件尾段续发）
    private(set) var lastNumericID: String?
    /// 已见到的最新轨迹序号：缓存续传点优先钉成 f<seq>（跨后端重启稳定，不会退化成整段回放）
    private(set) var lastFileSeq = 0
    var cacheResumeID: String? { lastFileSeq > 0 ? "f\(lastFileSeq)" : lastEventID }
    private var attempt = 0

    var onEvents: (([(String, J)]) -> Void)?
    var onState: ((State) -> Void)?

    init(backend: Backend, sessionID: String, resumeFrom: String? = nil) {
        self.backend = backend
        self.sessionID = sessionID
        self.lastEventID = resumeFrom
        self.lastNumericID = resumeFrom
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

    /// 从原始 JSON 里抠 task_id（只服务 subagent_progress 的批内合并，避免为丢弃的事件付解析成本）
    static func taskID(inRawJSON s: String) -> String? {
        guard let r = s.range(of: "\"task_id\":\"") else { return nil }
        let rest = s[r.upperBound...]
        guard let end = rest.firstIndex(of: "\"") else { return nil }
        let tid = rest[..<end]
        return tid.isEmpty ? nil : String(tid)
    }

    private func loop() async {
        while !Task.isCancelled {
            await connectOnce()
            if Task.isCancelled { return }
            // 断流后先探测会话是否还在后端内存：重启/归档后 /events 恒 400，
            // 盲退避只会让界面一直停在「连接中 / Ns 后重连」空转。确定不在就停下，
            // 等 AppState 的复活逻辑或用户从列表重新打开（都会 startStream 建新连接）。
            if await sessionGone() {
                Trace.log("sse_gone \(sessionID)")
                onState?(.closed("会话已暂停，可从列表重新打开"))
                return
            }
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
        if let id = cacheResumeID {
            comps.queryItems = [URLQueryItem(name: "last_event_id", value: id)]
        }
        guard let url = comps.url else { return }
        var req = URLRequest(url: url)
        // 握手超时压到 30s：URLSession 默认 300s，服务端若迟迟不回响应头，
        // 界面会一直停在「连接中」五分钟。正常心跳 10s 一次，30s 足够宽松。
        req.timeoutInterval = 30
        req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        if let id = cacheResumeID { req.setValue(id, forHTTPHeaderField: "Last-Event-ID") }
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
            // 读线程按行喂解析器，定时器把解析完的事件与批缓冲冲给主线程。
            // 不能只在「下一条事件到达」时冲：一轮的最后一批（往往正好含 result）
            // 后面可能长时间没有新事件，会一直卡在缓冲里，表现为「web 已出结果、原生还在执行中」。
            // 自适应合批：稀疏事件（审批/消息）80ms 内上屏；持续 token 流期间每批 UI 布局约
            // 100ms（长会话全量时间线），按 450ms 合并，把流式期 CPU 从 ~50% 压到 ~20%
            let box = SSEBatchBuffer { [weak self] events in
                // 计量：主线程 UI 更新批次数（配合 /tmp/ca_trace.log 归一分摊 CPU）
                Trace.log("ui_batch \(events.count)")
                self?.onEvents?(events)
            }
            let parser = SSEEventParser(box: box)
            let flusher = DispatchSource.makeTimerSource(
                queue: DispatchQueue(label: "code-agent.sse.flush"))
            let quietMs = ProcessInfo.processInfo.environment["CA_FLUSH_MS"].flatMap(Int.init) ?? 80
            let busyMs = ProcessInfo.processInfo.environment["CA_FLUSH_MAX"].flatMap(Int.init) ?? 450
            flusher.schedule(deadline: .now() + .milliseconds(quietMs), repeating: .milliseconds(quietMs), leeway: .milliseconds(20))
            // 交付节流：距上次交付满 busyMs 才交下一批。静默期后的首批（含审批/消息）
            // 在 ≤quietMs 内一定已满 busyMs，立刻上屏；持续流则按 busyMs 合并
            var lastDelivery = DispatchTime(uptimeNanoseconds: 0)
            flusher.setEventHandler {
                parser.flushPending()
                guard box.pending() > 0 else { return }
                let now = DispatchTime.now()
                let sinceMs = Double(now.uptimeNanoseconds &- lastDelivery.uptimeNanoseconds) / 1_000_000
                guard sinceMs >= Double(busyMs) else { return }
                lastDelivery = now
                box.flush()
            }
            flusher.resume()
            defer {
                flusher.cancel()
                parser.flushPending()
                box.flush()
            }
            for try await line in bytes.lines {
                if Task.isCancelled { return }
                if Self.verbose { print("[sse-line] \(line.prefix(90))") }
                if line.hasPrefix("id:") {
                    let id = Notifier.trimField(line, prefix: "id:")
                    // 先收口上一条事件：实时帧 data 里带轨迹序号 _seq（跨后端重启稳定），
                    // 用它把续传点钉成 f<seq>，本地缓存下次打开只补尾段
                    parser.flushPending()
                    if let fs = parser.takeFileSeq() {
                        lastFileSeq = fs
                        lastEventID = "f\(fs)"
                    } else {
                        lastEventID = id
                        // 回放帧的 id 本身就是 f<轨迹序号>
                        if id.hasPrefix("f"), let fs = Int(id.dropFirst()) { lastFileSeq = fs }
                    }
                    if !id.isEmpty, id.allSatisfy({ $0.isNumber }) { lastNumericID = id }
                    continue
                }
                parser.feed(line)
            }
            parser.flushPending()
            box.flush()
            onState?(.closed("事件流结束"))
        } catch {
            if Task.isCancelled { return }
            onState?(.closed((error as NSError).localizedDescription))
        }
    }

    /// 探测会话是否还在后端内存：只有拿到 400/404 才判定「确定不在」，
    /// 探测本身断网/超时都按未知处理，继续走退避重试。
    private func sessionGone() async -> Bool {
        do {
            _ = try await backend.session(sessionID)
            return false
        } catch let APIError.http(code, _) where code == 400 || code == 404 {
            return true
        } catch {
            return false
        }
    }
}

/// SSE 行解析：URLSession 的 lines 会吞掉空行（事件分隔符），
/// 因此以 `event:` 行作为上一条事件的边界；真·最后一条没有后继边界，
/// 由心跳定时器调用 flushPending() 兜底，否则 result 会永远等不到落地的时机。
private final class SSEEventParser {
    private let lock = NSLock()
    private var eventName = "message"
    private var data: [String] = []
    /// 最近收口事件的轨迹序号（来自实时帧 payload 的 _seq）
    private var fileSeq = 0
    private let box: SSEBatchBuffer

    init(box: SSEBatchBuffer) { self.box = box }

    func takeFileSeq() -> Int? {
        lock.lock()
        defer { lock.unlock() }
        guard fileSeq > 0 else { return nil }
        let v = fileSeq
        fileSeq = 0
        return v
    }

    private func noteSeq(_ seq: Int) {
        guard seq > 0 else { return }
        lock.lock()
        fileSeq = seq
        lock.unlock()
    }

    /// subagent_progress 占历史九成、不解析；从原始文本尾部找 _seq（服务端写在 payload 末尾）
    private func noteSeq(inRaw raw: String) {
        guard let r = raw.range(of: "\"_seq\":", options: .backwards) else { return }
        var digits = ""
        for ch in raw[r.upperBound...] {
            if ch.isNumber { digits.append(ch) } else { break }
        }
        if let seq = Int(digits) { noteSeq(seq) }
    }

    func feed(_ line: String) {
        if line.isEmpty {
            flushPending()
            return
        }
        if line.hasPrefix(":") { return }
        if line.hasPrefix("event:") {
            flushPending()
            lock.lock()
            eventName = Notifier.trimField(line, prefix: "event:")
            lock.unlock()
            return
        }
        if line.hasPrefix("data:") {
            lock.lock()
            data.append(Notifier.trimField(line, prefix: "data:"))
            lock.unlock()
        }
    }

    func flushPending() {
        lock.lock()
        guard !data.isEmpty else {
            lock.unlock()
            return
        }
        let raw = data.joined(separator: "\n")
        let name = eventName
        data = []
        eventName = "message"
        lock.unlock()
        if name == "subagent_progress" {
            noteSeq(inRaw: raw)
            box.addProgress(raw)
            return
        }
        let payload = J.parse(Data(raw.utf8))
        if let seq = payload["_seq"].int { noteSeq(seq) }
        if EventStream.verbose {
            print("[sse-event] \(name) keys=\(payload.keys.joined(separator: ","))")
        }
        box.add(name, payload)
    }
}

/// SSE 读线程 → 主线程的批缓冲：读线程写、心跳定时器冲，锁保证并发安全。
/// 批内 subagent_progress 只保留每个 task_id 的最后一条，先记原始文本、冲批时才解析。
private final class SSEBatchBuffer {
    private let lock = NSLock()
    private var events: [(String, J)] = []
    private var progress: [String: (raw: String, pos: Int)] = [:]
    private let sink: ([(String, J)]) -> Void

    init(sink: @escaping ([(String, J)]) -> Void) { self.sink = sink }

    func addProgress(_ raw: String) {
        guard let tid = EventStream.taskID(inRawJSON: raw) else {
            add("subagent_progress", J.parse(Data(raw.utf8)))
            return
        }
        lock.lock()
        progress[tid] = (raw, events.count)
        let full = events.count >= 6000
        lock.unlock()
        if full { flush() }
    }

    func add(_ name: String, _ payload: J) {
        lock.lock()
        events.append((name, payload))
        let full = events.count >= 6000
        lock.unlock()
        if full { flush() }
    }

    func pending() -> Int {
        lock.lock()
        defer { lock.unlock() }
        return events.count + progress.count
    }

    /// 冲批与投递都在锁内完成，保证两个冲批线程不会把相邻批次倒序交给主线程
    func flush() {
        lock.lock()
        defer { lock.unlock() }
        if !progress.isEmpty {
            // 位置按「遇到时的批内下标」记，倒序插回，保证卡状态更新顺序不乱
            for e in progress.values.sorted(by: { $0.pos > $1.pos }) {
                events.insert(("subagent_progress", J.parse(Data(e.raw.utf8))),
                              at: min(e.pos, events.count))
            }
            progress.removeAll(keepingCapacity: true)
        }
        guard !events.isEmpty else { return }
        sink(events)
        events.removeAll(keepingCapacity: true)
    }
}
