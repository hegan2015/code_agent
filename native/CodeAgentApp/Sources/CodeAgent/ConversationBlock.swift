import Foundation
import SwiftUI

/// 服务端统一事件投影（timeline snapshot/patch）的稳定对话块。
/// 结构透传原始载荷：后续字段增减不会破坏解码，视图按 type 取所需字段。
struct ConversationBlock: Identifiable {
    let id: String
    var raw: J

    static func decode(_ dict: [String: Any]) -> ConversationBlock? {
        let j = J.normalized(dict)
        let id = j["id"].text
        guard !id.isEmpty else { return nil }
        return ConversationBlock(id: id, raw: j)
    }

    var type: String { raw["type"].text }
    var turnId: String { raw["turn_id"].text }
    var turn: Int { raw["turn"].intOr(0) }
    var ts: Date { Date(timeIntervalSince1970: raw["ts"].doubleOr(0) / 1000) }
    var state: String { raw["state"].text }
    var scope: String { raw["scope"].text }
    var level: String { raw["level"].text }
    var category: String { raw["category"].text }
    var title: String { raw["title"].text }
    var message: String { raw["message"].text }

    // thinking / assistant_text
    var text: String { raw["text"].text }
    var summary: String { raw["summary"].text }
    var streaming: Bool { raw["streaming"].boolOr() }
    var durationMs: Int? { raw["duration_ms"].int }
    var startedAt: Date? { raw["started_at"].double.map { Date(timeIntervalSince1970: $0 / 1000) } }

    // tool
    var name: String { raw["name"].text }
    var label: String { raw["label"].text.isEmpty ? raw["name"].text : raw["label"].text }
    var argSummary: String { raw["arg_summary"].text }
    var path: String { raw["path"].text }
    var ok: Bool? { raw["ok"].bool }
    var add: Int? { raw["add"].int }
    var del: Int? { raw["del"].int }
    var resultText: String { raw["result_text"].text }
    var truncated: Bool { raw["truncated"].boolOr() }
    var warnings: [String] { raw["warnings"].array.map { $0.text }.filter { !$0.isEmpty } }
    var images: [J] { raw["images"].array }
    var change: J { raw["change"] }
    var hasChange: Bool { change.exists && !change["path"].text.isEmpty }

    // question / approval
    var requestId: String { raw["request_id"].text }
    var decision: String { raw["decision"].text }
    var by: String { raw["by"].text }
    var reason: String { raw["reason"].text }
    var detail: String { raw["detail"].text }
    var approvalScope: String { raw["scope"].text }

    // error
    var code: String { raw["code"].text }
    var recoverable: Bool { raw["recoverable"].boolOr() }
    var loopWarning: Bool { raw["loop_warning"].boolOr() }
    var count: Int { raw["count"].intOr(0) }

    // final
    var status: String { raw["status"].text }
    var stopReason: String { raw["stop_reason"].text }
    var finalText: String { raw["final_text"].text }
    var blocked: Bool { raw["blocked"].boolOr() || stopReason == "blocked" }
    var blockedReason: String { raw["blocked_reason"].text }
    var metrics: J { raw["metrics"] }
    var changedFiles: [J] { raw["changed_files"].array }
    var verify: J { raw["verify"] }
    var citations: [J] { raw["citations"].array }
    var teamSummary: J { raw["team_summary"] }
    var ledger: J { raw["ledger"] }

    /// 提问卡复用既有 AskCardView：把块映射成最小 TimelineItem 载荷。
    func questionItem() -> TimelineItem {
        var result: J? = nil
        if raw["result"].exists {
            result = raw["result"]
        } else {
            let st = raw["status"].text
            if !st.isEmpty && st != "pending" { result = raw }
        }
        return TimelineItem(
            id: UUID(), ts: ts, event: "question_ask", level: .warn, icon: "🙋",
            title: title.isEmpty ? "需要你拍板" : title,
            detail: "", payload: raw, before: nil, after: nil, collapsed: false,
            resulted: result != nil, askResult: result)
    }
}

