import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - B/S 同款事件流分组卡

/// 时间线一段：卡外单行，或一次「执行中 → 执行完成」的整轮
enum TimelineGroup: Identifiable {
    case plain(TimelineItem)
    case turn(TurnSlice)
    var id: UUID {
        switch self {
        case .plain(let item): return item.id
        case .turn(let t): return t.id
        }
    }
}

/// 一轮执行：user_message 之后、result 之前的过程事件
struct TurnSlice {
    let items: [TimelineItem]
    let result: TimelineItem?
    /// 是否本轮最后一段：中途注入的用户消息（如压缩摘要）会切段，只有末段仍在执行
    var isLast = false
    /// 提问卡把一轮切成两段：前半段并未结束，而是在等用户作答
    var awaiting = false
    /// 以首个过程事件为稳定身份，result 到达前后不重建视图
    var id: UUID { items.first?.id ?? result?.id ?? UUID() }
    var startedAt: Date { items.first?.ts ?? result?.ts ?? Date() }
}

/// 轮内渲染块：文件类工具按轮次聚合成「轮次 N · 文件变更」步卡
enum TurnChunk: Identifiable {
    case single(TimelineItem)
    case step([TimelineItem])
    var id: UUID {
        switch self {
        case .single(let it): return it.id
        case .step(let its): return its[0].id
        }
    }
}

/// 左侧轨道点 + 竖线（对应 B/S .rail）
struct RailDot: View {
    enum Status { case running, ok, fail, info }
    let status: Status
    init(_ s: Status = .ok) { status = s }
    private var color: Color {
        switch status {
        case .running: return DS.warn
        case .ok: return DS.ok
        case .fail: return DS.err
        case .info: return DS.dim2
        }
    }
    var body: some View {
        ZStack(alignment: .top) {
            Rectangle().fill(DS.line).frame(width: 1).offset(y: 13)
            Circle().fill(color).frame(width: 7, height: 7)
                .overlay(Circle().stroke(DS.bg, lineWidth: 1.5))
        }
        .frame(width: 13)
        .frame(maxHeight: .infinity, alignment: .top)
    }
}

/// 行内「进行中」转圈：虚线圆自转，替代静态 glyph
struct SpinCircle: View {
    var color: Color = DS.warn
    var size: CGFloat = 11
    var body: some View {
        // 用 AppKit 原生转圈：动画在图层内自绘。TimelineView(.animation) 每帧都会提交一次
        // SwiftUI 事务，长轮次等待期间 NSWindow 会跟着逐帧重算结构区域（整棵视图树），空闲也烧 30%+
        ProgressView()
            .progressViewStyle(.circular)
            .controlSize(.small)
            .tint(color)
            .scaleEffect(size / 16.0)
            .frame(width: size, height: size)
    }
}

/// 胶囊复制按钮：点击后 1.2 秒变「已复制」（对应 B/S 复制结果 / 复制）
struct CopyPill: View {
    let text: String
    var label = "复制结果"
    let state: AppState
    private var copied: Bool { state.ui.copiedPills.contains(text.hashValue &+ label.hashValue) }
    var body: some View {
        Button {
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(text, forType: .string)
            let key = text.hashValue &+ label.hashValue
            state.ui.copiedPills.insert(key)
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) {
                state.ui.copiedPills.remove(key)
            }
        } label: {
            Text(copied ? "已复制" : label).font(DS.mono(10))
                .foregroundStyle(copied ? DS.ok : DS.dim)
                .padding(.horizontal, 7).padding(.vertical, 2)
                .background(DS.panel2, in: Capsule())
                .overlay(Capsule().stroke(DS.line, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

/// 一轮的完整渲染：执行卡 + 结果汇总 + 本轮结束
struct TurnGroupView: View {
    let state: AppState
    let turn: TurnSlice

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if !turn.items.isEmpty {
                TurnCard(state: state, turn: turn)
            }
            if let r = turn.result {
                resultSummary(r)
                TimelineRow(state: state, item: r)
            }
        }
    }

    /// B/S .result-summary：最终答复从折叠区抽出，独立成块（PLAN 模式除外）
    @ViewBuilder
    private func resultSummary(_ r: TimelineItem) -> some View {
        let ft = r.payload["final_text"].text
        let mode = state.snapshot?["mode"].text
        let shaped = ResultSummaryShape.shape(finalText: ft, payload: r.payload)
        if !ft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && mode != "PLAN" {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Text("结果汇总").font(.system(size: 13, weight: .bold)).foregroundStyle(DS.fg)
                    Spacer(minLength: 4)
                    CopyPill(text: shaped.copyText, label: "复制", state: state)
                }
                if !shaped.body.isEmpty {
                    MDBlocksView(source: shaped.body)
                }
                if let ledger = shaped.ledger {
                    LedgerSummaryView(ledger: ledger)
                }
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                .stroke(DS.line, lineWidth: 1))
            .padding(.vertical, 2)
        }
    }
}

