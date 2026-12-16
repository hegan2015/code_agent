import SwiftUI
import AppKit
import UniformTypeIdentifiers

/// v2 对话流：扁平稳定块渲染（Qoder 式）。思考折叠、工具单行、唯一最终答复 + 本轮详情。
struct BlockTimelineList: View {
    let state: AppState

    /// nil = 不展示；important 决定「只看重要」下是否保留
    private static func isPrimary(_ b: ConversationBlock) -> Bool? {
        switch b.type {
        case "meta": return nil
        case "notice" where b.scope == "detail" || b.scope == "detail-only": return nil
        default: break
        }
        switch b.type {
        case "user", "question", "approval", "error", "final": return true
        case "assistant_text": return true
        case "thinking", "tool": return false
        case "notice": return b.raw["important"].boolOr() || b.level == "warn"
        default: return true
        }
    }

    /// 单次扫描生成可见窗口 + 活动轮详情挂载点；只渲染最后 N 条，避免长会话全量布局
    private var renderInfo: (shown: [ConversationBlock], hidden: Int, activeTurn: String?) {
        let blocks = state.tlBlocks
        var rows: [ConversationBlock] = []
        rows.reserveCapacity(blocks.count)
        var lastUserIdx = -1
        for (i, b) in blocks.enumerated() {
            if b.type == "user" { lastUserIdx = i }
            guard let important = Self.isPrimary(b) else { continue }
            if state.ui.onlyImportant && !important { continue }
            rows.append(b)
        }
        var active: String?
        if lastUserIdx >= 0 {
            let tid = blocks[lastUserIdx].turnId
            var hasFinal = false
            var hasNotice = false
            if lastUserIdx + 1 < blocks.count {
                for i in (lastUserIdx + 1)..<blocks.count {
                    let b = blocks[i]
                    guard b.turnId == tid else { continue }
                    if b.type == "final" { hasFinal = true }
                    else if b.type == "notice" && b.scope == "detail" { hasNotice = true }
                }
            }
            if !hasFinal && hasNotice { active = tid }
        }
        let limit = max(1, state.ui.tlWindowLimit)
        let start = max(0, rows.count - limit)
        let shown = start > 0 ? Array(rows[start...]) : rows
        return (shown: shown, hidden: start, activeTurn: active)
    }

    var body: some View {
        let info = renderInfo
        VStack(alignment: .leading, spacing: 2) {
            if info.hidden > 0 {
                Button {
                    state.ui.tlWindowLimit += 160
                } label: {
                    Text("加载更早（还有 \(info.hidden) 条）")
                        .font(DS.mono(11.5))
                        .foregroundStyle(DS.dim)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 7)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            ForEach(info.shown) { b in
                BlockRow(state: state, block: b).id(b.id)
            }
            if let tid = info.activeTurn {
                BlockTurnDetailsFold(state: state, turnId: tid, finalBlock: nil)
                    .id("details-" + tid)
            }
        }
    }
}

struct BlockRow: View {
    let state: AppState
    let block: ConversationBlock

    var body: some View {
        switch block.type {
        case "user":
            BlockUserView(state: state, block: block)
        case "thinking":
            BlockThinkingView(state: state, block: block)
        case "tool":
            BlockToolView(state: state, block: block)
        case "assistant_text":
            BlockAssistantTextView(state: state, block: block)
        case "question":
            AskCardView(state: state, item: block.questionItem())
        case "approval":
            BlockApprovalView(state: state, block: block)
        case "error":
            BlockErrorView(state: state, block: block)
        case "final":
            BlockFinalView(state: state, block: block)
        case "notice":
            BlockNoticeView(state: state, block: block)
        default:
            EmptyView()
        }
    }
}

// MARK: - 用户消息

private struct BlockUserView: View {
    let state: AppState
    let block: ConversationBlock

    var body: some View {
        let src = block.text
        let imgs = block.images
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Text("你")
                    .font(DS.mono(10, .semibold))
                    .foregroundStyle(DS.accent2)
                    .kerning(0.8)
                Spacer(minLength: 4)
                CopyPill(text: src, label: "复制", state: state)
                Button("编辑") { state.input = src }
                    .buttonStyle(.plain)
                    .font(DS.mono(10)).foregroundStyle(DS.dim)
                    .help("填回输入框，改完重新发送")
            }
            if !src.isEmpty {
                Text(src)
                    .font(.system(size: 13))
                    .foregroundStyle(DS.fg)
                    .lineSpacing(4)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            if !imgs.isEmpty { BlockImageStrip(state: state, images: imgs) }
        }
        .padding(.horizontal, 12).padding(.vertical, 7)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            UnevenRoundedRectangle(topLeadingRadius: 0, bottomLeadingRadius: 0,
                                   bottomTrailingRadius: DS.rMD, topTrailingRadius: DS.rMD,
                                   style: .continuous)
                .fill(DS.accent.opacity(0.07))
        )
        .overlay(alignment: .leading) {
            Rectangle().fill(DS.accent).frame(width: 2)
        }
        .padding(.vertical, 2)
    }
}

