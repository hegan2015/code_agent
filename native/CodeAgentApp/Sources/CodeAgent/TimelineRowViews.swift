import SwiftUI
import AppKit
import UniformTypeIdentifiers

struct TimelineRow: View {
    let state: AppState
    let item: TimelineItem

    private var expanded: Bool { state.ui.expanded.contains(item.id) }
    private var tint: Color { DS.tint(item.level) }
    private var isUser: Bool { item.event == "user_message" }
    private var isThinking: Bool { item.event == "thinking" }

    private var symbol: String {
        switch item.event {
        case "session_start": return "play.circle"
        case "hello": return "antenna.radiowaves.left.and.right"
        case "replay_notice": return "arrow.counterclockwise.circle"
        case "user_message": return "person.crop.circle.fill"
        case "message": return item.payload["role"].text == "tool" ? "doc.text" : "sparkles"
        case "thinking": return "brain"
        case "tool_call": return "hammer"
        case "tool_result": return item.level == .error ? "exclamationmark.triangle" : "checkmark.circle"
        case "permission_result": return item.payload["decision"].text == "allow" ? "checkmark.shield" : "xmark.shield"
        case "cost_notice": return "yensign.circle"
        case "cost_estimate": return "yensign.circle"
        case "model_switch": return "arrow.triangle.swap"
        case "compacting", "compressed": return "archivebox"
        case "error": return "exclamationmark.octagon"
        case "result": return "flag.checkered"
        case "todos": return "checklist"
        case "tasks": return "square.stack.3d.up"
        case "subagent_start", "subagent_progress", "subagent_done": return "person.2"
        case "worktree": return "arrow.triangle.branch"
        case "workspace_lock": return "lock"
        case "checkpoint_reverted": return "arrow.uturn.backward.circle"
        case "plan_approved": return "checkmark.seal"
        case "queue_changed": return "tray.full"
        case "command_result": return "command"
        default: return "circle"
        }
    }

    /// 压缩事件在卡片外单独成细行（B/S .compact-line 同款），用户消息为 B/S .row.user 细条，其余为完整事件卡
    var body: some View {
        if item.event == "question_ask" {
            AskCardView(state: state, item: item)
        } else if item.event == "compressed" {
            compactLine
        } else if item.event == "user_message" {
            userLine
        } else {
            card
        }
    }