@MainActor
extension AppState {
    /// 应用后端 timeline 帧：snapshot 全量替换，patch 增量合并；旧 at_seq 的补丁丢弃。
    func applyTimeline(_ p: J) {
        let op = p["op"].text
        if op == "snapshot" {
            let list = p["blocks"].array.compactMap { $0.raw as? [String: Any] }.compactMap(ConversationBlock.decode)
            tlV2 = true
            tlBlocks = list
            rebuildBlockIndex()
            tlSeq = p["seq"].intOr(0)
            timeline = []
            subIdx = [:]
            compactAggIndex = nil
            syncTurnFilesFromBlocks()
            return
        }
        guard op == "patch" else { return }
        let at = p["at_seq"].intOr(0)
        if at < tlSeq { return }
        tlV2 = true
        var needFull = false
        var touched: [ConversationBlock] = []
        let removes = p["removes"].array.map { $0.text }.filter { !$0.isEmpty }
        if !removes.isEmpty {
            let drop = Set(removes)
            tlBlocks.removeAll { drop.contains($0.id) }
            rebuildBlockIndex()
            needFull = true
        }
        for up in p["upserts"].array {
            guard let rawDict = up.raw as? [String: Any],
                  let b = ConversationBlock.decode(rawDict) else { continue }
            if let i = tlBlockIndex[b.id] {
                tlBlocks[i] = b
            } else {
                tlBlockIndex[b.id] = tlBlocks.count
                tlBlocks.append(b)
            }
            if b.type == "tool" || b.type == "final" { touched.append(b) }
        }
        if tlBlocks.count > maxTimeline * 2 {
            let drop = tlBlocks.count - maxTimeline * 2
            tlBlocks.removeFirst(drop)
            rebuildBlockIndex()
            needFull = true
        }
        if at > tlSeq { tlSeq = at }
        if needFull {
            syncTurnFilesFromBlocks()
        } else if !touched.isEmpty {
            let cur = currentTurnID
            var fallback = false
            for b in touched where b.turnId != cur { fallback = true; break }
            if fallback {
                syncTurnFilesFromBlocks()
            } else {
                for b in touched { upsertTurnFileFromBlock(b) }
            }
        }
    }

    func rebuildBlockIndex() {
        var idx: [String: Int] = [:]
        idx.reserveCapacity(tlBlocks.count)
        for (i, b) in tlBlocks.enumerated() { idx[b.id] = i }
        tlBlockIndex = idx
    }

    /// 当前轮 id（最后一个用户块）；从尾部找，通常只扫当前轮后缀
    var currentTurnID: String {
        tlBlocks.last(where: { $0.type == "user" })?.turnId ?? ""
    }

    /// 当前轮（最后一个用户块）的所有块
    var currentTurnBlocks: [ConversationBlock] {
        guard let idx = tlBlocks.lastIndex(where: { $0.type == "user" }) else { return [] }
        let tid = tlBlocks[idx].turnId
        var out: [ConversationBlock] = []
        out.reserveCapacity(16)
        for i in idx..<tlBlocks.count where tlBlocks[i].turnId == tid {
            out.append(tlBlocks[i])
        }
        return out
    }

    /// 增量更新当前轮变更清单：patch 只影响单个工具/最终块时避免全轮扫描 + 全量 recount
    func upsertTurnFileFromBlock(_ b: ConversationBlock) {
        if b.type == "tool" {
            if b.hasChange {
                let ch = b.change
                upsertTurnFile(path: ch["path"].text,
                               kind: ch["kind"].text.isEmpty ? "modified" : ch["kind"].text,
                               before: ch["before"].string, after: ch["after"].string)
            } else if !b.path.isEmpty, b.state == "ok",
                      b.name == "WriteFile" || b.name == "EditFile" {
                upsertTurnFile(path: b.path, kind: "modified", before: nil, after: nil)
            }
        } else if b.type == "final" {
            for f in b.changedFiles {
                let path = f["path"].text
                guard !path.isEmpty else { continue }
                upsertTurnFile(path: path, kind: f["kind"].text.isEmpty ? "modified" : f["kind"].text,
                               before: nil, after: nil)
            }
        }
    }

