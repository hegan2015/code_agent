import Foundation

/// 时间线本地快照：启动先画缓存（Qoder 同思路），SSE 到达后增量补齐。
/// 只缓存渲染需要的数据 + 续传用的最后一个数字事件 id；老后端/缓冲不覆盖时
/// 服务端会回落整段回放，客户端收到 replay_notice 即丢弃缓存重建。
/// 本轮任务/步骤/变更/轮次历史也一并落盘：重启后概览与结果卡不能靠事件重放重建。
enum TimelineCache {
    static let version = 3

    struct Snapshot {
        var items: [TimelineItem]
        var lastEventID: String?
        var budget: J?
        var cumRounds: Int?
        var turnStartRound: Int?
        var compactAggIndex: Int?
        var savedAt: Date
        var turnFiles: [TurnFile] = []
        var turnSteps: [TurnStep] = []
        var turnTasks: [TurnStep] = []
        var turnHistory: [TurnChangeSet] = []
        /// v3：统一对话块快照（非空时客户端直接按 blocks 渲染）
        var blocks: [ConversationBlock] = []
        var tlSeq: Int = 0
    }

    private static var dir: URL {
        // 探针/验收实例用独立缓存目录，避免读到或覆盖真实客户端的快照
        if let p = ProcessInfo.processInfo.environment["CA_CACHE_DIR"], !p.isEmpty {
            return URL(fileURLWithPath: p, isDirectory: true)
        }
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("com.codeagent.native/timeline", isDirectory: true)
    }

    private static func file(_ sessionID: String) -> URL {
        let safe = sessionID.replacingOccurrences(of: "/", with: "_")
        return dir.appendingPathComponent("\(safe).json")
    }

    static func loadAsync(_ sessionID: String, completion: @escaping (Snapshot?) -> Void) {
        DispatchQueue.global(qos: .userInitiated).async {
            let snap = load(sessionID)
            DispatchQueue.main.async { completion(snap) }
        }
    }

    static func load(_ sessionID: String) -> Snapshot? {
        let url = file(sessionID)
        guard let data = try? Data(contentsOf: url), !data.isEmpty,
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let v = obj["v"] as? Int, v == version || v == 2 else { return nil }
        let blockRows = obj["blocks"] as? [[String: Any]] ?? []
        let blocks = v == version ? blockRows.compactMap(ConversationBlock.decode) : []
        let rows = obj["items"] as? [[String: Any]] ?? []
        var items: [TimelineItem] = []
        items.reserveCapacity(rows.count)
        for r in rows {
            // 老缓存里可能残留 hello 连接行（已不再进时间线），读取时一并清掉
            if (r["event"] as? String) == "hello" { continue }
            if let it = decode(r) { items.append(it) }
        }
        guard !blocks.isEmpty || !items.isEmpty else { return nil }
        let budget = (obj["budget"] as? [String: Any]).map { J.normalized($0) }
        return Snapshot(
            items: items,
            lastEventID: string(obj["last_event_id"]),
            budget: budget,
            cumRounds: int(obj["cum_rounds"]),
            turnStartRound: int(obj["turn_start_round"]),
            compactAggIndex: int(obj["compact_agg"]),
            savedAt: Date(timeIntervalSince1970: (double(obj["saved_at"]) ?? 0) / 1000),
            turnFiles: (obj["turn_files"] as? [[String: Any]] ?? []).map(turnFile),
            turnSteps: (obj["turn_steps"] as? [[String: Any]] ?? []).map(step),
            turnTasks: (obj["turn_tasks"] as? [[String: Any]] ?? []).map(step),
            turnHistory: (obj["turn_history"] as? [[String: Any]] ?? []).map { t in
                TurnChangeSet(time: string(t["time"]) ?? "",
                              rounds: int(t["rounds"]) ?? 0,
                              endRound: int(t["end_round"]) ?? 0,
                              files: (t["files"] as? [[String: Any]] ?? []).map(turnFile))
            },
            blocks: blocks,
            tlSeq: int(obj["tl_seq"]) ?? 0)
    }

