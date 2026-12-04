import Foundation

extension TimelineItem {
    /// 把后端 31 类事件映射成时间线一行。噪音大的（token/budget/phase）不入列，交给头部状态显示。
    static func from(event: String, payload p: J, maxDetail: Int) -> TimelineItem? {
        // 逐字增量与每轮预算/阶段变化不入列：一次补发历史上万条，会把真正的事件挤出上限
        if event == "token" || event == "budget" || event == "phase" { return nil }
        var level: Level = .info
        var icon = "•"
        var title = event
        var detail = ""
        var before: String?
        var after: String?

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
            icon = "🧑"; title = "你"; level = .info
            detail = clip(p["text"].text.isEmpty ? p["content"].text : p["text"].text, maxDetail)
        case "message":
            let role = p["role"].text
            if role == "assistant" {
                icon = "🤖"; title = "助手"; level = .info
                detail = clip(p["content"].text, maxDetail)
            } else if role == "tool" {
                icon = "📄"; title = "工具输出"; level = .tool
                detail = clip(p["content"].text, maxDetail)
            } else {
                icon = "💬"; title = role.isEmpty ? "消息" : role
                detail = clip(p["content"].text, maxDetail)
            }
        case "thinking":
            icon = "💭"; title = "思考"; level = .think
            // 后端按 delta 逐字推，这里取 delta，连续几条由 appendTimeline 合并成一行
            detail = clip(p["delta"].text.isEmpty ? p["content"].text : p["delta"].text, maxDetail)
        case "tool_call":
            let tool = p["name"].text.isEmpty ? p["tool"].text : p["name"].text
            icon = "🔧"; title = "第 \(p["round"].text) 轮 · \(tool)"; level = .tool
            detail = clip(argsSummary(p["args"]), maxDetail)
            let ch = p["change"]
            if ch.exists {
                before = ch["before"].string
                after = ch["after"].string
            }
        case "tool_result":
            let ok = p["ok"].boolOr(true)
            icon = ok ? "✅" : "❌"; title = ok ? "工具完成" : "工具失败"; level = ok ? .ok : .error
            detail = clip(p["text"].text, maxDetail)
            if let ms = p["duration_ms"].int { detail += "\n耗时 \(ms) ms" }
        case "permission_ask":
            icon = "⏸"; title = "待审批 · \(p["tool"].text)"; level = .warn
            detail = "\(p["reason"].text)\n\(p["detail"].text)\n\(argsSummary(p["args"]))"
        case "permission_result":
            let d = p["decision"].text
            icon = d == "allow" ? "👍" : "🚫"; title = "审批结果 · \(d)"; level = d == "allow" ? .ok : .warn
            detail = "\(p["scope"].text) · \(p["by"].text)"
        case "cost_notice":
            icon = "¥"; title = "成本提醒"; level = .warn
            detail = p["message"].text.isEmpty ? p["note"].text : p["message"].text
        case "model_switch":
            icon = "⇄"; title = "模型切换"; level = .info
            let from = p["from"].text
            let to = p["to"].text.isEmpty ? p["next"].text : p["to"].text
            detail = "\(from.isEmpty ? "" : from + " → ")\(to)\n\(p["reason"].text)\(p["note"].text)"
        case "compacting":
            icon = "♻️"; title = "压缩上下文"; level = .warn
            detail = "占用 \(p["total"].text) tokens"
        case "compressed":
            icon = "🗜"; title = "已压缩"; level = .warn
            detail = "\(p["before"].text) → \(p["after"].text) tokens"
        case "error":
            icon = "⚠️"; title = "错误"; level = .error
            detail = clip(p["message"].text.isEmpty ? p["error"].text : p["message"].text, maxDetail)
        case "result":
            let status = p["status"].text
            icon = status == "success" ? "🏁" : "⛔"
            title = "本轮结束 · \(status)"; level = status == "success" ? .ok : .error
            detail = """
            \(p["stop_reason"].text) · \(p["turn_rounds"].text) 轮 · \
            in \(p["prompt_tokens"].text) / out \(p["completion_tokens"].text) / cache \(p["cache_hit_tokens"].text)
            \(clip(p["final_text"].text, 1200))
            """
        case "todos":
            icon = "☑️"; title = "TODO 更新"
            detail = todosText(p)
        case "tasks":
            icon = "🗂"; title = "任务台账"
            detail = tasksText(p)
        case "subagent_start":
            icon = "🤖"; title = "子代理启动 · \(p["type"].text)"; level = .info
            detail = clip(p["prompt"].text, 600)
        case "subagent_progress":
            icon = "🤖"; title = "子代理进展"; level = .tool
            detail = clip(p["text"].text, 800)
        case "subagent_done":
            icon = "🤖"; title = "子代理完成"; level = .ok
            detail = clip(p["result"].text.isEmpty ? p["text"].text : p["result"].text, 1200)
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
        case "queue_changed":
            icon = "⏳"; title = "消息队列变化"
            detail = "\(p["queue"].array.count) 条排队"
        case "command_result":
            icon = "⌘"; title = "斜杠命令"
            detail = clip(p["output"].text.isEmpty ? p["text"].text : p["output"].text, maxDetail)
        default:
            icon = "•"; title = event
            detail = clip(String(describing: p.dict), 400)
        }

        return TimelineItem(id: UUID(), ts: Date(), event: event, level: level, icon: icon,
                            title: title, detail: detail, payload: p,
                            before: before, after: after, collapsed: detail.count > 400)
    }

    static func clip(_ s: String, _ max: Int) -> String {
        guard s.count > max else { return s }
        return String(s.prefix(max)) + "\n…（截断 \(s.count - max) 字符）"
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
