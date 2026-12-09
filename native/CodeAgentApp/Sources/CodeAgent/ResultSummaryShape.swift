import Foundation

/// 结果汇总的结构化排版：把宿主追加的「台账核对」长行拆成统计条 + 未完成/已放弃清单。
/// 与 B/S shapeResultSummary 同口径：优先用 result 事件里的结构化台账，退化时解析文本。
enum ResultSummaryShape {

    struct Item {
        var text: String
        var id: String = ""
        var note: String = ""
        var status: String = "pending"
    }

    struct Ledger {
        var total: Int
        var completed: Int
        var open: [Item]
        var dropped: [Item]
    }

    struct Shaped {
        var body: String
        var ledger: Ledger?
        var copyText: String
    }

    static func shape(finalText: String, payload: J) -> Shaped {
        let ft = finalText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !ft.isEmpty else { return Shaped(body: "", ledger: nil, copyText: "") }
        let tasks = payload["ledger"]["tasks"].array
        let split = splitLedgerLine(ft)
        let lineTotal = split.flatMap { totalIn($0.line) }
        var ledger = lineTotal == nil ? nil : ledgerFromPayload(tasks, lineTotal: lineTotal)
        if ledger == nil, let line = split?.line { ledger = parseLedgerText(line) }
        if ledger == nil { ledger = ledgerFromPayload(tasks, lineTotal: nil) }
        guard let ledger else { return Shaped(body: ft, ledger: nil, copyText: ft) }
        let body = split?.body ?? ft
        let copy = [body, copyText(ledger)].filter { !$0.isEmpty }.joined(separator: "\n\n")
        return Shaped(body: body, ledger: ledger, copyText: copy)
    }