    static func saveAsync(_ snap: Snapshot, sessionID: String) {
        DispatchQueue.global(qos: .utility).async {
            guard let data = encode(snap) else { return }
            let url = file(sessionID)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            try? data.write(to: url, options: .atomic)
        }
    }

    static func saveNow(_ snap: Snapshot, sessionID: String) {
        guard let data = encode(snap) else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? data.write(to: file(sessionID), options: .atomic)
    }

    // MARK: - 编码

    private static func encode(_ snap: Snapshot) -> Data? {
        var obj: [String: Any] = [
            "v": version,
            "saved_at": Date().timeIntervalSince1970 * 1000,
        ]
        if !snap.blocks.isEmpty {
            obj["blocks"] = snap.blocks.map { $0.raw.raw ?? [:] }
            obj["tl_seq"] = snap.tlSeq
        } else {
            obj["items"] = snap.items.map(dict)
        }
        if let id = snap.lastEventID { obj["last_event_id"] = id }
        if let b = snap.budget?.raw { obj["budget"] = b }
        if let r = snap.cumRounds { obj["cum_rounds"] = r }
        if let r = snap.turnStartRound { obj["turn_start_round"] = r }
        if let ci = snap.compactAggIndex { obj["compact_agg"] = ci }
        if !snap.turnFiles.isEmpty { obj["turn_files"] = snap.turnFiles.map(turnFileDict) }
        if !snap.turnSteps.isEmpty { obj["turn_steps"] = snap.turnSteps.map(stepDict) }
        if !snap.turnTasks.isEmpty { obj["turn_tasks"] = snap.turnTasks.map(stepDict) }
        if !snap.turnHistory.isEmpty {
            obj["turn_history"] = snap.turnHistory.map { s in
                ["time": s.time, "rounds": s.rounds, "end_round": s.endRound,
                 "files": s.files.map(turnFileDict)] as [String: Any]
            }
        }
        guard JSONSerialization.isValidJSONObject(obj) else { return nil }
        return try? JSONSerialization.data(withJSONObject: obj)
    }

    private static func stepDict(_ s: TurnStep) -> [String: Any] {
        ["status": s.status, "text": s.text, "updated": s.updatedRound, "created": s.createdRound]
    }

    private static func step(_ d: [String: Any]) -> TurnStep {
        TurnStep(status: string(d["status"]) ?? "", text: string(d["text"]) ?? "",
                 updatedRound: int(d["updated"]) ?? 0, createdRound: int(d["created"]) ?? 0)
    }

    private static func dict(_ it: TimelineItem) -> [String: Any] {
        var d: [String: Any] = [
            "id": it.id.uuidString,
            "ts": it.ts.timeIntervalSince1970 * 1000,
            "event": it.event,
            "level": levelName(it.level),
            "icon": it.icon,
            "title": it.title,
            "detail": it.detail,
            "collapsed": it.collapsed,
            "resulted": it.resulted,
            "round": it.roundNo,
            "truncated": it.truncatedFlag,
            "add": it.addLines,
            "del": it.delLines,
            "full_text": it.fullText,
            "merges": it.mergeCount,
            "agg_saved": it.aggSaved,
            "agg_kinds": it.aggKinds,
        ]
        if let p = it.payload.raw { d["payload"] = p }
        if let s = it.before { d["before"] = s }
        if let s = it.after { d["after"] = s }
        if let s = it.subID { d["sub_id"] = s }
        if !it.turnFilesSnap.isEmpty { d["turn_files"] = it.turnFilesSnap.map(turnFileDict) }
        if let s = it.toolName { d["tool"] = s }
        if let s = it.toolUseID { d["tool_use_id"] = s }
        if let b = it.okFlag { d["ok"] = b }
        if let i = it.durationMs { d["dur_ms"] = i }
        if let t = it.resultAt { d["result_at"] = t.timeIntervalSince1970 * 1000 }
        if let s = it.resultText { d["result_text"] = s }
        if let s = it.changePath { d["change_path"] = s }
        if let t = it.endedAt { d["ended_at"] = t.timeIntervalSince1970 * 1000 }
        if let r = it.askResult?.raw { d["ask_result"] = r }
        return d
    }