/// 「正在执行中 / 执行完成 · N秒」折叠卡（对应 B/S details.card.run-timeline）
struct TurnCard: View {
    let state: AppState
    let turn: TurnSlice

    private var running: Bool { (turn.isLast || turn.awaiting) && turn.result == nil }
    private var failed: Bool {
        guard let s = turn.result?.payload["status"].text.lowercased() else { return false }
        return s != "success" && s != "partial"
    }
    private var open: Bool { state.ui.turnOverride[turn.id] ?? state.ui.allDetail ?? running }

    private func secs(_ now: Date) -> Int {
        // B/S timelineSeconds：本卡自己的墙钟时长；active_ms 是会话累计时长，不能用作轮时长
        guard let r = turn.result else {
            return max(0, Int(now.timeIntervalSince(turn.startedAt)))
        }
        return max(0, Int(r.ts.timeIntervalSince(turn.startedAt)))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                state.ui.turnOverride[turn.id] = !open
            } label: {
                HStack(spacing: 7) {
                    Image(systemName: open ? "chevron.down" : "chevron.right")
                        .font(.system(size: 9, weight: .semibold)).foregroundStyle(DS.dim)
                    if running {
                        Circle().fill(DS.warn).frame(width: 7, height: 7)
                    } else {
                        Image(systemName: failed ? "xmark.circle.fill" : "checkmark.circle.fill")
                            .font(.system(size: 11)).foregroundStyle(failed ? DS.err : DS.ok)
                    }
                    Text(running ? (turn.awaiting ? "等待你的选择" : "正在执行中") : failed ? "执行失败" : "执行完成")
                        .font(.system(size: 12.5, weight: .semibold)).foregroundStyle(DS.fg)
                    if running {
                        TimelineView(.periodic(from: .now, by: 1)) { ctx in
                            Text(verbatim: " · \(secs(ctx.date))秒").font(DS.mono(11)).foregroundStyle(DS.sub)
                        }
                    } else {
                        Text(verbatim: " · \(secs(Date()))秒").font(DS.mono(11)).foregroundStyle(DS.sub)
                    }
                    Spacer(minLength: 8)
                    Badge(text: running ? (turn.awaiting ? "待选择" : "运行中") : failed ? "失败" : "完成",
                          color: running ? DS.warn : failed ? DS.err : DS.ok)
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if open {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(chunks) { chunk in
                        switch chunk {
                        case .single(let it):
                            bodyRow(it)
                        case .step(let its):
                            RoundStepCard(state: state, items: its, running: running,
                                          total: turn.result?.payload["turn_rounds"].intOr(0) ?? 0)
                        }
                    }
                }
                .padding(.horizontal, 10)
                .padding(.bottom, 6)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
            .stroke(DS.line, lineWidth: 1))
        .padding(.vertical, 2)
        // result 到达即收起（对应 B/S finishTimeline 的 t.open=false）
        .onChange(of: running) { _, live in
            if !live { state.ui.turnOverride[turn.id] = false }
        }
    }

    private var chunks: [TurnChunk] {
        var out: [TurnChunk] = []
        var stepIndex: [Int: Int] = [:]
        func isFileTool(_ it: TimelineItem) -> Bool {
            ["WriteFile", "EditFile", "Write", "Edit"].contains(it.toolName ?? "")
        }
        for it in turn.items {
            // B/S ensureAgentStep：同一轮的文件类工具归入同一张「轮次 N」步卡（就近插入，不重复建卡）
            if it.event == "tool_call", isFileTool(it) {
                if let idx = stepIndex[it.roundNo], case .step(let its) = out[idx] {
                    out[idx] = .step(its + [it])
                } else {
                    stepIndex[it.roundNo] = out.count
                    out.append(.step([it]))
                }
            } else {
                out.append(.single(it))
            }
        }
        return out
    }

