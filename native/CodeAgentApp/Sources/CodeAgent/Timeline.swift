import Foundation

extension TimelineItem {
    /// 把后端 31 类事件映射成时间线一行。噪音大的（token/budget/phase）不入列，交给头部状态显示。
    static func from(event: String, payload p: J, maxDetail: Int) -> TimelineItem? {
        // 逐字增量与每轮预算/阶段变化不入列：一次补发历史上万条，会把真正的事件挤出上限
        // todos/tasks 与 B/S 一致不进事件流：只驱动「本轮概览」，过程行由 TodoWrite 工具卡呈现
        // compacting 按用户要求不入列：只保留 compressed 结果行
        if event == "token" || event == "budget" || event == "phase"
            || event == "todos" || event == "tasks" || event == "compacting" { return nil }
        var level: Level = .info
        var icon = "•"
        var title = event
        var detail = ""
        var full = ""

        switch event {
        case "session_start":
            icon = "🚀"; title = "会话开始"
            detail = "\(p["mode"].text) · \(p["model"].text) · \(p["workspace"].text)"
        case "hello":
            icon = "🔌"; title = "事件流已连接"
            detail = "会话 \(p["session_id"].text) · 待审批 \(p["pending_approvals"].array.count) 条"
        case "replay_notice":
            icon = "↺"; title = "补发历史事件"
            detail = p["note"].text.isEmpty ? p["source"].text : p["note"].text
        case "user_message":
            // B/S：排队中的用户消息只进队列面板，不成行、不切段
            if p["queued"].boolOr() { return nil }
            if p["internal"].boolOr() {
                // 子代理回执是宿主注入的续跑输入，不渲染成「你」；正文 JSON 留给子任务卡
                icon = "↩︎"; title = "子代理回执"; level = .info
                let raw = p["text"].text
                detail = clip(raw.components(separatedBy: "\n").first ?? raw, maxDetail)
                break
            }
            icon = "🧑"; title = "你"; level = .info
            detail = clip(p["text"].text.isEmpty ? p["content"].text : p["text"].text, maxDetail)
        case "message":
            let role = p["role"].text
            let content = p["content"].text
            // B/S 同款：只渲染有正文的 assistant 消息。空内容=纯工具调用消息，tool 回包也不单独成行
            if role != "assistant" || content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return nil
            }
            icon = "🤖"; title = "助手"; level = .info
            detail = clip(content, maxDetail)
            full = content
        case "thinking":
            icon = "💭"; title = "思考"; level = .think
            // 后端按 delta 逐字推，这里取 delta，连续几条由 appendTimeline 合并成一行
            let d = p["delta"].text.isEmpty ? p["content"].text : p["delta"].text
            detail = clip(d, maxDetail)
            full = d
        case "tool_call":
            let tool = p["name"].text.isEmpty ? p["tool"].text : p["name"].text
            icon = "🔧"; title = "第 \(p["round"].text) 轮 · \(tool)"; level = .tool
            detail = clip(argsSummary(p["args"]), maxDetail)
        case "tool_result":
            let ok = p["ok"].boolOr(true)
            icon = ok ? "✅" : "❌"; title = ok ? "工具完成" : "工具失败"; level = ok ? .ok : .error
            detail = clip(p["text"].text, maxDetail)
            if let ms = p["duration_ms"].int { detail += "\n耗时 \(ms) ms" }
        case "permission_ask":
            // B/S 同款：permission_ask 不进事件流，审批卡只出现在 #approvals 固定区（原生 ApprovalTray）
            return nil
        case "question_ask":
            // 提问卡由 AskCardView 自定义渲染：这里只提供行身份与兜底摘要
            let qs = p["questions"].array
            icon = "🙋"; title = "需要你拍板"; level = .warn
            detail = qs.first?["question"].text ?? ""
        case "question_result":
            // 结果原地回写到 question_ask 行，不单独成行
            return nil
        case "permission_result":
            let d = p["decision"].text
            icon = d == "allow" ? "👍" : "🚫"; title = "权限判定"; level = d == "allow" ? .ok : .warn
            var meta: [String] = []
            if !p["by"].text.isEmpty { meta.append(p["by"].text) }
            if !p["scope"].text.isEmpty { meta.append(p["scope"].text) }
            if !p["layer"].text.isEmpty { meta.append("层 " + p["layer"].text) }
            detail = [p["tool"].text, meta.joined(separator: " · "), p["reason"].text]
                .filter { !$0.isEmpty }.joined(separator: "\n")
        case "cost_notice":
            icon = "¥"; title = "成本提醒"; level = .warn
            detail = p["message"].text.isEmpty ? p["note"].text : p["message"].text
        case "cost_estimate":
            // 开轮前预估：只作提示不阻断，warning 时升为警示行
            let sym = p["currency"].text == "USD" ? "$" : "¥"
            icon = "¥"
            title = "本轮预估 · \(sym)\(String(format: "%.4f", p["amount"].doubleOr(0)))"
            var bits: [String] = []
            if p["priced"].exists, !p["priced"].boolOr(true) { bits.append("模型未定价，金额仅供参考") }
            if let hit = p["hit_rate"].double, hit > 0 {
                bits.append("缓存命中 \(String(format: "%.1f", hit * 100))%")
            }
            let occ = p["occupancy_tokens"].intOr(0)
            if occ > 0 { bits.append("占用 \(occ) tokens") }
            if let spent = p["spent"].double, spent > 0 {
                bits.append("已花 \(sym)\(String(format: "%.4f", spent))")
            }
            let warn = p["warning"].text
            if !warn.isEmpty { level = .warn; bits.append(warn) }
            detail = bits.joined(separator: " · ")
        case "model_switch":
            icon = "⇄"; title = "模型切换"; level = .info
            let from = p["from"].text
            let to = p["to"].text.isEmpty ? p["next"].text : p["to"].text
            detail = "\(from.isEmpty ? "" : from + " → ")\(to)\n\(p["reason"].text)\(p["note"].text)"
        case "compressed":
            icon = "↓"
            let cb = p["before_tokens"].intOr(0)
            let ca = p["after_tokens"].intOr(0)
            title = Self.compactOutcomeText(count: 1, saved: max(0, cb - ca),
                                            kinds: p["kind"].text.isEmpty ? [] : [Self.kindLabel(p["kind"].text)],
                                            p: p)
            level = p["kind"].text.isEmpty || ca > cb ? .warn : .info
            var lines: [String] = []
            let smry = p["summary"].text
            if !smry.isEmpty { lines.append(smry) }
            let warn = p["warnings"].array.map { $0.text }.filter { !$0.isEmpty }
            if !warn.isEmpty { lines.append("告警：" + warn.joined(separator: "；")) }
            detail = lines.joined(separator: "\n")
            full = detail
        case "error":
            icon = "⚠️"; title = "运行错误 · \(p["code"].text)"; level = .error
            let msg = p["message"].text.isEmpty ? p["error"].text : p["message"].text
            detail = msg + (p["recoverable"].boolOr(false) ? "（可恢复）" : "")
        case "result":
            let status = p["status"].text.lowercased()
            let stop = p["stop_reason"].text
            icon = stop == "blocked" ? "⛔" : status == "success" ? "🏁" : status == "partial" ? "⚠️" : "⛔"
            title = stop == "blocked" ? "本轮阻塞 · 待用户决定" : "本轮结束"
            level = stop == "blocked" ? .error : status == "success" ? .ok : status == "partial" ? .warn : .error
            // 与 B/S 一致：最终答复抽进「结果汇总」块，本卡只留 stop 与指标
            detail = "stop=\(stop.isEmpty ? "unknown" : stop)"
        case "todos":
            icon = "☑️"; title = "TODO 更新"
            detail = todosText(p)
        case "tasks":
            icon = "🗂"; title = "任务台账"
            detail = tasksText(p)
        case "subagent_start", "subagent_progress", "subagent_done":
            icon = "🤖"
            let desc = p["description"].text.isEmpty ? p["task_id"].text : p["description"].text
            let status = subStatus(p)
            title = "子代理 · \(desc) · \(Self.subLabel(status))"
            level = ["completed": Level.ok, "failed": Level.error, "timeout": Level.error,
                     "cancelled": Level.warn][status] ?? .tool
            detail = Self.subagentText(p, status: status)
        case "worktree":
            icon = "🌿"; title = "worktree"; level = .info
            detail = "\(p["path"].text) \(p["branch"].text)"
        case "workspace_lock":
            icon = "🔒"; title = "工作区锁"; level = .warn
            detail = p["holder"].text.isEmpty ? p["message"].text : p["holder"].text
        case "checkpoint_reverted":
            icon = "⏪"; title = "已回退检查点"; level = .warn
            detail = "从第 \(p["from_round"].text) 轮起，恢复 \(p["files"].array.count) 个文件"
        case "plan_approved":
            icon = "📋"; title = "计划已通过"; level = .ok
            detail = clip(p["plan"].text, 1500)
        case "command_result":
            icon = "⌘"; title = "斜杠命令"
            detail = clip(p["output"].text.isEmpty ? p["text"].text : p["output"].text, maxDetail)
        default:
            icon = "•"; title = event
            detail = clip(String(describing: p.dict), 400)
        }