    /// B/S .row.user：2px 主色左线 + 右半圆角浅底，「你」小字距标签 + 正文整段常显 + 复制/编辑
    private var userLine: some View {
        let src = item.fullText.isEmpty ? item.detail : item.fullText
        return VStack(alignment: .leading, spacing: 4) {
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
            Text(src)
                .font(.system(size: 13))
                .foregroundStyle(DS.fg)
                .lineSpacing(4)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
            let pics = userImages
            if !pics.isEmpty {
                userImageStrip(pics)
            }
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

    /// 用户附图：新版事件带落盘附件 URL；旧轨迹的 message 记录里是 dataURL，统一在这里渲染。
    private var userImages: [J] {
        let urls = item.payload["images"].array
        return urls.isEmpty ? item.fallbackImages : urls
    }

    private func userImagePath(_ img: J) -> String {
        // 新版是 {url,name} 对象；旧轨迹里是 dataURL 字符串
        img.string ?? img["url"].text
    }

    private func userImageStrip(_ imgs: [J]) -> some View {
        let base = state.backend.base
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(Array(imgs.enumerated()), id: \.offset) { _, img in
                    let path = userImagePath(img)
                    let name = img["name"].text.isEmpty ? "附图" : img["name"].text
                    userImageThumb(path: path, name: name, base: base)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func userImageThumb(path: String, name: String, base: URL) -> some View {
        Group {
            if path.hasPrefix("data:") {
                if let img = Self.decodeDataURL(path) {
                    Image(nsImage: img).resizable().scaledToFill()
                } else {
                    Image(systemName: "photo.badge.exclamationmark")
                        .font(.system(size: 18))
                        .foregroundStyle(DS.dim)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(DS.bg2)
                }
            } else if let url = URL(string: path, relativeTo: base) {
                AsyncImage(url: url) { phase in
                    if let image = phase.image {
                        image.resizable().scaledToFill()
                    } else if phase.error != nil {
                        Image(systemName: "photo.badge.exclamationmark")
                            .font(.system(size: 18))
                            .foregroundStyle(DS.dim)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .background(DS.bg2)
                    } else {
                        ProgressView()
                            .controlSize(.small)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .background(DS.bg2)
                    }
                }
            } else {
                Color.clear
            }
        }
        .frame(width: 140, height: 96)
        .contentShape(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
        .onTapGesture {
            state.ui.viewerPath = path
            state.ui.viewerName = name
            state.ui.viewerOpen = true
        }
        .clipShape(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous)
            .stroke(DS.line2, lineWidth: 1))
        .help("点击放大：" + name)
    }

    static func decodeDataURL(_ raw: String) -> NSImage? {
        guard let comma = raw.firstIndex(of: ",") else { return nil }
        guard let data = Data(base64Encoded: String(raw[raw.index(after: comma)...]),
                              options: .ignoreUnknownCharacters) else { return nil }
        return NSImage(data: data)
    }

    /// B/S compact-line：窄条 + 左侧色线 + 「查看压缩摘要」就地展开
    private var compactLine: some View {
        let isWarn = item.level == .warn
        let accent = isWarn ? DS.warn : DS.accent2
        let glyph = isWarn ? "!" : "↓"
        let hasSummary = !item.detail.isEmpty
        return VStack(alignment: .leading, spacing: 5) {
            Button {
                if hasSummary { toggle() }
            } label: {
                HStack(spacing: 8) {
                    Text(glyph)
                        .font(DS.mono(11, .bold))
                        .foregroundStyle(accent)
                        .frame(width: 18, height: 18)
                        .background(accent.opacity(0.12), in: Circle())
                    Text(item.title)
                        .font(DS.mono(11.5))
                        .foregroundStyle(DS.fg)
                        .lineLimit(expanded ? nil : 1)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    if hasSummary {
                        Text(expanded ? "收起摘要" : "查看压缩摘要")
                            .font(DS.mono(10)).foregroundStyle(DS.accent2)
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if expanded, hasSummary {
                Text(item.detail)
                    .font(DS.mono(11)).foregroundStyle(DS.dim)
                    .lineSpacing(3)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.leading, 26)
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.bg2.opacity(0.55), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: 2).fill(accent)
                .frame(width: 2).padding(.vertical, 5)
        }
        .padding(.vertical, 1)
    }

    /// .event-card：左侧 3px 语义色条 + 同色系渐变底；头部 glyph/标题/meta/badge
    private var card: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(alignment: .center, spacing: 8) {
                Image(systemName: symbol)
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(tint)
                    .frame(width: 20, height: 20)
                    .background(tint.opacity(0.10), in: RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous)
                        .stroke(tint.opacity(0.42), lineWidth: 1))
                Text(item.title).font(DS.mono(12, .semibold)).foregroundStyle(DS.fg).lineLimit(1)
                Text(Self.timeString(item.ts)).font(DS.mono(10)).foregroundStyle(DS.dim2)
                Spacer(minLength: 6)
                if hasDiff || item.detail != detailPreview {
                    Button {
                        toggle()
                    } label: {
                        Text(expanded ? "收起" : (hasDiff ? "看 diff" : "展开")).font(DS.mono(10))
                    }
                    .buttonStyle(.plain)
                    .foregroundStyle(DS.accent2)
                }
                Badge(text: badgeLabel, color: tint)
            }
            if !item.detail.isEmpty {
                if isAssistant && expanded {
                    MDBlocksView(source: item.detail)
                        .padding(.top, 9)
                } else {
                    Text(expanded ? item.detail : detailPreview)
                        .font(isThinking ? DS.mono(12).italic() : DS.mono(12))
                        .foregroundStyle(isThinking ? DS.dim : (isUser ? DS.fg : DS.dim))
                        .lineSpacing(3)
                        .lineLimit(expanded ? nil : 1)
                        .truncationMode(.tail)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.top, 9)
                }
            }
            if item.event == "result" {
                resultMetrics(item.payload)
                if !item.turnFilesSnap.isEmpty {
                    resultChanges(item.turnFilesSnap)
                }
                // 宿主判定阻塞：给出原因与一键继续入口，把决定权交还用户
                if item.payload["stop_reason"].text == "blocked" {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("已暂停 · 需要你的决定")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(.orange)
                        let why = item.payload["blocked_reason"].text
                        if !why.isEmpty {
                            Text(why).font(DS.mono(11)).foregroundStyle(DS.dim)
                        }
                        HStack(spacing: 8) {
                            Button("处理好了，继续") {
                                state.input = "我处理好了，继续"
                                Task { await state.send() }
                            }
                            .buttonStyle(.webGhost)
                            Spacer(minLength: 0)
                        }
                        .font(.system(size: 11))
                    }
                    .padding(.top, 8)
                }
                // B/S loop-continue：达轮次上限时给一键续跑入口
                if item.payload["stop_reason"].text == "max_rounds" {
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
                    .padding(.top, 8)
                }
            }
            if let path = item.filePath {
                fileLink(path)
            }
            if expanded, let b = item.before, let a = item.after {
                DiffViewer(before: b, after: a, mode: state.ui.diffMode,
                           onlyChanged: !state.ui.diffScopeAll)
                    .padding(.top, 8)
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 9)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                .fill(DS.panel)
                .overlay(LinearGradient(colors: [tint.opacity(isUser ? 0.10 : 0.05), DS.panel.opacity(0)],
                                        startPoint: .leading, endPoint: .trailing)
                    .clipShape(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)))
        }
        .overlay(alignment: .leading) {
            RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                .fill(tint).frame(width: 3)
        }
        .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
            .stroke(DS.line, lineWidth: 1))
        .padding(.vertical, 2)
    }

    private var hasDiff: Bool { item.before != nil || item.after != nil }

    /// 结果汇总徽标与 B/S statusText 一致；permission_result 显示允许/拒绝（B/S badge）；其余事件仍显示事件名
    private var badgeLabel: String {
        if item.event == "permission_result" {
            return item.payload["decision"].text == "allow" ? "允许" : "拒绝"
        }
        guard item.event == "result" else { return item.event }
        switch item.payload["status"].text.lowercased() {
        case "success": return "成功"
        case "partial": return "部分完成"
        case "failed": return "失败"
        case "interrupted": return "已中断"
        case "cancelled": return "已取消"
        default:
            let s = item.payload["status"].text
            return s.isEmpty ? "已结束" : s
        }
    }

    /// 助手正文按 Markdown 块级渲染（与 B/S 的 MD.render 对齐）
    private var isAssistant: Bool {
        item.event == "message" && item.payload["role"].text != "tool"
    }

    /// 结果汇总指标盒（对应 B/S eventMetrics）：轮次 / Token / 累计金额 / 活跃
    private func resultMetrics(_ p: J) -> some View {
        let kind = p["turn_kind"].text
        let kindLabel = kind == "report" ? " · 汇报" : kind == "commit" ? " · 提交" : ""
        let boxes: [(String, String)] = [
            ("本轮轮次", Self.fmtNum(p["turn_rounds"].intOr(0)) + kindLabel),
            ("工具调用", Self.fmtNum(p["tool_calls"].intOr(0))),
            ("Token", "+" + Self.fmtNum(p["prompt_tokens"].intOr(0)) + " / "
                + Self.fmtNum(p["completion_tokens"].intOr(0))),
            ("累计金额", String(format: "%.4f", p["cost_total"].doubleOr(0))
                + (p["currency"].text.isEmpty ? "" : " " + p["currency"].text)),
            ("活跃", "\(Int((p["active_ms"].doubleOr(0) / 1000).rounded()))s"),
        ]
        // B/S .event-metrics/.event-stat：内容自适应宽度的小徽片，流式换行，不撑满整行
        return HStack(spacing: 7) {
            ForEach(boxes, id: \.0) { b in
                VStack(alignment: .leading, spacing: 3) {
                    Text(b.0).font(.system(size: 10)).foregroundStyle(DS.dim2)
                    Text(b.1).font(DS.mono(12, .semibold)).foregroundStyle(DS.fg).monospacedDigit()
                }
                .padding(.horizontal, 10).padding(.vertical, 7)
                .frame(minWidth: 82, alignment: .leading)
                .background(DS.bg2.opacity(0.72), in: RoundedRectangle(cornerRadius: DS.rMD))
                .overlay(RoundedRectangle(cornerRadius: DS.rMD).stroke(DS.line, lineWidth: 1))
            }
            Spacer(minLength: 0)
        }
        .padding(.top, 8)
    }

    /// 本轮结束时的变更文件清单（对应 B/S resultChangesBlock）
    private func resultChanges(_ files: [TurnFile]) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("变更文件 · \(files.count)")
                .font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.dim)
            ForEach(files) { f in
                HStack(spacing: 8) {
                    let created = f.created
                    Text(created ? "新增" : "修改")
                        .font(.system(size: 10, weight: .medium))
                        .foregroundStyle(created ? DS.ok : DS.accent2)
                        .padding(.horizontal, 6).padding(.vertical, 2)
                        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 4))
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(DS.line, lineWidth: 1))
                    Button { state.openTurnFile(f) } label: {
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
            }
        }
        .padding(.top, 6)
    }

    private static func fmtNum(_ n: Int) -> String {
        let f = NumberFormatter()
        f.numberStyle = .decimal
        return f.string(from: NSNumber(value: n)) ?? "\(n)"
    }

    /// 折叠态只给一行摘要（首行 ≤140 字），与 B/S 的 compact 行一致；展开才给全文
    private var detailPreview: String {
        let first = item.detail.split(separator: "\n", omittingEmptySubsequences: false)
            .first.map(String.init) ?? ""
        return first.count > 140 ? String(first.prefix(140)) + "…" : first
    }

    private func toggle() {
        if expanded { state.ui.expanded.remove(item.id) } else { state.ui.expanded.insert(item.id) }
    }

    /// 文件链接：跳文件页预览；该文件若有未提交改动，附「对比 HEAD」
    private func fileLink(_ abs: String) -> some View {
        let ws = state.snapshot?["workspace"].text ?? ""
        let rel = !ws.isEmpty && abs.hasPrefix(ws + "/") ? String(abs.dropFirst(ws.count + 1)) : abs
        return HStack(spacing: 6) {
            Button {
                Task {
                    await state.openFile(path: rel)
                    state.ui.tab = 1
                }
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "doc.text").font(.system(size: 9))
                    Text(rel).font(DS.mono(11)).underline()
                }
                .foregroundStyle(DS.accent2)
            }
            .buttonStyle(.plain)
            .help("在文件页打开")
            if state.ui.changes.contains(where: { $0["path"].text == rel }) {
                Button("对比 HEAD") {
                    Task {
                        await state.diffFileSmart(path: rel)
                    }
                }
                .buttonStyle(.webMini)
            }
            Spacer(minLength: 0)
        }
        .padding(.top, 6)
    }

    static func timeString(_ d: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f.string(from: d)
    }
}