    @ViewBuilder
    private func bodyRow(_ it: TimelineItem) -> some View {
        switch it.event {
        case "tool_call":
            ToolTurnRow(state: state, item: it)
        case "thinking":
            ThinkTurnRow(state: state, item: it)
        case "message":
            AgentTurnRow(state: state, item: it)
        case "compacting", "compressed", "cost_notice", "model_switch", "error":
            CompactTurnRow(state: state, item: it)
        default:
            // permission_result（B/S eventCard「权限判定」）/ subagent_* / plan_approved 沿用整卡样式
            TimelineRow(state: state, item: it)
        }
    }
}

/// 非文件类工具行：标签 + 参数摘要 + 耗时徽标 + 复制结果（对应 B/S tool-card）
struct ToolTurnRow: View {
    let state: AppState
    let item: TimelineItem

    private var name: String { item.toolName ?? "" }
    private var isBash: Bool { name == "Bash" || name == "Shell" }
    private var expanded: Bool { state.ui.expanded.contains(item.id) }
    private var arg: String { TimelineItem.webArgSummary(name: name, item.payload["args"]) }
    private var argsRaw: J { item.payload["args"] }
    private var isPathArg: Bool {
        !argsRaw["file_path"].text.isEmpty || !argsRaw["path"].text.isEmpty
    }
    private var status: RailDot.Status {
        !item.resulted ? .running : (item.okFlag == false ? .fail : .ok)
    }
    private var badgeText: String {
        if !item.resulted { return "运行中" }
        let ms = item.durationMs.map { "\($0)ms" }
        if item.okFlag == false { return "失败" + (ms.map { " · " + $0 } ?? "") }
        let base = isBash ? ("已运行" + (ms.map { " · " + $0 } ?? "")) : (ms ?? "")
        return base.isEmpty ? "完成" : base
    }
    private var badgeColor: Color {
        !item.resulted ? DS.warn : item.okFlag == false ? DS.err : DS.ok
    }
    private var resultText: String { item.resultText ?? "" }
    private var argsJSON: String {
        guard let o = argsRaw.raw, JSONSerialization.isValidJSONObject(o),
              let d = try? JSONSerialization.data(withJSONObject: o, options: [.prettyPrinted, .sortedKeys])
        else { return argsRaw.text }
        return String(data: d, encoding: .utf8) ?? argsRaw.text
    }
    private var canExpand: Bool {
        !argsJSON.isEmpty || !resultText.isEmpty || item.before != nil
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                RailDot(status)
                Text(TimelineItem.toolLabel(name))
                    .font(.system(size: 12, weight: .medium)).foregroundStyle(DS.fg)
                if isPathArg, let fp = item.filePath {
                    Button {
                        Task { state.ui.tab = 1; await state.openFile(path: fp) }
                    } label: {
                        Text(arg.isEmpty ? "—" : arg).font(DS.mono(11)).foregroundStyle(DS.accent2)
                            .lineLimit(1).truncationMode(.middle)
                    }
                    .buttonStyle(.plain)
                    .help(fp)
                } else {
                    Text(arg.isEmpty ? "—" : arg).font(DS.mono(11)).foregroundStyle(DS.sub)
                        .lineLimit(1).truncationMode(.tail)
                }
                Spacer(minLength: 8)
                Badge(text: badgeText, color: badgeColor)
                if !resultText.isEmpty {
                    CopyPill(text: resultText, state: state)
                }
            }
            .padding(.vertical, 5).padding(.trailing, 2)
            .contentShape(Rectangle())
            .onTapGesture { toggle() }
            .help(canExpand ? (expanded ? "点击收起参数与结果" : "点击展开参数与结果") : "")
            if expanded {
                VStack(alignment: .leading, spacing: 6) {
                    if !argsJSON.isEmpty {
                        codeBlock(argsJSON, tone: DS.dim)
                    }
                    if let b = item.before, let a = item.after {
                        DiffViewer(before: b, after: a, mode: state.ui.diffMode,
                                   onlyChanged: !state.ui.diffScopeAll)
                    } else if !resultText.isEmpty {
                        // pre.result：等宽多行，可选中
                        ScrollView(.vertical) {
                            Text(resultText).font(DS.mono(11)).foregroundStyle(DS.sub)
                                .textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                        }.frame(maxHeight: 260)
                        .padding(8)
                        .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
                    }
                }
                .padding(.leading, 21).padding(.bottom, 6)
            }
        }
    }

    private func codeBlock(_ s: String, tone: Color) -> some View {
        Text(s).font(DS.mono(11)).foregroundStyle(tone)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(8)
            .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
    }

    private func toggle() {
        if state.ui.expanded.contains(item.id) { state.ui.expanded.remove(item.id) }
        else { state.ui.expanded.insert(item.id) }
    }
}