        return item(event: event, p: p, level: level, icon: icon, title: title, detail: detail,
                    maxDetail: maxDetail, full: full)
    }

    private static func item(event: String, p: J, level: Level, icon: String, title: String,
                             detail: String, maxDetail: Int, full: String = "") -> TimelineItem {
        // 回放事件带落盘 ts：按事件时间还原耗时（B/S replayClock 同口径），实时事件用墙钟
        var it = TimelineItem(id: UUID(), ts: eventTime(p) ?? Date(), event: event, level: level, icon: icon,
                              title: title, detail: detail, payload: p,
                              before: nil, after: nil, collapsed: detail.count > 400)
        it.fullText = full
        if event == "tool_call" {
            it.toolName = p["name"].text.isEmpty ? p["tool"].text : p["name"].text
            it.toolUseID = p["tool_use_id"].text.isEmpty ? nil : p["tool_use_id"].text
            it.roundNo = p["round"].intOr(0)
        }
        if event.hasPrefix("subagent_"), !p["task_id"].text.isEmpty { it.subID = p["task_id"].text }
        return it
    }

    /// 回放时从 assistant message 的 thinking/thinking_ms 重建「已思考」行
    /// （服务端不逐条落 thinking 增量，只把整段思考挂在消息上）
    static func replayThinking(fromMessage p: J, maxDetail: Int) -> TimelineItem? {
        let text = p["thinking"].text
        guard !text.isEmpty else { return nil }
        guard var t = from(event: "thinking",
                           payload: J(["delta": text, "message_id": p["message_id"].text]),
                           maxDetail: maxDetail) else { return nil }
        let end = eventTime(p) ?? Date()
        t.ts = end.addingTimeInterval(-Double(p["thinking_ms"].intOr(0)) / 1000)
        t.endedAt = end
        return t
    }

    /// tool_result 回写进配对的 tool_call 行（对应 B/S S.cards[tool_use_id] 更新）
    static func applyResult(_ it: inout TimelineItem, _ p: J) {
        let ok = p["ok"].boolOr(true)
        it.resulted = true
        it.okFlag = ok
        it.level = ok ? .ok : .error
        it.durationMs = p["duration_ms"].int
        it.resultAt = eventTime(p) ?? Date()
        it.resultText = p["text"].string
        it.truncatedFlag = p["truncated"].boolOr(false)
        let dur = it.durationMs.map { " · \($0)ms" } ?? ""
        let out = clip(p["text"].text, 300)
        it.detail = it.detail + "\n" + (ok ? "✓" : "✗") + dur + (out.isEmpty ? "" : "\n" + out)
        let ch = p["change"]
        if ch.exists {
            it.changePath = ch["path"].string
            it.before = ch["before"].string
            it.after = ch["after"].string
            // 只为卡头 +/- 徽标计数：回放时对整份文件做 LCS（O(行数²) DP）会把主线程拖垮，
            // 与 Web 一致按公共前后缀统计；精细对齐留给展开后 DiffViewer 现算
            let (add, del) = Self.lineChangeStat(ch["before"].string ?? "", ch["after"].string ?? "")
            it.addLines = add
            it.delLines = del
        }
    }

    /// 公共前后缀行匹配后的增删行数（B/S diffLineArrays 同口径），O(行数)
    static func lineChangeStat(_ a: String, _ b: String) -> (add: Int, del: Int) {
        let xs = a.isEmpty ? [] : a.components(separatedBy: "\n")
        let ys = b.isEmpty ? [] : b.components(separatedBy: "\n")
        let m = min(xs.count, ys.count)
        var p = 0
        while p < m, xs[p] == ys[p] { p += 1 }
        var s = 0
        while s < m - p, xs[xs.count - 1 - s] == ys[ys.count - 1 - s] { s += 1 }
        return (ys.count - p - s, xs.count - p - s)
    }

    /// B/S TOOL_LABELS 同款中文工具名
    static func toolLabel(_ name: String) -> String {
        switch name {
        case "WriteFile", "Write": return "写入文件"
        case "EditFile", "Edit": return "编辑文件"
        case "ReadFile", "Read": return "读取文件"
        case "Bash", "Shell": return "终端命令"
        case "Glob": return "搜索文件"
        case "Grep": return "搜索内容"
        case "WebFetch": return "抓取网页"
        case "WebSearch": return "联网搜索"
        case "Task": return "子任务"
        case "Browser": return "浏览器"
        case "TodoWrite", "TodoList": return "更新待办"
        default: return name
        }
    }

    /// B/S argSummary 同款单行参数摘要
    static func webArgSummary(name: String, _ args: J) -> String {
        if !args["command"].isNull { return clip1(args["command"].text, 80) }
        if !args["pattern"].isNull { return args["pattern"].text }
        if !args["file_path"].isNull { return args["file_path"].text }
        if !args["path"].isNull { return args["path"].text }
        if !args["url"].isNull { return args["url"].text }
        if !args["todos"].array.isEmpty { return "\(args["todos"].array.count) 项" }
        if !args["operations"].array.isEmpty {
            let first = args["operations"].array[0]
            let hint = first["content"].text.isEmpty ? first.string ?? "" : first["content"].text
            return "\(args["operations"].array.count) 项" + (hint.isEmpty ? "" : " · " + clip1(hint, 40))
        }
        if !args["action"].isNull { return args["action"].text }
        let k = args.dict.keys.sorted()
        guard let k0 = k.first else { return "" }
        let v = args[k0]
        let text: String
        if !v.array.isEmpty { text = "\(v.array.count) 项" }
        else if v.raw is [String: Any] { text = "\(v.keys.count) 个字段" }
        else { text = v.text }
        return k0 + "=" + clip1(text, 60)
    }

    static func clip1(_ s: String, _ max: Int) -> String {
        s.count > max ? String(s.prefix(max)) : s
    }

    /// B/S thinkSnippet 同款：压平取前 72 字
    static func thinkSnippet(_ s: String) -> String {
        let flat = s.split(whereSeparator: { $0.isWhitespace || $0.isNewline }).joined(separator: " ")
        return flat.count > 72 ? String(flat.prefix(72)) + "…" : flat
    }

    /// B/S errAgg 同款签名：code + 消息（网关 request_id 每次不同，UUID 先归一化再比较）
    static func errorSig(_ p: J) -> String {
        let code = p["code"].text.isEmpty ? "ERROR" : p["code"].text
        let msg = p["message"].text.isEmpty ? p["error"].text : p["message"].text
        guard let re = try? NSRegularExpression(
            pattern: "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
            options: [.caseInsensitive]) else { return code + "\u{1}" + msg }
        let range = NSRange(msg.startIndex..., in: msg)
        return code + "\u{1}" + re.stringByReplacingMatches(in: msg, range: range, withTemplate: "<id>")
    }

    /// 子代理状态：done 事件的终态在 summary.status 里
    static func subStatus(_ p: J) -> String {
        let s = p["summary"]["status"].text
        return s.isEmpty ? p["status"].text : s
    }

    static func subLabel(_ status: String) -> String {
        switch status {
        case "queued": return "排队中"
        case "running": return "运行中"
        case "completed": return "已完成"
        case "failed": return "失败"
        case "timeout": return "超时"
        case "cancelled": return "已取消"
        default: return status.isEmpty ? "运行中" : status
        }
    }

    /// 子代理卡正文：与 B/S paintSubAgent 同构（meta 行 + 动态 + 工具 + 变更文件 + 待解决问题）
    static func subagentText(_ p: J, status: String) -> String {
        let sum = p["summary"]
        let round = sum["usage"]["rounds"].intOr(p["round"].intOr(0))
        let maxR = p["max_rounds"].intOr(30)
        let tokens = (sum["usage"]["prompt_tokens"].doubleOr() + sum["usage"]["completion_tokens"].doubleOr()
                      + p["prompt_tokens"].doubleOr() + p["completion_tokens"].doubleOr()).rounded()
        var lines: [String] = [
            "\(p["task_id"].text) · \(p["type"].text.isEmpty ? "子任务" : p["type"].text)"
                + " · 轮 \(round)/\(maxR)"
                + " · 工具 \(p["completed_tools"].intOr(0))"
                + (p["failed_tools"].intOr(0) > 0 ? "/\(p["failed_tools"].intOr(0)) 失败" : "")
                + " · Token \(Int(tokens))"
                + " · \(String(format: "%.1f", p["elapsed_ms"].doubleOr(0) / 1000))s"
        ]
        let activity = sum["conclusion"].text.isEmpty
            ? (p["error"].text.isEmpty ? p["activity"].text : p["error"].text)
            : sum["conclusion"].text
        if !activity.isEmpty { lines.append(clip(activity, 600)) }
        var bits: [String] = []
        if !p["current_tool"].text.isEmpty { bits.append("当前工具：\(p["current_tool"].text)") }
        if !p["last_tool"].text.isEmpty { bits.append("最近工具：\(p["last_tool"].text)") }
        if !p["workspace"].text.isEmpty { bits.append("工作区：\(p["workspace"].text)") }
        if !bits.isEmpty { lines.append(bits.joined(separator: " · ")) }
        let changed = sum["changed_files"].array.isEmpty ? p["changed_files"].array : sum["changed_files"].array
        if !changed.isEmpty {
            let names = changed.map { J($0)["path"].text.isEmpty ? J($0).string ?? String(describing: $0) : J($0)["path"].text }
            lines.append("修改文件 \(names.count)：\n" + clip(names.joined(separator: "\n"), 600))
        }
        let open = sum["open_questions"].array
        if !open.isEmpty {
            lines.append("待解决问题 \(open.count)：\n" + clip(open.map { $0.string ?? String(describing: $0) }.joined(separator: "\n"), 400))
        }
        return lines.joined(separator: "\n")
    }

    // 回放 20 万条事件时逐条 new 一个 ISO8601DateFormatter 会拖垮主线程，共享单例
    private static let isoFrac: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()
    private static let isoPlain: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f
    }()

    /// 事件落盘时间（replay 事件才有），解析失败返回 nil
    static func eventTime(_ p: J) -> Date? {
        let raw = p["ts"].text
        guard !raw.isEmpty else { return nil }
        return isoFrac.date(from: raw) ?? isoPlain.date(from: raw)
    }

    static func clip(_ s: String, _ max: Int) -> String {
        // 字符数 ≥ 字节数/4，字节都不超必然不用截断：避开长串的 ICU 字素计数
        if s.utf8.count <= max { return s }
        var end = s.startIndex
        var n = 0
        while end < s.endIndex, n < max { end = s.index(after: end); n += 1 }
        return String(s[..<end]) + "\n…（截断 \(s.count - max) 字符）"
    }

    static func fmtTok(_ n: Int) -> String {
        if n >= 1_000_000 { return String(format: "%.1fM", Double(n) / 1_000_000) }
        return n >= 1000 ? String(format: "%.1fk", Double(n) / 1000) : "\(n)"
    }

    /// B/S kindLabel 同款：evict→降级、summary→摘要、manual→手动
    static func kindLabel(_ raw: String) -> String {
        switch raw {
        case "evict": return "降级"
        case "summary": return "摘要"
        case "manual": return "手动"
        default: return raw
        }
    }

    /// B/S compactOutcomeLine 同款文案（单条 / ×N 合并 / 仅告警）
    static func compactOutcomeText(count: Int, saved: Int, kinds: [String], p: J) -> String {
        let cb = p["before_tokens"].intOr(0)
        let ca = p["after_tokens"].intOr(0)
        if kinds.isEmpty {
            return "上下文压缩告警 · \(fmtTok(cb)) → \(fmtTok(ca)) tokens"
        }
        let merged = p["merged_previous_summary"].boolOr(false)
        if count > 1 {
            return "上下文压缩 ×\(count) · \(kinds.joined(separator: "/")) · 累计节省 \(fmtTok(max(0, saved))) tokens"
                + " · 最新 \(fmtTok(cb)) → \(fmtTok(ca))"
                + (merged ? " · 已合并历史摘要" : "")
        }
        return "上下文压缩 · \(kinds.joined(separator: "/")) · \(fmtTok(cb)) → \(fmtTok(ca)) tokens"
            + "（\(ca > cb ? "增加" : "节省") \(fmtTok(abs(cb - ca)))）"
            + (merged ? " · 已合并历史摘要" : "")
    }

    /// 事件附带的文件路径（tool_call 的 args.file_path / args.path），时间线里渲染成可点链接
    var filePath: String? {
        let args = payload["args"]
        if !args["file_path"].text.isEmpty { return args["file_path"].text }
        if event == "tool_call", !args["path"].text.isEmpty { return args["path"].text }
        if event == "worktree", !payload["path"].text.isEmpty { return payload["path"].text }
        return nil
    }

    /// 工具参数摘要：Bash 显示命令，文件类显示路径，其余按键值截断。
    static func argsSummary(_ args: J) -> String {
        if !args["command"].isNull { return args["command"].text }
        if !args["file_path"].isNull {
            var s = args["file_path"].text
            if !args["old_string"].isNull { s += "\n- " + clip(args["old_string"].text, 300) }
            if !args["new_string"].isNull { s += "\n+ " + clip(args["new_string"].text, 300) }
            if !args["content"].isNull { s += "\n+ " + clip(args["content"].text, 300) }
            return s
        }
        if !args["pattern"].isNull { return "pattern: \(args["pattern"].text)" }
        let parts = args.dict.sorted { $0.key < $1.key }.map { k, v -> String in
            "\(k)=\(clip(J(v).string ?? String(describing: v), 120))"
        }
        return parts.joined(separator: "  ")
    }

    static func todosText(_ p: J) -> String {
        let rows = p["todos"].array.isEmpty ? p.array : p["todos"].array
        return rows.map { "· [\($0["status"].text)] \($0["content"].text.isEmpty ? $0["title"].text : $0["content"].text)" }
            .joined(separator: "\n")
    }

    static func tasksText(_ p: J) -> String {
        let rows = p["tasks"].array
        return rows.map { t -> String in
            let subs = t["subtasks"].array.map { "  - [\($0["status"].text)] \($0["title"].text)" }
            return (["· [\(t["status"].text)] \(t["title"].text)"] + subs).joined(separator: "\n")
        }.joined(separator: "\n")
    }
}

/// 提问卡渲染视图的派生数据：题面/选项来自 question_ask 载荷，结果来自原地回写的 askResult
extension TimelineItem {
    var askQuestions: [AskQuestion] {
        payload["questions"].array.map { q in
            AskQuestion(
                question: q["question"].text,
                header: q["header"].text,
                multi: q["multi_select"].boolOr(),
                options: q["options"].array.map {
                    AskOption(label: $0["label"].text, description: $0["description"].text)
                }
            )
        }
    }

    var askAnswerLines: [AskAnswerLine] {
        (askResult?["answers"].array ?? []).map { a in
            AskAnswerLine(question: a["question"].text,
                          selected: a["selected"].array.map { $0.text },
                          other: a["other"].text)
        }
    }

    var askStatus: String { askResult?["status"].text ?? "" }
    var askNote: String { askResult?["note"].text ?? "" }
}