    private func upsertTurnFile(path: String, kind: String, before: String?, after: String?) {
        guard !path.isEmpty else { return }
        if let i = turnFiles.firstIndex(where: { $0.path == path }) {
            var f = turnFiles[i]
            let oldBefore = f.before, oldAfter = f.after, oldKind = f.kind
            if f.before == nil, let b = before { f.before = b }
            if let a = after { f.after = a }
            if f.kind.isEmpty { f.kind = kind }
            if f.before == nil && f.kind == "created" { f.before = "" }
            if f.before != oldBefore || f.after != oldAfter || f.kind != oldKind {
                Self.recount(&f)
                turnFiles[i] = f
            }
        } else {
            var f = TurnFile(path: path, add: 0, del: 0, before: before, after: after, kind: kind)
            if f.before == nil && f.kind == "created" { f.before = "" }
            Self.recount(&f)
            turnFiles.append(f)
        }
    }

    /// 用当前轮工具/最终块重建本轮变更清单：与旧侧路 turnFiles 同口径，保留已有写前/写后。
    func syncTurnFilesFromBlocks() {
        guard tlV2 else { return }
        let turn = currentTurnBlocks
        guard !turn.isEmpty else { return }
        let prev = Dictionary(turnFiles.map { ($0.path, $0) }, uniquingKeysWith: { a, _ in a })
        var order: [String] = []
        var info: [String: (before: String?, after: String?, kind: String)] = [:]
        func upsert(_ path: String, kind: String, before: String?, after: String?) {
            guard !path.isEmpty else { return }
            if var cur = info[path] {
                if cur.before == nil { cur.before = before }
                if after != nil { cur.after = after }
                if cur.kind.isEmpty { cur.kind = kind }
                info[path] = cur
            } else {
                order.append(path)
                info[path] = (before, after, kind)
            }
        }
        for b in turn where b.type == "tool" {
            if b.hasChange {
                let ch = b.change
                upsert(ch["path"].text, kind: ch["kind"].text.isEmpty ? "modified" : ch["kind"].text,
                       before: ch["before"].string, after: ch["after"].string)
            } else if !b.path.isEmpty, b.state == "ok",
                      b.name == "WriteFile" || b.name == "EditFile" {
                upsert(b.path, kind: "modified", before: nil, after: nil)
            }
        }
        for b in turn where b.type == "final" {
            for f in b.changedFiles {
                let path = f["path"].text
                guard !path.isEmpty else { continue }
                upsert(path, kind: f["kind"].text.isEmpty ? "modified" : f["kind"].text,
                       before: nil, after: nil)
            }
        }
        turnFiles = order.compactMap { path -> TurnFile? in
            guard let d = info[path] else { return nil }
            let old = prev[path]
            var f = TurnFile(path: path, add: 0, del: 0,
                             before: d.before ?? old?.before,
                             after: d.after ?? old?.after,
                             kind: d.kind.isEmpty ? (old?.kind ?? "") : d.kind)
            if f.before == nil && f.kind == "created" { f.before = "" }
            Self.recount(&f)
            return f
        }
    }

    /// 提问刷新回写块：pending 更新题面，结束态写入 result 收口。
    func syncQuestionBlock(_ qid: String, payload: J, result: J?) {
        guard tlV2, let i = tlBlockIndex["question-".appending(sanitizeBlockID(qid))] else { return }
        var dict = tlBlocks[i].raw.dict
        let rawPayload = payload.dict
        for (k, v) in rawPayload where k != "id" && k != "type" && k != "turn" && k != "turn_id" && k != "ts" {
            dict[k] = v
        }
        if let result {
            dict["result"] = result.raw
            dict["state"] = "done"
            if !result["status"].text.isEmpty { dict["result_status"] = result["status"].text }
        }
        tlBlocks[i].raw = J.normalized(dict)
    }

    private func sanitizeBlockID(_ s: String) -> String {
        if s.isEmpty { return "x" }
        var out = ""
        for u in s.unicodeScalars {
            let ok = (u.value >= 48 && u.value <= 57) || (u.value >= 65 && u.value <= 90)
                || (u.value >= 97 && u.value <= 122) || u == "_" || u == "." || u == "-"
            if ok { out.unicodeScalars.append(u) } else { out.append("_") }
        }
        return String(out.prefix(96))
    }
}