/// AGENT 文本块：B/S .row.assistant 同款 —— 2px 灰左线 + 右半圆角浅底，
/// 「AGENT」小字距标签 + Markdown 正文 + 复制
struct AgentTurnRow: View {
    let state: AppState
    let item: TimelineItem
    private var src: String { item.fullText.isEmpty ? item.detail : item.fullText }
    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            RailDot(.info)
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    Text("AGENT")
                        .font(DS.mono(10, .semibold))
                        .foregroundStyle(DS.dim2)
                        .kerning(0.8)
                    Spacer(minLength: 4)
                    CopyPill(text: src, label: "复制", state: state)
                }
                MDBlocksView(source: src)
            }
            .padding(.horizontal, 10).padding(.vertical, 7)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                UnevenRoundedRectangle(topLeadingRadius: 0, bottomLeadingRadius: 0,
                                       bottomTrailingRadius: DS.rMD, topTrailingRadius: DS.rMD,
                                       style: .continuous)
                    .fill(DS.panel.opacity(0.6))
            )
            .overlay(alignment: .leading) {
                Rectangle().fill(DS.line2).frame(width: 2)
            }
        }
        .padding(.vertical, 4)
    }
}

/// 思考行：B/S details.think 同款——运行中默认展开正文（左侧竖线），结束后折叠成「已思考 · 片段 · N秒」
struct ThinkTurnRow: View {
    let state: AppState
    let item: TimelineItem
    private var expanded: Bool { state.ui.expanded.contains(item.id) }
    private var live: Bool { item.endedAt == nil }
    private var secs: Int {
        guard let e = item.endedAt else { return 0 }
        return max(1, Int(e.timeIntervalSince(item.ts)))
    }
    private var src: String { item.fullText.isEmpty ? item.detail : item.fullText }
    private var bodyShown: Bool { live || expanded }
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 6) {
                PulseStar(active: live)
                Text(live ? "思考中…" : "已思考 · \(TimelineItem.thinkSnippet(src)) · \(secs)秒")
                    .font(.system(size: 11.5)).foregroundStyle(DS.sub).italic()
                    .lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
            }
            .padding(.vertical, 4).padding(.leading, 2).padding(.trailing, 2)
            .contentShape(Rectangle())
            .onTapGesture { toggle() }
            if bodyShown, !src.isEmpty {
                Text(src).font(DS.mono(11.5)).italic().foregroundStyle(DS.dim)
                    .lineSpacing(3).textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.leading, 10).padding(.trailing, 2).padding(.bottom, 6)
                    .overlay(alignment: .leading) {
                        Rectangle().fill(DS.line2).frame(width: 2)
                    }
                    .padding(.leading, 6)
            }
        }
    }
    private func toggle() {
        if state.ui.expanded.contains(item.id) { state.ui.expanded.remove(item.id) }
        else { state.ui.expanded.insert(item.id) }
    }
}

/// 「✦」思考标记：运行中做呼吸闪烁（对应 B/S details.think summary::before 的 tlPulse）
struct PulseStar: View {
    let active: Bool
    var body: some View {
        if active {
            TimelineView(.periodic(from: .now, by: 0.4)) { ctx in
                let t = ctx.date.timeIntervalSinceReferenceDate
                star.opacity(0.35 + 0.65 * (0.5 + 0.5 * sin(t * 3.6)))
            }
        } else {
            star
        }
    }
    private var star: some View {
        Text("✦").font(.system(size: 10, weight: .bold)).foregroundStyle(DS.accent2)
    }
}