private struct BlockImageStrip: View {
    let state: AppState
    let images: [J]

    private func path(_ img: J) -> String { img.string ?? img["url"].text }

    var body: some View {
        let base = state.backend.base
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(Array(images.enumerated()), id: \.offset) { _, img in
                    let p = path(img)
                    let name = img["name"].text.isEmpty ? "附图" : img["name"].text
                    thumb(p, name: name, base: base)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder
    private func thumb(_ p: String, name: String, base: URL) -> some View {
        Group {
            if p.hasPrefix("data:") {
                if let comma = p.firstIndex(of: ","),
                   let data = Data(base64Encoded: String(p[p.index(after: comma)...]),
                                   options: .ignoreUnknownCharacters),
                   let img = NSImage(data: data) {
                    Image(nsImage: img).resizable().scaledToFill()
                } else {
                    placeholder
                }
            } else if let url = URL(string: p, relativeTo: base) {
                AsyncImage(url: url) { phase in
                    if let image = phase.image { image.resizable().scaledToFill() }
                    else if phase.error != nil { placeholder }
                    else { ProgressView().controlSize(.small) }
                }
            } else { placeholder }
        }
        .frame(width: 140, height: 96)
        .background(DS.bg2)
        .contentShape(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
        .onTapGesture {
            state.ui.viewerPath = p
            state.ui.viewerName = name
            state.ui.viewerOpen = true
        }
        .clipShape(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous).stroke(DS.line2, lineWidth: 1))
    }

    private var placeholder: some View {
        Image(systemName: "photo.badge.exclamationmark")
            .font(.system(size: 18)).foregroundStyle(DS.dim)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

// MARK: - 思考折叠

private struct BlockThinkingView: View {
    let state: AppState
    let block: ConversationBlock

    private var open: Bool { state.ui.blockOpen.contains(block.id) }
    private var running: Bool { block.state == "running" || block.streaming }

    private var seconds: Int {
        if let ms = block.durationMs { return max(0, ms / 1000) }
        if let start = block.startedAt {
            let end = running ? Date() : block.ts
            return max(0, Int(end.timeIntervalSince(start)))
        }
        return 0
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                if open { state.ui.blockOpen.remove(block.id) }
                else { state.ui.blockOpen.insert(block.id) }
            } label: {
                HStack(spacing: 7) {
                    Image(systemName: open ? "chevron.down" : "chevron.right")
                        .font(.system(size: 8, weight: .semibold))
                        .foregroundStyle(DS.dim2)
                        .frame(width: 10)
                    if running {
                        SpinCircle(color: DS.accent2, size: 10)
                    } else {
                        Image(systemName: "brain")
                            .font(.system(size: 10)).foregroundStyle(DS.dim2)
                    }
                    if running {
                        Text("思考中…").font(DS.mono(11)).foregroundStyle(DS.accent2)
                    } else {
                        Text("已思考 \(seconds) 秒").font(DS.mono(11)).foregroundStyle(DS.dim)
                    }
                    if !block.summary.isEmpty {
                        Text("·").font(DS.mono(11)).foregroundStyle(DS.dim2)
                        Text(block.summary)
                            .font(DS.mono(11)).foregroundStyle(DS.dim2)
                            .lineLimit(1).truncationMode(.tail)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 10).padding(.vertical, 6)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if open && !block.text.isEmpty {
                Text(block.text)
                    .font(DS.mono(11.5).italic())
                    .foregroundStyle(DS.dim)
                    .lineSpacing(3)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 12).padding(.bottom, 9).padding(.top, 2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.bg2.opacity(0.5), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(DS.accent2.opacity(0.55))
                .frame(width: 2).padding(.vertical, 6)
        }
        .padding(.vertical, 1)
    }
}

// MARK: - 工具紧凑行

private struct BlockToolView: View {
    let state: AppState
    let block: ConversationBlock

    private var open: Bool { state.ui.blockOpen.contains(block.id) }
    private var failed: Bool { block.state == "failed" || block.state == "error" || block.ok == false }
    private var running: Bool { block.state == "running" }

    private var tone: Color {
        if failed { return DS.err }
        if running { return DS.accent }
        return DS.ok
    }

    private var summaryText: String {
        if !block.argSummary.isEmpty { return block.argSummary }
        if !block.path.isEmpty { return block.path }
        return ""
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                if open { state.ui.blockOpen.remove(block.id) }
                else { state.ui.blockOpen.insert(block.id) }
            } label: {
                HStack(spacing: 7) {
                    Image(systemName: open ? "chevron.down" : "chevron.right")
                        .font(.system(size: 8, weight: .semibold))
                        .foregroundStyle(DS.dim2)
                        .frame(width: 10)
                    Group {
                        if running { SpinCircle(color: DS.accent, size: 10) }
                        else {
                            Image(systemName: failed ? "xmark.octagon.fill" : "checkmark.circle.fill")
                                .font(.system(size: 10)).foregroundStyle(tone)
                        }
                    }
                    .frame(width: 12)
                    Text(block.label.isEmpty ? "工具" : block.label)
                        .font(DS.mono(11.5, .semibold))
                        .foregroundStyle(failed ? DS.err : DS.fg)
                        .lineLimit(1)
                    if !summaryText.isEmpty {
                        Text(summaryText)
                            .font(DS.mono(11))
                            .foregroundStyle(failed ? DS.err.opacity(0.85) : DS.dim)
                            .lineLimit(1).truncationMode(.middle)
                    }
                    Spacer(minLength: 4)
                    if let a = block.add, a > 0 {
                        Text("+\(a)").font(DS.mono(10, .bold)).foregroundStyle(DS.addText)
                    }
                    if let d = block.del, d > 0 {
                        Text("−\(d)").font(DS.mono(10, .bold)).foregroundStyle(DS.delText)
                    }
                    if let ms = block.durationMs, ms > 0 {
                        Text(ms >= 1000 ? String(format: "%.1fs", Double(ms) / 1000) : "\(ms)ms")
                            .font(DS.mono(10)).foregroundStyle(DS.dim2)
                    }
                    if block.state == "warn" {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .font(.system(size: 9)).foregroundStyle(DS.warn)
                    }
                }
                .padding(.horizontal, 10).padding(.vertical, 5)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if open { expanded }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(rowBackground, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(failed ? DS.err.opacity(0.45) : DS.line, lineWidth: 1))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(tone.opacity(failed ? 0.9 : 0.45))
                .frame(width: 2).padding(.vertical, 5)
        }
        .padding(.vertical, 1)
    }

    private var rowBackground: Color {
        if failed { return DS.err.opacity(0.07) }
        if running { return DS.accent.opacity(0.05) }
        return DS.panel.opacity(0.55)
    }

    @ViewBuilder
    private var expanded: some View {
        VStack(alignment: .leading, spacing: 8) {
            let argsText = Self.compactJSON(block.raw["args"])
            if !argsText.isEmpty && argsText != "{}" && argsText != summaryText {
                detailBlock("参数", text: argsText, copy: true)
            }
            if block.hasChange {
                let ch = block.change
                let path = ch["path"].text
                let before = ch["before"].string
                let after = ch["after"].string
                HStack(spacing: 8) {
                    Text("变更文件").font(DS.mono(10, .semibold)).foregroundStyle(DS.dim2)
                    if !path.isEmpty {
                        Button {
                            let kind = ch["kind"].text
                            let f = TurnFile(path: path, add: block.add ?? 0, del: block.del ?? 0,
                                             before: before, after: after,
                                             kind: kind.isEmpty ? "modified" : kind)
                            state.openTurnFile(f)
                        } label: {
                            Text(path).font(DS.mono(11)).foregroundStyle(DS.accent2)
                                .lineLimit(1).truncationMode(.middle)
                        }
                        .buttonStyle(.plain)
                        .help("在变更窗口中查看完整对比")
                    }
                }
                if let b = before, let a = after {
                    DiffViewer(before: b, after: a, mode: state.ui.diffMode,
                               onlyChanged: !state.ui.diffScopeAll, maxHeight: 240,
                               resetKey: block.id)
                }
            } else if !block.path.isEmpty {
                Button {
                    state.openTurnFile(TurnFile(path: block.path, add: block.add ?? 0, del: block.del ?? 0,
                                                before: nil, after: nil, kind: ""))
                } label: {
                    Text(block.path).font(DS.mono(11)).foregroundStyle(DS.accent2)
                        .lineLimit(1).truncationMode(.middle)
                }
                .buttonStyle(.plain)
            }
            if !block.resultText.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 8) {
                        Text("输出").font(DS.mono(10, .semibold)).foregroundStyle(DS.dim2)
                        if block.truncated {
                            Badge(text: "已截断", color: DS.warn)
                        }
                        Spacer(minLength: 0)
                        CopyPill(text: block.resultText, label: "复制输出", state: state)
                    }
                    Text(block.resultText)
                        .font(DS.mono(11)).foregroundStyle(failed ? DS.err.opacity(0.9) : DS.dim)
                        .lineSpacing(2.5)
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            if !block.warnings.isEmpty {
                VStack(alignment: .leading, spacing: 3) {
                    ForEach(Array(block.warnings.enumerated()), id: \.offset) { _, w in
                        HStack(alignment: .top, spacing: 5) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .font(.system(size: 9)).foregroundStyle(DS.warn)
                            Text(w).font(DS.mono(11)).foregroundStyle(DS.warn)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
            if !block.images.isEmpty {
                BlockImageStrip(state: state, images: block.images)
            }
        }
        .padding(.horizontal, 12).padding(.top, 2).padding(.bottom, 9)
        .overlay(alignment: .top) {
            Rectangle().fill(DS.line).frame(height: 1).padding(.horizontal, 10)
        }
    }

    private func detailBlock(_ title: String, text: String, copy: Bool) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 8) {
                Text(title).font(DS.mono(10, .semibold)).foregroundStyle(DS.dim2)
                Spacer(minLength: 0)
                if copy { CopyPill(text: text, label: "复制", state: state) }
            }
            Text(text)
                .font(DS.mono(11)).foregroundStyle(DS.dim)
                .lineSpacing(2.5)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    static func compactJSON(_ j: J) -> String {
        guard j.exists, let obj = j.raw, JSONSerialization.isValidJSONObject(obj),
              let data = try? JSONSerialization.data(withJSONObject: obj,
                                                      options: [.sortedKeys, .fragmentsAllowed]),
              let s = String(data: data, encoding: .utf8) else { return "" }
        return s.count > 4000 ? String(s.prefix(4000)) + "…" : s
    }
}

// MARK: - 助手流式正文

private struct BlockAssistantTextView: View {
    let state: AppState
    let block: ConversationBlock

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if block.streaming || block.state == "running" {
                HStack(spacing: 6) {
                    SpinCircle(color: DS.accent2, size: 10)
                    Text("生成中…").font(DS.mono(10)).foregroundStyle(DS.dim2)
                    Spacer(minLength: 0)
                }
                Text(block.text)
                    .font(.system(size: 13))
                    .foregroundStyle(DS.fg)
                    .lineSpacing(4)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            } else {
                MDBlocksView(source: block.text)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(.horizontal, 4).padding(.vertical, 4)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

// MARK: - 审批卡（高权重，处理入口仍在底部审批栏）

private struct BlockApprovalView: View {
    let state: AppState
    let block: ConversationBlock

    private var pending: Bool { block.state.isEmpty || block.state == "pending" }
    private var allowed: Bool { block.state == "ok" || block.decision == "allow" }
    private var tone: Color {
        if pending { return DS.warn }
        return allowed ? DS.ok : DS.err
    }
    private var badge: String {
        if pending { return "待审批" }
        return allowed ? "已允许" : "已拒绝"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: pending ? "hand.raised.fill" : allowed ? "checkmark.shield.fill" : "xmark.shield.fill")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(tone)
                    .frame(width: 20, height: 20)
                    .background(tone.opacity(0.12), in: RoundedRectangle(cornerRadius: DS.rSM))
                    .overlay(RoundedRectangle(cornerRadius: DS.rSM).stroke(tone.opacity(0.45), lineWidth: 1))
                Text("权限审批 · " + (block.label.isEmpty ? block.title : block.label))
                    .font(DS.mono(12, .semibold)).foregroundStyle(DS.fg)
                Spacer(minLength: 6)
                Badge(text: badge, color: tone)
            }
            if !block.reason.isEmpty {
                Text(block.reason).font(.system(size: 12)).foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if !block.detail.isEmpty {
                Text(block.detail).font(DS.mono(11)).foregroundStyle(DS.dim)
                    .lineSpacing(2.5).textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            let args = BlockToolView.compactJSON(block.raw["args"])
            if !args.isEmpty && args != "{}" && !block.detail.contains(args) {
                Text(args).font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            if pending {
                Text("在下方审批栏选择 允许 / 拒绝 后继续")
                    .font(DS.mono(10.5)).foregroundStyle(DS.warn)
            } else {
                let who = [block.by.isEmpty ? "" : "处理人 " + block.by,
                           block.approvalScope.isEmpty ? "" : "范围 " + block.approvalScope]
                    .filter { !$0.isEmpty }.joined(separator: " · ")
                if !who.isEmpty {
                    Text(who).font(DS.mono(10)).foregroundStyle(DS.dim2)
                }
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(tone.opacity(pending ? 0.08 : 0.04), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(tone.opacity(pending ? 0.65 : 0.35), lineWidth: 1))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(tone).frame(width: 3).padding(.vertical, 6)
        }
        .padding(.vertical, 2)
    }
}

// MARK: - 错误卡

private struct BlockErrorView: View {
    let state: AppState
    let block: ConversationBlock

    private var warnOnly: Bool { block.state == "warn" || block.loopWarning }
    private var tone: Color { warnOnly ? DS.warn : DS.err }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Image(systemName: warnOnly ? "exclamationmark.triangle.fill" : "exclamationmark.octagon.fill")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundStyle(tone)
                    .frame(width: 20, height: 20)
                    .background(tone.opacity(0.12), in: RoundedRectangle(cornerRadius: DS.rSM))
                    .overlay(RoundedRectangle(cornerRadius: DS.rSM).stroke(tone.opacity(0.45), lineWidth: 1))
                Text(warnOnly ? "循环提醒" : "运行错误")
                    .font(DS.mono(12, .semibold)).foregroundStyle(DS.fg)
                if !block.code.isEmpty {
                    Text(block.code).font(DS.mono(10)).foregroundStyle(tone)
                        .padding(.horizontal, 6).padding(.vertical, 1)
                        .background(tone.opacity(0.10), in: Capsule())
                }
                if block.count > 1 {
                    Badge(text: "×\(block.count)", color: tone)
                }
                if block.recoverable {
                    Badge(text: "可恢复", color: DS.warn)
                }
                Spacer(minLength: 4)
            }
            if !block.message.isEmpty {
                Text(block.message)
                    .font(DS.mono(11.5)).foregroundStyle(DS.fg.opacity(0.92))
                    .lineSpacing(3)
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(tone.opacity(0.07), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(tone.opacity(0.5), lineWidth: 1))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(tone).frame(width: 3).padding(.vertical, 6)
        }
        .padding(.vertical, 2)
    }
}

// MARK: - 非 detail 通知

private struct BlockNoticeView: View {
    let state: AppState
    let block: ConversationBlock

    private var tone: Color {
        switch block.level {
        case "ok": return DS.ok
        case "warn": return DS.warn
        case "error": return DS.err
        default: return DS.accent2
        }
    }

    private var glyph: String {
        switch block.category {
        case "verify": return "✓"
        case "context": return "↓"
        case "model": return "⇄"
        case "subagent": return "◈"
        case "command": return "›"
        case "cost": return "¥"
        case "review": return "☑"
        case "system": return "⚙"
        default: return block.level == "warn" ? "!" : "·"
        }
    }

    private var titleText: String {
        let base = block.title.isEmpty ? (block.category.isEmpty ? "事件" : block.category) : block.title
        return block.count > 1 ? base + " ×\(block.count)" : base
    }

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Text(glyph)
                .font(DS.mono(11, .bold)).foregroundStyle(tone)
                .frame(width: 18, height: 18)
                .background(tone.opacity(0.12), in: Circle())
            VStack(alignment: .leading, spacing: 2) {
                Text(titleText).font(DS.mono(11.5, .semibold)).foregroundStyle(DS.fg)
                if !block.message.isEmpty {
                    Text(block.message).font(DS.mono(11)).foregroundStyle(DS.dim)
                        .lineSpacing(2.5).textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 10).padding(.vertical, 7)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel.opacity(0.55), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(tone.opacity(0.65)).frame(width: 2).padding(.vertical, 5)
        }
        .padding(.vertical, 1)
    }
}

// MARK: - 最终答复 + 本轮详情

private struct BlockFinalView: View {
    let state: AppState
    let block: ConversationBlock

    private var shaped: ResultSummaryShape.Shaped {
        ResultSummaryShape.shape(finalText: block.finalText, payload: block.raw)
    }

    private var isCurrentTurnFinal: Bool {
        state.tlBlocks.last(where: { $0.type == "user" })?.turnId == block.turnId
    }

    /// 当前轮用侧路 turnFiles（带写前/写后与行数）；历史轮用 final 块清单
    private var files: [TurnFile] {
        if isCurrentTurnFinal && !state.turnFiles.isEmpty { return state.turnFiles }
        if isCurrentTurnFinal && state.turnFiles.isEmpty { return [] }
        return block.changedFiles.compactMap { f in
            let path = f["path"].text
            guard !path.isEmpty else { return nil }
            let kind = f["kind"].text
            return TurnFile(path: path, add: 0, del: 0,
                            before: kind == "created" ? "" : nil, after: nil, kind: kind)
        }
    }

    private var tone: Color {
        if block.blocked { return DS.err }
        let st = block.status.lowercased()
        if st == "success" || block.state == "success" { return DS.ok }
        if st == "partial" { return DS.warn }
        return DS.err
    }

    private var badgeText: String {
        if block.blocked { return "已阻塞" }
        let st = block.status.lowercased()
        if st == "success" { return "完成" }
        if st == "partial" { return "部分完成" }
        if st.isEmpty { return block.stopReason.isEmpty ? "已结束" : block.stopReason }
        return st
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // 阻塞：高视觉权重提示 + 一键继续
            if block.blocked {
                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 8) {
                        Image(systemName: "hand.raised.fill")
                            .font(.system(size: 11, weight: .bold)).foregroundStyle(DS.err)
                        Text("本轮阻塞 · 需要你的决定")
                            .font(.system(size: 12.5, weight: .semibold)).foregroundStyle(DS.err)
                        Spacer(minLength: 4)
                        Badge(text: badgeText, color: DS.err)
                    }
                    if !block.blockedReason.isEmpty {
                        Text(block.blockedReason)
                            .font(DS.mono(11.5)).foregroundStyle(DS.fg.opacity(0.9))
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Button("处理好了，继续") {
                        state.input = "我处理好了，继续"
                        Task { await state.send() }
                    }
                    .buttonStyle(.webGhost)
                    .font(.system(size: 11))
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(DS.err.opacity(0.08), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
                    .stroke(DS.err.opacity(0.55), lineWidth: 1))
                .padding(.bottom, 6)
            }

            // 唯一最终答复
            if !block.finalText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let s = shaped
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 8) {
                        Text(block.blocked ? "已给出的答复" : "最终答复")
                            .font(.system(size: 12.5, weight: .bold)).foregroundStyle(DS.fg)
                        Spacer(minLength: 4)
                        if !block.blocked {
                            Badge(text: badgeText, color: tone)
                        }
                        CopyPill(text: s.copyText, label: "复制", state: state)
                    }
                    if !s.body.isEmpty {
                        MDBlocksView(source: s.body)
                    }
                    if let ledger = s.ledger {
                        LedgerSummaryView(ledger: ledger)
                    }
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                    .stroke(block.blocked ? DS.err.opacity(0.4) : DS.line, lineWidth: 1))
                .overlay(alignment: .topLeading) {
                    if block.blocked {
                        RoundedRectangle(cornerRadius: 2).fill(DS.err)
                            .frame(width: 3).padding(.vertical, 8)
                    }
                }
            } else if !block.blocked {
                // 无正文的轮次：保留轻量结束行，不占大卡
                HStack(spacing: 8) {
                    Image(systemName: tone == DS.ok ? "checkmark.circle.fill" : "exclamationmark.circle.fill")
                        .font(.system(size: 11)).foregroundStyle(tone)
                    Text(badgeText).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    Text("stop=\(block.stopReason.isEmpty ? "unknown" : block.stopReason)")
                        .font(DS.mono(10)).foregroundStyle(DS.dim2)
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 10).padding(.vertical, 7)
                .background(DS.panel.opacity(0.5), in: RoundedRectangle(cornerRadius: DS.rMD))
            }

            if block.stopReason == "max_rounds" {
                HStack(spacing: 8) {
                    Button("继续当前会话（恢复工具）") {
                        state.input = "继续当前会话，保留已有上下文，从上次收敛交代的遗留项接着做"
                        Task { await state.send() }
                    }
                    .buttonStyle(.webGhost)
                    .help("开启新一轮并恢复工具，不新建会话")
                    Spacer(minLength: 0)
                }
                .font(.system(size: 11))
                .padding(.top, 6)
            }

            if !files.isEmpty { changedFilesView }

            // 运行信息 / 本轮详情折叠
            BlockTurnDetailsFold(state: state, turnId: block.turnId, finalBlock: block)
                .padding(.top, 4)
        }
        .padding(.vertical, 2)
    }

    private var changedFilesView: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("变更文件 · \(files.count)")
                .font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.dim)
                .padding(.top, 8)
            ForEach(files) { f in
                HStack(spacing: 8) {
                    let created = f.created
                    Text(created ? "新增" : "修改")
                        .font(.system(size: 10, weight: .medium))
                        .foregroundStyle(created ? DS.ok : DS.accent2)
                        .padding(.horizontal, 6).padding(.vertical, 2)
                        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 4))
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(DS.line, lineWidth: 1))
                    Button {
                        state.openTurnFile(f)
                    } label: {
                        Text(f.path).font(DS.mono(11)).foregroundStyle(DS.accent2)
                            .lineLimit(1).truncationMode(.middle)
                    }
                    .buttonStyle(.plain)
                    Spacer(minLength: 4)
                    if f.hasStat {
                        Text("+\(f.add)").font(DS.mono(10, .bold)).foregroundStyle(DS.addText)
                        Text("−\(f.del)").font(DS.mono(10, .bold)).foregroundStyle(DS.delText)
                    }
                }
                .padding(.horizontal, 8).padding(.vertical, 4)
                .background(DS.bg2.opacity(0.5), in: RoundedRectangle(cornerRadius: DS.rSM))
            }
        }
    }
}