    private static func turnFileDict(_ f: TurnFile) -> [String: Any] {
        var d: [String: Any] = ["path": f.path, "add": f.add, "del": f.del]
        if let b = f.before { d["before"] = b }
        if let a = f.after { d["after"] = a }
        if !f.kind.isEmpty { d["kind"] = f.kind }
        return d
    }

    /// 旧缓存可能带的是服务端 churn 口径：有正文就按详情同一份 diff 重算
    private static func turnFile(_ t: [String: Any]) -> TurnFile {
        var f = TurnFile(path: string(t["path"]) ?? "", add: int(t["add"]) ?? 0, del: int(t["del"]) ?? 0,
                         before: string(t["before"]), after: string(t["after"]),
                         kind: string(t["kind"]) ?? "")
        if let b = f.before, let a = f.after {
            let c = DiffViewer.counts(b, a)
            f.add = c.add
            f.del = c.del
        }
        return f
    }

    // MARK: - 解码

    private static func decode(_ d: [String: Any]) -> TimelineItem? {
        guard let event = d["event"] as? String else { return nil }
        return TimelineItem(
            id: UUID(uuidString: string(d["id"]) ?? "") ?? UUID(),
            ts: date(d["ts"]) ?? Date(),
            event: event,
            level: level(string(d["level"])),
            icon: string(d["icon"]) ?? "",
            title: string(d["title"]) ?? "",
            detail: string(d["detail"]) ?? "",
            payload: J.normalized(d["payload"]),
            before: string(d["before"]),
            after: string(d["after"]),
            collapsed: (d["collapsed"] as? Bool) ?? false,
            resulted: (d["resulted"] as? Bool) ?? false,
            subID: string(d["sub_id"]),
            turnFilesSnap: (d["turn_files"] as? [[String: Any]] ?? []).map(turnFile),
            toolName: string(d["tool"]),
            toolUseID: string(d["tool_use_id"]),
            roundNo: int(d["round"]) ?? 0,
            okFlag: d["ok"] as? Bool,
            durationMs: int(d["dur_ms"]),
            resultAt: date(d["result_at"]),
            resultText: string(d["result_text"]),
            truncatedFlag: (d["truncated"] as? Bool) ?? false,
            addLines: int(d["add"]) ?? 0,
            delLines: int(d["del"]) ?? 0,
            changePath: string(d["change_path"]),
            fullText: string(d["full_text"]) ?? "",
            endedAt: date(d["ended_at"]),
            mergeCount: int(d["merges"]) ?? 1,
            aggSaved: int(d["agg_saved"]) ?? 0,
            aggKinds: (d["agg_kinds"] as? [String]) ?? [],
            askResult: d["ask_result"].map { J.normalized($0) })
    }

    private static func level(_ s: String?) -> TimelineItem.Level {
        switch s {
        case "ok": return .ok
        case "warn": return .warn
        case "error": return .error
        case "tool": return .tool
        case "think": return .think
        default: return .info
        }
    }

    private static func levelName(_ l: TimelineItem.Level) -> String {
        switch l {
        case .ok: return "ok"
        case .warn: return "warn"
        case .error: return "error"
        case .tool: return "tool"
        case .think: return "think"
        case .info: return "info"
        }
    }

    private static func string(_ v: Any?) -> String? {
        if let s = v as? String { return s }
        return nil
    }

    private static func int(_ v: Any?) -> Int? {
        if let i = v as? Int { return i }
        if let n = v as? NSNumber { return n.intValue }
        if let s = v as? String { return Int(s) }
        return nil
    }

    private static func double(_ v: Any?) -> Double? {
        if let d = v as? Double { return d }
        if let n = v as? NSNumber { return n.doubleValue }
        if let s = v as? String { return Double(s) }
        return nil
    }

    private static func date(_ v: Any?) -> Date? {
        guard let ms = double(v) else { return nil }
        return Date(timeIntervalSince1970: ms / 1000)
    }
}