/// 单行紧凑事件：compacting/compressed/cost_notice/model_switch/error/permission_result
struct CompactTurnRow: View {
    let state: AppState
    let item: TimelineItem
    private var expanded: Bool { state.ui.expanded.contains(item.id) }
    private var tone: RailDot.Status {
        switch item.level {
        case .error: return .fail
        case .warn: return .running
        case .ok: return .ok
        default: return .info
        }
    }
    private var firstLine: String {
        item.detail.split(separator: "\n", omittingEmptySubsequences: true)
            .first.map(String.init) ?? ""
    }
    private var multiLine: Bool { item.detail.contains("\n") || item.detail.count > firstLine.count }
    var body: some View {
        HStack(spacing: 8) {
            RailDot(tone)
            Text(item.title).font(.system(size: 12, weight: .medium)).foregroundStyle(DS.fg)
                .lineLimit(1)
            Text(firstLine).font(DS.mono(11)).foregroundStyle(DS.sub)
                .lineLimit(expanded ? nil : 1).truncationMode(.tail)
                .fixedSize(horizontal: false, vertical: true)
            if item.event == "error", item.mergeCount > 1 {
                Badge(text: (item.payload["code"].text.isEmpty ? "ERROR" : item.payload["code"].text)
                      + " ×" + String(item.mergeCount), color: DS.err)
            }
            Spacer(minLength: 4)
            if multiLine {
                Button(expanded ? "收起" : "展开") {
                    if state.ui.expanded.contains(item.id) { state.ui.expanded.remove(item.id) }
                    else { state.ui.expanded.insert(item.id) }
                }
                .buttonStyle(.plain).font(DS.mono(10)).foregroundStyle(DS.accent2)
            }
        }
        .padding(.vertical, 4).padding(.trailing, 2)
        .help(item.fullText.isEmpty ? item.detail : item.fullText)
    }
}

/// 「轮次 N · X秒 N 个文件已修改 +A −M [徽标]」步卡（对应 B/S agent-step-head）
struct RoundStepCard: View {
    let state: AppState
    let items: [TimelineItem]
    let running: Bool
    /// 轮末 result 的 turn_rounds：B/S finalizeTurnSteps 把标题改成「轮次 N/总」
    var total: Int = 0