/// 「本轮详情」折叠：detail 通知 + 运行信息（轮次/工具/Token/缓存/金额/模型/验收/引用等）
struct BlockTurnDetailsFold: View {
    let state: AppState
    let turnId: String
    let finalBlock: ConversationBlock?

    private var open: Bool { state.ui.blockTurnDetailsOpen.contains(turnId) }
    private var notices: [ConversationBlock] {
        state.tlBlocks.filter {
            $0.turnId == turnId && $0.type == "notice" && ($0.scope == "detail" || $0.scope == "detail-only")
        }
    }
    private var hasTech: Bool {
        guard let f = finalBlock else { return false }
        return f.metrics.exists || f.verify.exists || !f.citations.isEmpty || f.teamSummary.exists || f.ledger.exists
    }
    private var hasAny: Bool { !notices.isEmpty || hasTech }

    var body: some View {
        if hasAny {
            VStack(alignment: .leading, spacing: 0) {
                Button {
                    if open { state.ui.blockTurnDetailsOpen.remove(turnId) }
                    else { state.ui.blockTurnDetailsOpen.insert(turnId) }
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: open ? "chevron.down" : "chevron.right")
                            .font(.system(size: 8, weight: .semibold)).foregroundStyle(DS.dim2)
                        Text(summaryTitle)
                            .font(DS.mono(10.5)).foregroundStyle(DS.dim)
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                if open {
                    VStack(alignment: .leading, spacing: 8) {
                        if !notices.isEmpty {
                            VStack(alignment: .leading, spacing: 3) {
                                ForEach(notices) { n in
                                    HStack(alignment: .top, spacing: 6) {
                                        Text(noticeGlyph(n))
                                            .font(DS.mono(10, .bold))
                                            .foregroundStyle(noticeTone(n))
                                            .frame(width: 14)
                                        Text(noticeTitle(n))
                                            .font(DS.mono(10.5, .semibold)).foregroundStyle(DS.dim)
                                            .lineLimit(1)
                                        if !n.message.isEmpty {
                                            Text(n.message)
                                                .font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                                                .lineLimit(2)
                                        }
                                        Spacer(minLength: 0)
                                    }
                                }
                            }
                        }
                        if let f = finalBlock { finalTech(f) }
                    }
                    .padding(.horizontal, 12).padding(.top, 2).padding(.bottom, 9)
                    .overlay(alignment: .top) {
                        Rectangle().fill(DS.line).frame(height: 1).padding(.horizontal, 10)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(DS.bg2.opacity(0.45), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
        }
    }

    private var summaryTitle: String {
        let n = notices.count
        if n > 0 { return "本轮详情 · \(n) 条记录" }
        return "本轮详情 · 运行信息"
    }

    private func noticeGlyph(_ b: ConversationBlock) -> String {
        switch b.category {
        case "verify": return "✓"
        case "context": return "↓"
        case "model": return "⇄"
        case "subagent": return "◈"
        case "command": return "›"
        case "cost": return "¥"
        case "review": return "☑"
        case "memory": return "✦"
        default: return b.level == "warn" ? "!" : "·"
        }
    }

    private func noticeTone(_ b: ConversationBlock) -> Color {
        switch b.level {
        case "ok": return DS.ok
        case "warn": return DS.warn
        case "error": return DS.err
        default: return DS.accent2
        }
    }

    private func noticeTitle(_ b: ConversationBlock) -> String {
        let base = b.title.isEmpty ? (b.category.isEmpty ? "事件" : b.category) : b.title
        return b.count > 1 ? base + " ×\(b.count)" : base
    }

    @ViewBuilder
    private func finalTech(_ f: ConversationBlock) -> some View {
        let m = f.metrics
        let rows = metricsRows(m)
        if !rows.isEmpty {
            VStack(alignment: .leading, spacing: 3) {
                ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                    HStack(spacing: 8) {
                        Text(row.0).font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                        Text(row.1).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                            .textSelection(.enabled)
                        Spacer(minLength: 0)
                    }
                }
            }
        }
        let models = m["models_used"].array.map { $0.text }.filter { !$0.isEmpty }
        if !models.isEmpty || !m["model_reason"].text.isEmpty {
            let items = [("模型", models.joined(separator: " → ")),
                         ("选模理由", m["model_reason"].text)].filter { !$0.1.isEmpty }
            ForEach(Array(items.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 8) {
                    Text(row.0).font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                    Text(row.1).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                    Spacer(minLength: 0)
                }
            }
        }
        let verify = f.verify
        if verify.exists {
            let passed = verify["with_acceptance"].intOr(0)
            let cmd = verify["command"].text
            let lines = [passed > 0 ? "验收命令 \(passed) 条" : "", cmd].filter { !$0.isEmpty }
            if !lines.isEmpty {
                HStack(alignment: .top, spacing: 8) {
                    Text("自动验收").font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                    Text(lines.joined(separator: " · ")).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                    Spacer(minLength: 0)
                }
            }
        }
        if !f.citations.isEmpty {
            let text = f.citations.map { c in
                let p = c["path"].text
                let line = c["line"].int
                return p + (line == nil ? "" : ":\(line!)")
            }.joined(separator: " · ")
            HStack(alignment: .top, spacing: 8) {
                Text("引用").font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                Text(text).font(DS.mono(10.5)).foregroundStyle(DS.dim).textSelection(.enabled)
                Spacer(minLength: 0)
            }
        }
        let team = f.teamSummary
        if team.exists {
            let text = [team["summary"].text, team["note"].text, team["conclusion"].text]
                .filter { !$0.isEmpty }.joined(separator: " · ")
            if !text.isEmpty {
                HStack(alignment: .top, spacing: 8) {
                    Text("团队").font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                    Text(text).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                    Spacer(minLength: 0)
                }
            }
        }
        if !f.stopReason.isEmpty {
            HStack(spacing: 8) {
                Text("停止原因").font(DS.mono(10)).foregroundStyle(DS.dim2).frame(width: 72, alignment: .leading)
                Text(f.stopReason).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                Spacer(minLength: 0)
            }
        }
    }

    private func metricsRows(_ m: J) -> [(String, String)] {
        var out: [(String, String)] = []
        if m["turn_rounds"].exists { out.append(("本轮轮次", "\(m["turn_rounds"].intOr(0))")) }
        if m["tool_calls"].exists { out.append(("工具调用", "\(m["tool_calls"].intOr(0))")) }
        if m["prompt_tokens"].exists || m["completion_tokens"].exists {
            out.append(("Token", "+\(m["prompt_tokens"].intOr(0)) / \(m["completion_tokens"].intOr(0))"))
        }
        if m["cache_hit_tokens"].exists || m["cache_miss_tokens"].exists {
            out.append(("缓存命中", "\(m["cache_hit_tokens"].intOr(0)) / \(m["cache_miss_tokens"].intOr(0))"))
        }
        if m["turn_cost"].exists || m["cost_total"].exists {
            let cur = m["currency"].text.isEmpty ? "" : " " + m["currency"].text
            out.append(("累计金额", String(format: "%.4f", m["cost_total"].doubleOr(m["turn_cost"].doubleOr(0))) + cur))
        }
        if m["active_ms"].exists {
            out.append(("活跃", "\(Int((m["active_ms"].doubleOr(0) / 1000).rounded()))s"))
        }
        if m["empty_retries"].exists {
            out.append(("空答复重试", "\(m["empty_retries"].intOr(0))"))
        }
        return out
    }
}