    /// 宿主把台账行用空行追加在正文末尾；只有最后一段以「台账核对」开头时才拆走。
    private static func splitLedgerLine(_ text: String) -> (line: String, body: String)? {
        let lines = text.components(separatedBy: "\n")
        guard let idx = lines.lastIndex(where: {
            let t = $0.trimmingCharacters(in: .whitespaces)
            return t.hasPrefix("台账核对：") || t.hasPrefix("台账核对:")
        }) else { return nil }
        guard !lines[(idx + 1)...].contains(where: {
            !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }) else { return nil }
        let body = lines[..<idx].joined(separator: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return (lines[idx].trimmingCharacters(in: .whitespaces), body)
    }

    private static func totalIn(_ line: String) -> Int? {
        guard let m = match("共\\s*(\\d+)\\s*项", line) else { return nil }
        return Int(m.group(1))
    }

    private static func ledgerFromPayload(_ tasks: [J], lineTotal: Int?) -> Ledger? {
        guard !tasks.isEmpty else { return nil }
        if let lineTotal, lineTotal != tasks.count { return nil }
        var completed = 0
        var open: [Item] = []
        var dropped: [Item] = []
        for t in tasks {
            let status = t["status"].text.isEmpty ? "pending" : t["status"].text
            let content = t["content"].text.trimmingCharacters(in: .whitespacesAndNewlines)
            if status == "completed" {
                completed += 1
            } else if status == "dropped" {
                let note = t["drop_reason"].text.trimmingCharacters(in: .whitespacesAndNewlines)
                dropped.append(Item(text: content, note: note, status: status))
            } else {
                open.append(Item(text: content, id: t["id"].text, status: status))
            }
        }
        return Ledger(total: tasks.count, completed: completed, open: open, dropped: dropped)
    }

    private static func parseLedgerText(_ text: String) -> Ledger? {
        guard let head = match("^台账核对[：:]\\s*共\\s*(\\d+)\\s*项[，,]\\s*完成\\s*(\\d+)\\s*项?", text),
              let total = Int(head.group(1)), let completed = Int(head.group(2)) else { return nil }
        var rest = head.rest
        var dropped: [Item] = []
        if let drop = match("[，,]\\s*放弃\\s*(\\d+)\\s*项(?:[：:]\\s*([\\s\\S]*))?$", rest) {
            let raw = drop.group(2).trimmingCharacters(in: .whitespacesAndNewlines)
            dropped = splitItems(raw).map { seg in
                let p = splitNote(seg)
                return Item(text: p.text, note: p.note, status: "dropped")
            }
            rest = drop.prefix
        }
        var open: [Item] = []
        if let m = match("^[，,]\\s*未完成\\s*(\\d+)\\s*项(?:[：:]\\s*([\\s\\S]*))?$", rest) {
            let raw = m.group(2).trimmingCharacters(in: .whitespacesAndNewlines)
            open = joinedOpenItems(raw).map { seg in
                let p = splitNote(seg)
                if p.note.range(of: "^t_[A-Za-z0-9]+$", options: .regularExpression) != nil {
                    return Item(text: p.text, id: p.note, status: "pending")
                }
                return Item(text: seg, status: "pending")
            }
        }
        return Ledger(total: total, completed: completed, open: open, dropped: dropped)
    }

    /// 未完成项以「（t_xxx）」收口：任务描述自身可能带「；」，不能见分号就切。
    private static func joinedOpenItems(_ s: String) -> [String] {
        let parts = splitItems(s)
        guard parts.contains(where: endsWithTaskID) else { return parts }
        var out: [String] = []
        var buf = ""
        for p in parts {
            buf = buf.isEmpty ? p : buf + "；" + p
            if endsWithTaskID(buf) {
                out.append(buf)
                buf = ""
            }
        }
        if !buf.isEmpty { out.append(buf) }
        return out
    }

    private static func endsWithTaskID(_ s: String) -> Bool {
        s.range(of: "[（(]t_[A-Za-z0-9]+[)）]\\s*$", options: .regularExpression) != nil
    }

    private static func splitItems(_ s: String) -> [String] {
        s.components(separatedBy: CharacterSet(charactersIn: "；;"))
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    private static func splitNote(_ s: String) -> (text: String, note: String) {
        guard let r = s.range(of: "[（(]([^（）()]*)[)）]\\s*$", options: .regularExpression) else {
            return (s.trimmingCharacters(in: .whitespaces), "")
        }
        let head = String(s[..<r.lowerBound]).trimmingCharacters(in: .whitespaces)
        var inner = String(s[r]).trimmingCharacters(in: .whitespaces)
        if inner.count >= 2 {
            inner = String(inner.dropFirst().dropLast()).trimmingCharacters(in: .whitespaces)
        }
        return (head.isEmpty ? s : head, inner)
    }

    static func copyText(_ ledger: Ledger) -> String {
        var lines = ["台账核对：共 \(ledger.total) 项，完成 \(ledger.completed) 项，未完成 \(ledger.open.count) 项"]
        for item in ledger.open {
            lines.append("- " + (item.id.isEmpty ? "" : "[\(item.id)] ") + item.text)
        }
        if !ledger.dropped.isEmpty {
            lines.append("已放弃 \(ledger.dropped.count) 项：")
            for item in ledger.dropped {
                lines.append("- " + item.text + (item.note.isEmpty ? "" : "（\(item.note)）"))
            }
        }
        return lines.joined(separator: "\n")
    }

    // MARK: - 正则取值

    private struct Match {
        var groups: [String]
        var range: NSRange
        var source: NSString

        func group(_ i: Int) -> String { groups.indices.contains(i) ? groups[i] : "" }
        var rest: String { source.substring(from: NSMaxRange(range)) }
        var prefix: String { source.substring(to: range.location) }
    }

    private static func match(_ pattern: String, _ s: String,
                              options: NSRegularExpression.Options = []) -> Match? {
        guard let re = try? NSRegularExpression(pattern: pattern, options: options) else { return nil }
        let ns = s as NSString
        guard let m = re.firstMatch(in: s, options: [], range: NSRange(location: 0, length: ns.length)) else {
            return nil
        }
        var groups: [String] = []
        for i in 0..<m.numberOfRanges {
            let r = m.range(at: i)
            groups.append(r.location == NSNotFound ? "" : ns.substring(with: r))
        }
        return Match(groups: groups, range: m.range, source: ns)
    }
}