    private var round: Int { items.first?.roundNo ?? 0 }
    private var allDone: Bool { items.allSatisfy { $0.resulted } }
    private var add: Int { items.reduce(0) { $0 + $1.addLines } }
    private var del: Int { items.reduce(0) { $0 + $1.delLines } }
    private var id: UUID { items[0].id }
    // B/S closeCompletedSteps：完成的步卡自动收起，只有未完成的（当前轮）展开
    private var open: Bool { state.ui.stepOverride[id] ?? !allDone }
    private var secs: Int {
        // B/S stampRoundSecs：步卡时长按本卡首末事件（含结果 ts）还原；回放同样成立
        if let f = items.first?.ts {
            let end = items.compactMap { $0.resultAt ?? $0.ts }.max() ?? f
            return max(0, Int(end.timeIntervalSince(f).rounded()))
        }
        let ms = items.compactMap { $0.durationMs }.reduce(0, +)
        return max(1, Int((Double(ms) / 1000).rounded()))
    }
    private func path(_ it: TimelineItem) -> String {
        if let cp = it.changePath, !cp.isEmpty { return cp }
        let ch = it.payload["change"]
        let p = ch.exists ? ch["path"].text : ""
        return p.isEmpty ? (it.filePath ?? "") : p
    }
    // B/S summarizeFileChanges 口径：成功路径去重计数；先失败后成功不算失败
    private var okPaths: Set<String> {
        Set(items.filter { $0.resulted && $0.okFlag != false }.map { path($0) }.filter { !$0.isEmpty })
    }
    private var failPaths: Set<String> {
        Set(items.filter { $0.resulted && $0.okFlag == false }.map { path($0) }
            .filter { !$0.isEmpty && !okPaths.contains($0) })
    }
    /// agent-step-label：count ? 「N 个文件已修改」 : failed ? 「文件修改失败」 : running ? 「文件变更」 : 「无文件变更」
    private var label: String {
        if !okPaths.isEmpty { return "\(okPaths.count) 个文件已修改" }
        if !failPaths.isEmpty { return "文件修改失败" }
        if !allDone { return "文件变更" }
        return "无文件变更"
    }
    /// badge：running「运行中」/ failed「N 失败」/ count「N 成功」/ else「已完成」，色随 --step-color
    private var badge: (String, Color) {
        if !allDone { return ("运行中", DS.accent) }
        if !failPaths.isEmpty { return ("\(failPaths.count) 失败", DS.err) }
        if !okPaths.isEmpty { return ("\(okPaths.count) 成功", DS.ok) }
        return ("已完成", DS.ok)
    }
    private var stepColor: Color { !allDone ? DS.accent : (failPaths.isEmpty ? DS.ok : DS.err) }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                state.ui.stepOverride[id] = !open
            } label: {
                HStack(spacing: 7) {
                    Image(systemName: open ? "chevron.down" : "chevron.right")
                        .font(.system(size: 8, weight: .semibold)).foregroundStyle(stepColor)
                    Text("轮次 \(round)\(total > round ? "/\(total)" : "")")
                        .font(.system(size: 12, weight: .semibold)).foregroundStyle(DS.fg)
                    Text(verbatim: " · \(secs)秒").font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                    Text(label).font(.system(size: 11)).foregroundStyle(DS.dim)
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 6)
                    if add > 0 { Text("+\(add)").font(DS.mono(11, .bold)).foregroundStyle(DS.addText) }
                    if del > 0 { Text("−\(del)").font(DS.mono(11, .bold)).foregroundStyle(DS.delText) }
                    Badge(text: badge.0, color: badge.1)
                }
                .padding(.horizontal, 10).padding(.vertical, 7)
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if open {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(items) { ChangeItemRow(state: state, item: $0) }
                }
                .padding(.horizontal, 6)
                .padding(.top, 2)
            }
        }
        .padding(.vertical, 2)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// 步卡内一行：路径链接 + 工具名 + ± 行 + 成功耗时 + 对比
struct ChangeItemRow: View {
    let state: AppState
    let item: TimelineItem

    private var ch: J { item.payload["change"] }
    private var path: String {
        if let cp = item.changePath, !cp.isEmpty { return cp }
        let p = ch.exists ? ch["path"].text : ""
        return p.isEmpty ? (item.filePath ?? "") : p
    }
    private var status: RailDot.Status {
        !item.resulted ? .running : (item.okFlag == false ? .fail : .ok)
    }
    private var badge: (String, Color) {
        let ms = item.durationMs.map { " · \($0)ms" } ?? ""
        if !item.resulted { return ("运行中", DS.warn) }
        return item.okFlag == false ? ("失败" + ms, DS.err) : ("成功" + ms, DS.ok)
    }

    var body: some View {
        HStack(spacing: 8) {
            RailDot(status)
            Button {
                Task { state.ui.tab = 1; await state.openFile(path: path) }
            } label: {
                Text(path).font(DS.mono(11)).foregroundStyle(DS.accent2)
                    .lineLimit(1).truncationMode(.middle)
            }
            .buttonStyle(.plain)
            .help(path)
            Text(TimelineItem.toolLabel(item.toolName ?? ""))
                .font(.system(size: 11)).foregroundStyle(DS.sub)
            Spacer(minLength: 4)
            if item.addLines > 0 { Text("+\(item.addLines)").font(DS.mono(10, .bold)).foregroundStyle(DS.addText) }
            if item.delLines > 0 { Text("−\(item.delLines)").font(DS.mono(10, .bold)).foregroundStyle(DS.delText) }
            Badge(text: badge.0, color: badge.1)
            if item.before != nil || item.after != nil {
                Button("对比") { state.showItemDiff(item) }
                    .buttonStyle(.plain).font(DS.mono(10))
                    .foregroundStyle(DS.accent2)
                    .padding(.horizontal, 7).padding(.vertical, 2)
                    .overlay(Capsule().stroke(DS.line, lineWidth: 1))
            }
        }
        .padding(.vertical, 4).padding(.trailing, 2)
    }
}
