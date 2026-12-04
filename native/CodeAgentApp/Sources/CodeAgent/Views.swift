import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 设计令牌
//
// 全部用系统语义色，深浅色自动适配；不用硬编码 hex。
// 说明：本机 SDK 没有 SwiftUI 宏插件（@State/@Binding 展不开），
// 所以局部 UI 状态统一挂在 AppState.ui 上，用手写 Binding 读写。

enum DS {
    static let gapXS: CGFloat = 4
    static let gapS: CGFloat = 8
    static let gapM: CGFloat = 12
    static let gapL: CGFloat = 16

    static let text = Color(nsColor: .labelColor)
    static let sub = Color(nsColor: .secondaryLabelColor)
    static let faint = Color(nsColor: .tertiaryLabelColor)
    static let line = Color(nsColor: .separatorColor)
    static let surface = Color(nsColor: .textBackgroundColor)
    static let panel = Color(nsColor: .windowBackgroundColor)
    static let sunken = Color(nsColor: .underPageBackgroundColor)

    static func tint(_ l: TimelineItem.Level) -> Color {
        switch l {
        case .ok: return .green
        case .warn: return .orange
        case .error: return .red
        case .think: return .purple
        case .tool: return .blue
        case .info: return .accentColor
        }
    }

    static func stateColor(_ s: String) -> Color {
        switch s {
        case "RUNNING": return .green
        case "AWAITING_APPROVAL": return .orange
        case "ERROR", "FAILED": return .red
        case "IDLE": return .blue
        default: return .gray
        }
    }
}

/// 图标芯片：小圆角方块 + SF Symbol，比裸 emoji 整齐
struct IconChip: View {
    let symbol: String
    let color: Color
    var size: CGFloat = 22

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.5, weight: .semibold))
            .foregroundStyle(color)
            .frame(width: size, height: size)
            .background(color.opacity(0.14), in: RoundedRectangle(cornerRadius: size * 0.28, style: .continuous))
    }
}

/// 头部/统计用的小标签块
struct Stat: View {
    let label: String
    let value: String
    var color: Color = DS.text

    var body: some View {
        VStack(alignment: .trailing, spacing: 1) {
            Text(label).font(.system(size: 9, weight: .medium)).foregroundStyle(DS.faint)
                .textCase(.uppercase).tracking(0.4)
            Text(value).font(.system(.caption, design: .rounded).weight(.semibold))
                .foregroundStyle(color).monospacedDigit().lineLimit(1)
        }
    }
}

// MARK: - 根视图

struct RootView: View {
    let state: AppState

    var body: some View {
        NavigationSplitView {
            List(selection: state.binding(\.selectedID)) {
                section("运行中", state.live, empty: "没有运行中的会话")
                if !state.persisted.isEmpty { section("本地记录", state.persisted, empty: nil) }
                if !state.archived.isEmpty { section("归档", state.archived, empty: nil) }
            }
            .listStyle(.sidebar)
            .scrollContentBackground(.hidden)
            .background(DS.sunken.opacity(0.35))
            .searchable(text: state.binding(\.ui.sidebarFilter), placement: .sidebar, prompt: "过滤会话")
            .navigationSplitViewColumnWidth(min: 250, ideal: 290, max: 380)
            .safeAreaInset(edge: .bottom) { sidebarFooter }
            .toolbar {
                ToolbarItemGroup {
                    Button {
                        state.ui.showNew = true
                    } label: { Label("新建会话", systemImage: "plus") }
                        .help("新建会话（⌘N）")
                    Button {
                        Task { await state.refreshSessions() }
                    } label: { Label("刷新", systemImage: "arrow.clockwise") }
                    Button {
                        state.ui.showSettings = true
                    } label: { Label("设置", systemImage: "gearshape") }
                }
            }
        } detail: {
            if state.selectedID == nil { NoSessionView() } else { SessionDetailView(state: state) }
        }
        .sheet(isPresented: state.binding(\.ui.showNew)) { NewSessionSheet(state: state) }
        .sheet(isPresented: state.binding(\.ui.showSettings)) { SettingsSheet(state: state) }
        .frame(minWidth: 1040, minHeight: 660)
        .alert("出错了", isPresented: Binding(get: { state.failure != nil },
                                              set: { if !$0 { state.failure = nil } })) {
            Button("好", role: .cancel) {}
        } message: {
            Text(state.failure ?? "").font(.callout)
        }
    }

    @ViewBuilder
    private func section(_ title: String, _ rows: [SessionInfo], empty: String?) -> some View {
        Section {
            let filtered = self.filtered(rows)
            if filtered.isEmpty, let empty {
                Text(empty).font(.caption).foregroundStyle(DS.faint).padding(.vertical, 2)
            }
            ForEach(filtered) { s in SessionRow(session: s) }
        } header: {
            HStack(spacing: 5) {
                Text(title).font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(DS.sub).tracking(0.3)
                Text("\(rows.count)").font(.system(size: 10, weight: .medium))
                    .foregroundStyle(DS.faint)
                    .padding(.horizontal, 5).padding(.vertical, 1)
                    .background(DS.line.opacity(0.35), in: Capsule())
            }
            .padding(.top, DS.gapS)
        }
    }

    private var sidebarFooter: some View {
        HStack(spacing: DS.gapM) {
            Label(String(format: "今日 ¥%.2f", state.todayCost), systemImage: "yensign.circle")
                .font(.caption).foregroundStyle(DS.sub)
            Spacer()
            if state.pendingCount > 0 {
                Label("\(state.pendingCount) 待审批", systemImage: "hand.raised.fill")
                    .font(.caption).foregroundStyle(.orange)
            }
            Label(state.live.isEmpty ? "空闲" : "\(state.live.count) 运行", systemImage: "circle.fill")
                .font(.caption).foregroundStyle(state.live.isEmpty ? DS.faint : .green)
                .labelStyle(.titleAndIcon)
        }
        .padding(.horizontal, DS.gapM).padding(.vertical, DS.gapS)
        .background(.bar)
    }

    private func filtered(_ rows: [SessionInfo]) -> [SessionInfo] {
        let q = state.ui.sidebarFilter.lowercased()
        guard !q.isEmpty else { return rows }
        return rows.filter {
            $0.title.lowercased().contains(q) || $0.id.lowercased().contains(q)
                || $0.workspace.lowercased().contains(q)
        }
    }
}

struct NoSessionView: View {
    var body: some View {
        VStack(spacing: DS.gapM) {
            Image(systemName: "terminal")
                .font(.system(size: 40, weight: .light))
                .foregroundStyle(DS.faint)
            Text("没有选中会话").font(.title3.weight(.medium)).foregroundStyle(DS.sub)
            Text("从左侧选一个，或按 ⌘N 新建").font(.callout).foregroundStyle(DS.faint)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(DS.panel)
    }
}

struct SessionRow: View {
    let session: SessionInfo

    var body: some View {
        HStack(alignment: .top, spacing: DS.gapS) {
            RoundedRectangle(cornerRadius: 2, style: .continuous)
                .fill(DS.stateColor(session.state))
                .frame(width: 3)
                .padding(.vertical, 2)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 5) {
                    Text(session.title)
                        .font(.system(.callout, design: .default).weight(.medium))
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 4)
                    if session.pending > 0 {
                        Text("\(session.pending)")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 5).padding(.vertical, 1)
                            .background(Color.orange, in: Capsule())
                    }
                    if session.isolated {
                        Image(systemName: "arrow.triangle.branch")
                            .font(.system(size: 10)).foregroundStyle(DS.faint)
                            .help("隔离 worktree")
                    }
                }
                HStack(spacing: 6) {
                    tag(session.mode, .accentColor)
                    tag(session.model, DS.sub)
                    Spacer(minLength: 4)
                    Text(String(format: "%.2f", session.cost))
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(DS.sub)
                }
                Text(session.workspace)
                    .font(.system(size: 10, design: .monospaced))
                    .foregroundStyle(DS.faint).lineLimit(1).truncationMode(.middle)
            }
        }
        .padding(.vertical, 3)
        .tag(session.id)
    }

    private func tag(_ text: String, _ color: Color) -> some View {
        Text(text)
            .font(.system(size: 10, weight: .medium))
            .foregroundStyle(color.opacity(0.9))
            .padding(.horizontal, 5).padding(.vertical, 1)
            .background(color.opacity(0.1), in: RoundedRectangle(cornerRadius: 4, style: .continuous))
            .lineLimit(1)
    }
}

// MARK: - 会话详情

struct SessionDetailView: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            header
            Divider()
            tabBar
            Divider()
            pane
            Divider()
            composer
        }
        .background(DS.panel)
    }

    /// 自绘标签栏：NSTabView 的默认条太旧，也离屏渲不出来
    private var tabBar: some View {
        HStack(spacing: 2) {
            tabButton(0, "时间线", "square.stack.3d.up")
            tabButton(1, state.approvals.isEmpty ? "审批" : "审批 \(state.approvals.count)", "hand.raised")
            tabButton(2, "文件", "folder")
            tabButton(3, "检查点", "clock.arrow.circlepath")
            tabButton(4, state.ui.changes.isEmpty ? "改动" : "改动 \(state.ui.changes.count)", "plusminus")
            tabButton(5, "截图", "photo.on.rectangle")
            Spacer(minLength: 0)
        }
        .padding(.horizontal, DS.gapM).padding(.vertical, 6)
        .background(DS.panel)
    }

    private func tabButton(_ idx: Int, _ title: String, _ symbol: String) -> some View {
        let on = state.ui.tab == idx
        return Button {
            state.ui.tab = idx
        } label: {
            HStack(spacing: 5) {
                Image(systemName: symbol).font(.system(size: 10, weight: .semibold))
                Text(title).font(.system(size: 11.5, weight: on ? .semibold : .medium))
            }
            .foregroundStyle(on ? DS.text : DS.sub)
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(on ? DS.line.opacity(0.45) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(title)
    }

    @ViewBuilder
    private var pane: some View {
        switch state.ui.tab {
        case 0: TimelinePane(state: state)
        case 1: ApprovalsPane(state: state)
        case 2: FilesPane(state: state)
        case 3: CheckpointsPane(state: state)
        case 4: ChangesPane(state: state)
        default: ShotsPane(state: state)
        }
    }

    // MARK: 头部

    private var header: some View {
        let s = state.snapshot
        let st = s?["state"].text ?? "-"
        let rawTitle = s?["title"].text ?? ""
        let titleText = rawTitle.isEmpty ? (state.selectedID ?? "") : rawTitle
        return VStack(spacing: DS.gapS) {
            HStack(alignment: .center, spacing: DS.gapM) {
                IconChip(symbol: "terminal", color: DS.stateColor(st), size: 30)
                VStack(alignment: .leading, spacing: 2) {
                    Text(titleText)
                        .font(.system(.headline).weight(.semibold)).lineLimit(1)
                    HStack(spacing: 5) {
                        Image(systemName: "folder").font(.system(size: 9)).foregroundStyle(DS.faint)
                        Text(s?["workspace"].text ?? "").font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(DS.sub).lineLimit(1).truncationMode(.middle)
                    }
                }
                Spacer(minLength: DS.gapM)
                statusBadge(st)
                pillMenu("模式", nonEmpty(s?["mode"].text), ["READ_ONLY", "PLAN", "ASK", "AUTO"]) { m in
                    Task { await state.switchMode(m) }
                }
                pillMenu("模型", nonEmpty(s?["model"].text), ["auto"] + state.models.map(\.id)) { m in
                    Task { await state.switchModel(m) }
                }
            }
            HStack(spacing: DS.gapL) {
                Stat(label: "成本", value: costText(s))
                Stat(label: "上下文", value: contextText(s), color: contextColor(s))
                Stat(label: "轮次", value: "\(s?["rounds"].intOr() ?? 0)")
                Stat(label: "排队", value: "\(s?["queued_messages"].array.count ?? 0)")
                Spacer()
                streamBadge
            }
        }
        .padding(.horizontal, DS.gapL).padding(.vertical, 10)
        .background(DS.panel)
    }

    private func nonEmpty(_ t: String?) -> String {
        let v = (t ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return v.isEmpty ? "-" : v
    }

    private func statusBadge(_ st: String) -> some View {
        HStack(spacing: 5) {
            Circle().fill(DS.stateColor(st)).frame(width: 6, height: 6)
            Text(st).font(.system(size: 11, weight: .semibold))
                .foregroundStyle(DS.stateColor(st))
        }
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(DS.stateColor(st).opacity(0.12), in: Capsule())
    }

    private func pillMenu(_ label: String, _ value: String, _ options: [String],
                          pick: @escaping (String) -> Void) -> some View {
        Menu {
            ForEach(options, id: \.self) { m in
                Button {
                    pick(m)
                } label: {
                    if m == value { Label(m, systemImage: "checkmark") } else { Text(m) }
                }
            }
        } label: {
            HStack(spacing: 4) {
                Text(label).font(.system(size: 10, weight: .medium)).foregroundStyle(DS.faint)
                Text(value).font(.system(size: 11, weight: .semibold)).foregroundStyle(DS.text).lineLimit(1)
                Image(systemName: "chevron.down").font(.system(size: 8, weight: .bold)).foregroundStyle(DS.faint)
            }
            .padding(.horizontal, 9).padding(.vertical, 5)
            .background(DS.line.opacity(0.22), in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .contentShape(Rectangle())
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
    }

    private func costText(_ s: J?) -> String {
        guard let s else { return "—" }
        let c = s["cost"]
        let total = c["display_total"].doubleOr(c["total"].doubleOr())
        let cur = c["display_currency"].text.isEmpty ? c["currency"].text : c["display_currency"].text
        return "\(cur.isEmpty ? "¥" : cur)\(String(format: "%.3f", total))"
    }

    private func contextText(_ s: J?) -> String {
        guard let s else { return "—" }
        let b = s["breakdown"]
        return String(format: "%dk / %dk", b["total"].intOr() / 1000, b["window"].intOr() / 1000)
    }

    private func contextColor(_ s: J?) -> Color {
        guard let s else { return DS.text }
        let b = s["breakdown"]
        let w = b["window"].intOr()
        guard w > 0 else { return DS.text }
        let pct = Double(b["total"].intOr()) / Double(w)
        return pct > 0.85 ? .red : pct > 0.65 ? .orange : DS.text
    }

    private var streamBadge: some View {
        HStack(spacing: 5) {
            Circle().fill(streamColor).frame(width: 6, height: 6)
            Text(streamLabel).font(.system(size: 11, weight: .medium)).foregroundStyle(DS.sub)
        }
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(streamColor.opacity(0.1), in: Capsule())
        .help("SSE 事件流状态；断线会用 Last-Event-ID 补发")
    }

    private var streamColor: Color {
        switch state.streamState {
        case .open: return .green
        case .connecting: return .yellow
        case .closed: return .red
        case .idle: return .gray
        }
    }

    private var streamLabel: String {
        switch state.streamState {
        case .open: return "实时"
        case .connecting: return "连接中"
        case .closed(let m): return m
        case .idle: return "未连接"
        }
    }

    // MARK: 输入区

    /// TextEditor 的理想高度不受 maxHeight 约束，会吞掉整块剩余空间；按行数算死高度
    private var editorHeight: CGFloat {
        let lines = max(1, state.input.components(separatedBy: "\n").count)
        return min(110, max(36, CGFloat(lines) * 19 + 14))
    }

    private var composer: some View {
        VStack(spacing: 0) {
            ZStack(alignment: .topLeading) {
                TextEditor(text: state.binding(\.input))
                    .font(.system(.body, design: .monospaced))
                    .scrollContentBackground(.hidden)
                    .frame(height: editorHeight)
                    .padding(.horizontal, 6).padding(.vertical, 6)
                if state.input.isEmpty {
                    Text("发消息，或以 / 开头执行斜杠命令")
                        .font(.system(.body, design: .monospaced))
                        .foregroundStyle(DS.faint)
                        .padding(.horizontal, 11).padding(.vertical, 13)
                        .allowsHitTesting(false)
                }
            }
            HStack(spacing: DS.gapS) {
                Text("⌘↵ 发送 · ⌘. 中断 · ⌥⌘A 唤出窗口")
                    .font(.system(size: 9)).foregroundStyle(DS.faint)
                Spacer(minLength: DS.gapS)
                Button {
                    Task { await state.interrupt() }
                } label: {
                    Image(systemName: "stop.fill").font(.system(size: 10, weight: .bold))
                        .frame(width: 30, height: 26)
                }
                .buttonStyle(.bordered)
                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                .disabled((state.snapshot?["state"].text ?? "") != "RUNNING")
                .help("中断本轮（⌘.）")

                Button {
                    Task { await state.send() }
                } label: {
                    HStack(spacing: 4) {
                        if state.sending {
                            ProgressView().controlSize(.small).frame(width: 12, height: 12)
                        } else {
                            Image(systemName: "arrow.up").font(.system(size: 11, weight: .bold))
                        }
                        Text("发送").font(.system(size: 11, weight: .semibold))
                    }
                    .frame(height: 26).padding(.horizontal, 4)
                }
                .buttonStyle(.borderedProminent)
                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                .keyboardShortcut(.return, modifiers: .command)
                .disabled(state.sending || state.selectedID == nil || state.input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .help("发送（⌘↵）")
            }
            .padding(.horizontal, 6).padding(.bottom, 6)
        }
        .padding(DS.gapS)
        .background(DS.surface, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
            .stroke(state.input.isEmpty ? DS.line : Color.accentColor.opacity(0.5), lineWidth: 1))
        .padding(.horizontal, DS.gapM).padding(.vertical, DS.gapS)
        .background(DS.panel)
    }
}

// MARK: - 时间线

struct TimelinePane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapM) {
                Toggle("只看重要", isOn: state.binding(\.ui.onlyImportant))
                    .toggleStyle(.switch).controlSize(.mini)
                    .font(.caption)
                Picker("", selection: state.binding(\.ui.diffMode)) {
                    ForEach(DiffMode.allCases) { m in Text(m.rawValue).tag(m) }
                }
                .pickerStyle(.segmented).labelsHidden().frame(width: 110)
                .help("diff 展示方式：行内 / 并排")
                Spacer()
                Text("\(rows.count) 条")
                    .font(.system(size: 11)).foregroundStyle(DS.faint).monospacedDigit()
                Button {
                    state.timeline = []
                } label: {
                    Label("清空", systemImage: "trash").font(.system(size: 11))
                }
                .buttonStyle(.borderless).foregroundStyle(DS.sub)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, 6)
            .background(DS.panel.opacity(0.6))
            Divider()
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 2) {
                        ForEach(rows) { item in
                            TimelineRow(state: state, item: item).id(item.id)
                        }
                    }
                    .padding(.horizontal, DS.gapM).padding(.vertical, DS.gapS)
                }
                .background(DS.sunken.opacity(0.25))
                .onChange(of: state.timeline.count) { _, _ in
                    if let last = rows.last {
                        withAnimation(.easeOut(duration: 0.12)) { proxy.scrollTo(last.id, anchor: .bottom) }
                    }
                }
            }
        }
    }

    private var rows: [TimelineItem] {
        guard state.ui.onlyImportant else { return state.timeline }
        return state.timeline.filter {
            [.warn, .error, .ok].contains($0.level)
                || ["permission_ask", "permission_result", "result", "error", "cost_notice", "model_switch"]
                    .contains($0.event)
        }
    }
}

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
        case "permission_ask": return "hand.raised"
        case "permission_result": return item.payload["decision"].text == "allow" ? "checkmark.shield" : "xmark.shield"
        case "cost_notice": return "yensign.circle"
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

    var body: some View {
        HStack(alignment: .top, spacing: DS.gapS) {
            if isUser { Spacer(minLength: 60) }
            if !isUser { IconChip(symbol: symbol, color: tint, size: 20).padding(.top, 1) }
            VStack(alignment: isUser ? .trailing : .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(item.title)
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(isUser ? DS.sub : tint.opacity(0.95))
                    Text(Self.timeString(item.ts))
                        .font(.system(size: 10, design: .monospaced)).foregroundStyle(DS.faint)
                    if hasDiff || item.detail.count > 240 {
                        Button {
                            toggle()
                        } label: {
                            HStack(spacing: 2) {
                                Text(expanded ? "收起" : (hasDiff ? "看 diff" : "展开"))
                                Image(systemName: expanded ? "chevron.up" : "chevron.down")
                            }
                            .font(.system(size: 10, weight: .medium))
                        }
                        .buttonStyle(.plain)
                        .foregroundStyle(Color.accentColor)
                    }
                }
                if !item.detail.isEmpty {
                    Text(expanded ? item.detail : String(item.detail.prefix(240)))
                        .font(isThinking ? .system(size: 12).italic() : .system(.callout))
                        .foregroundStyle(isThinking ? DS.faint : (isUser ? DS.text : DS.sub))
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: isUser ? .trailing : .leading)
                }
                if expanded, let b = item.before, let a = item.after {
                    DiffViewer(before: b, after: a, mode: state.ui.diffMode)
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 7)
            .background(rowBackground, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous)
                .stroke(item.level == .error || item.level == .warn ? tint.opacity(0.3) : DS.line.opacity(0.5),
                        lineWidth: 1))
            if isUser { IconChip(symbol: symbol, color: tint, size: 20).padding(.top, 1) }
        }
        .padding(.vertical, 1)
    }

    private var hasDiff: Bool { item.before != nil || item.after != nil }

    private func toggle() {
        if expanded { state.ui.expanded.remove(item.id) } else { state.ui.expanded.insert(item.id) }
    }

    private var rowBackground: Color {
        if isUser { return Color.accentColor.opacity(0.1) }
        switch item.level {
        case .error: return Color.red.opacity(0.07)
        case .warn: return Color.orange.opacity(0.07)
        case .ok: return Color.green.opacity(0.05)
        case .think: return Color.clear
        case .tool: return DS.surface.opacity(0.5)
        case .info: return DS.surface.opacity(0.35)
        }
    }

    static func timeString(_ d: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f.string(from: d)
    }
}

// MARK: - 审批

struct ApprovalsPane: View {
    let state: AppState

    var body: some View {
        Group {
            if state.approvals.isEmpty {
                VStack(spacing: DS.gapM) {
                    IconChip(symbol: "checkmark.shield", color: .green, size: 46)
                    Text("没有待审批项").font(.title3.weight(.medium)).foregroundStyle(DS.sub)
                    Text("审批会同时以系统通知推送，可直接在横幅上点「本次允许 / 本目录允许 / 拒绝」")
                        .font(.callout).foregroundStyle(DS.faint)
                        .multilineTextAlignment(.center).frame(maxWidth: 420)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(DS.sunken.opacity(0.25))
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: DS.gapM) {
                        ForEach(state.approvals) { a in ApprovalCard(state: state, approval: a) }
                    }
                    .padding(DS.gapL)
                }
                .background(DS.sunken.opacity(0.25))
            }
        }
    }
}

struct ApprovalCard: View {
    let state: AppState
    let approval: Approval

    private var tint: Color { approval.isDangerous ? .red : .orange }

    var body: some View {
        HStack(alignment: .top, spacing: 0) {
            RoundedRectangle(cornerRadius: 2, style: .continuous)
                .fill(tint).frame(width: 3)
            VStack(alignment: .leading, spacing: DS.gapS) {
                HStack(alignment: .center, spacing: DS.gapS) {
                    IconChip(symbol: approval.isDangerous ? "exclamationmark.triangle.fill" : "hand.raised.fill",
                             color: tint, size: 26)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(approval.tool).font(.system(.callout).weight(.semibold))
                        Text(approval.detail).font(.system(size: 11)).foregroundStyle(DS.sub).lineLimit(1)
                    }
                    Spacer()
                    Text(approval.reason)
                        .font(.system(size: 11)).foregroundStyle(tint)
                        .multilineTextAlignment(.trailing).lineLimit(3)
                        .frame(maxWidth: 320)
                }
                if !approval.command.isEmpty {
                    VStack(alignment: .leading, spacing: 0) {
                        HStack {
                            Text("命令").font(.system(size: 9, weight: .semibold))
                                .foregroundStyle(DS.faint).tracking(0.5)
                            Spacer()
                            Button {
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.setString(approval.command, forType: .string)
                            } label: {
                                Label("复制", systemImage: "doc.on.doc").font(.system(size: 10))
                            }
                            .buttonStyle(.borderless).foregroundStyle(DS.sub)
                        }
                        .padding(.horizontal, 9).padding(.vertical, 5)
                        .background(DS.line.opacity(0.18))
                        Text(approval.command)
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(DS.text)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(9)
                    }
                    .background(DS.surface, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).stroke(DS.line, lineWidth: 1))
                }
                HStack(spacing: DS.gapS) {
                    Button {
                        Task { await state.decide(requestID: approval.id, decision: "allow", scope: "once") }
                    } label: {
                        Label("本次允许", systemImage: "checkmark").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent).tint(tint)
                    .keyboardShortcut(.return, modifiers: [])

                    Button {
                        Task { await state.decide(requestID: approval.id, decision: "allow", scope: "session_dir") }
                    } label: {
                        Label("本目录", systemImage: "folder").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .help("本会话内该目录都放行（需 Touch ID）")

                    Button {
                        Task { await state.decide(requestID: approval.id, decision: "allow", scope: "session") }
                    } label: {
                        Label("本会话", systemImage: "square.stack").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .help("本会话内该工具都放行（需 Touch ID）")

                    Button(role: .destructive) {
                        state.ui.denyTarget = approval.id
                    } label: {
                        Label("拒绝", systemImage: "xmark").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                }
                .controlSize(.regular)
                .font(.system(size: 12, weight: .medium))

                if state.ui.denyTarget == approval.id {
                    HStack(spacing: DS.gapS) {
                        TextField("拒绝理由（会回喂模型）", text: state.binding(\.ui.denyReason))
                            .textFieldStyle(.roundedBorder)
                        Button("确认拒绝") {
                            Task {
                                await state.decide(requestID: approval.id, decision: "deny", scope: "once")
                                state.ui.denyTarget = nil
                                state.ui.denyReason = ""
                            }
                        }
                        .buttonStyle(.borderedProminent).tint(.red)
                    }
                    .transition(.opacity)
                }
            }
            .padding(DS.gapM)
        }
        .background(DS.panel, in: RoundedRectangle(cornerRadius: 11, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 11, style: .continuous)
            .stroke(tint.opacity(0.28), lineWidth: 1))
        .shadow(color: .black.opacity(0.06), radius: 6, y: 2)
    }
}

// MARK: - 文件

struct FilesPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                Image(systemName: "folder.badge.magnifyingglass").foregroundStyle(DS.faint)
                TextField("相对工作区路径，留空为根", text: state.binding(\.ui.filePath))
                    .textFieldStyle(.roundedBorder)
                    .font(.system(size: 12, design: .monospaced))
                Button {
                    Task { await state.loadTree(path: state.ui.filePath) }
                } label: {
                    Label("加载", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.bordered)
                Button {
                    Task { await state.loadTree(path: state.ui.filePath, refresh: true) }
                } label: {
                    Label("重建索引", systemImage: "arrow.triangle.2.circlepath")
                }
                .buttonStyle(.bordered)
            }
            .controlSize(.regular)
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel.opacity(0.6))
            Divider()
            HSplitView {
                ScrollView {
                    VStack(alignment: .leading, spacing: 1) {
                        ForEach(treeRows, id: \.self) { line in
                            Button {
                                Task { await open(line) }
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: line.contains("📁") ? "folder.fill" : "doc")
                                        .font(.system(size: 10))
                                        .foregroundStyle(line.contains("📁") ? Color.accentColor.opacity(0.75) : DS.faint)
                                    Text(line.replacingOccurrences(of: "📁 ", with: ""))
                                        .font(.system(size: 11, design: .monospaced))
                                        .foregroundStyle(DS.sub)
                                    Spacer(minLength: 0)
                                }
                                .padding(.horizontal, 6).padding(.vertical, 3)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(DS.gapS)
                }
                .frame(minWidth: 230)
                .background(DS.sunken.opacity(0.2))
                VStack(spacing: 0) {
                    HStack(spacing: DS.gapS) {
                        Image(systemName: "doc.text").font(.system(size: 10)).foregroundStyle(DS.faint)
                        Text(state.ui.previewPath.isEmpty ? "未选择文件" : state.ui.previewPath)
                            .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                            .lineLimit(1).truncationMode(.middle)
                        Spacer()
                        if !state.ui.previewPath.isEmpty {
                            Button {
                                Task {
                                    await state.loadGitDiff(path: state.ui.previewPath)
                                    state.ui.tab = 4
                                }
                            } label: {
                                Label("与 HEAD 对比", systemImage: "plusminus")
                            }
                            .buttonStyle(.bordered).controlSize(.small)
                            Button {
                                let ws = state.snapshot?["workspace"].text ?? ""
                                if !ws.isEmpty {
                                    NSWorkspace.shared.activateFileViewerSelecting(
                                        [URL(fileURLWithPath: ws + "/" + state.ui.previewPath)])
                                }
                            } label: {
                                Label("在 Finder 中显示", systemImage: "folder")
                            }
                            .buttonStyle(.bordered).controlSize(.small)
                        }
                    }
                    .padding(.horizontal, DS.gapS).padding(.vertical, 5)
                    .background(DS.panel.opacity(0.6))
                    Divider()
                    FilePreview(path: state.ui.previewPath, data: state.ui.previewData)
                }
                .frame(minWidth: 420)
            }
        }
        .task {
            if state.tree == nil { await state.loadTree(path: "") }
        }
    }

    private var treeRows: [String] {
        guard let tree = state.tree else { return [] }
        var out: [String] = []
        func walk(_ node: J, _ depth: Int) {
            let name = node["name"].text
            let kind = node["type"].text.isEmpty ? (node["dir"].boolOr() ? "dir" : "file") : node["type"].text
            let pad = String(repeating: "   ", count: depth)
            let suffix = kind == "dir" ? "/" : "  \(node["size"].intOr())B"
            if !name.isEmpty { out.append("\(pad)\(kind == "dir" ? "📁 " : "")\(name)\(suffix)") }
            for c in node["children"].array { walk(c, depth + 1) }
        }
        let root = tree["root"].exists ? tree["root"] : tree
        let kids = root["children"].array.isEmpty ? tree["entries"].array : root["children"].array
        if kids.isEmpty {
            for c in tree.array { walk(c, 0) }
        } else {
            for c in kids { walk(c, 0) }
        }
        return out
    }

    private func open(_ line: String) async {
        guard let id = state.selectedID else { return }
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        let name = trimmed.split(separator: " ").first.map(String.init) ?? trimmed
        let base = state.ui.filePath.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if name.hasSuffix("/") {
            let dir = String(name.dropLast())
            await state.loadTree(path: base.isEmpty ? dir : base + "/" + dir)
            return
        }
        let full = base.isEmpty ? name : base + "/" + name
        await state.openFile(path: full)
    }
}

// MARK: - 检查点

struct CheckpointsPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "clock.arrow.circlepath", color: .blue, size: 20)
                Text("写前快照 · 可回退到任一轮之前（需 Touch ID）")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
                Spacer()
                Text("\(state.checkpoints.count) 个").font(.system(size: 11)).foregroundStyle(DS.faint)
                Button {
                    Task { await state.loadCheckpoints() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.bordered)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel.opacity(0.6))
            Divider()
            if state.checkpoints.isEmpty {
                VStack(spacing: DS.gapS) {
                    Image(systemName: "clock").font(.system(size: 28)).foregroundStyle(DS.faint)
                    Text("还没有检查点").foregroundStyle(DS.sub)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(DS.sunken.opacity(0.25))
            } else {
                ScrollView {
                    LazyVStack(spacing: DS.gapS) {
                        ForEach(Array(state.checkpoints.enumerated()), id: \.offset) { _, cp in
                            HStack(alignment: .top, spacing: DS.gapS) {
                                Text("R\(cp["round"].text)")
                                    .font(.system(size: 11, design: .monospaced).weight(.bold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 6).padding(.vertical, 3)
                                    .background(Color.accentColor, in: RoundedRectangle(cornerRadius: 5))
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("\(cp["files"].array.count) 个文件")
                                        .font(.system(.callout).weight(.medium))
                                    ForEach(Array(cp["files"].array.enumerated()), id: \.offset) { _, f in
                                        HStack(spacing: 5) {
                                            Image(systemName: f["existed"].boolOr() ? "doc" : "doc.badge.plus")
                                                .font(.system(size: 9)).foregroundStyle(DS.faint)
                                            Text(f["path"].text)
                                                .font(.system(size: 11, design: .monospaced))
                                                .foregroundStyle(DS.sub).lineLimit(1).truncationMode(.middle)
                                            if let skip = f["skipped"].string, !skip.isEmpty {
                                                Text(skip).font(.system(size: 9)).foregroundStyle(DS.faint)
                                            }
                                            Spacer(minLength: 4)
                                            Button {
                                                Task {
                                                    await state.loadCheckpointDiff(round: cp["round"].intOr(1),
                                                                                   path: f["path"].text)
                                                }
                                            } label: {
                                                Text("对比").font(.system(size: 10, weight: .medium))
                                            }
                                            .buttonStyle(.borderless)
                                            .disabled(!(f["existed"].boolOr()))
                                        }
                                    }
                                    Text(cp["created_at"].text).font(.system(size: 10)).foregroundStyle(DS.faint)
                                }
                                Spacer()
                                Button {
                                    Task { await state.revert(round: cp["round"].intOr(1)) }
                                } label: {
                                    Label("回退", systemImage: "arrow.uturn.backward")
                                }
                                .buttonStyle(.bordered).controlSize(.small)
                            }
                            .padding(DS.gapM)
                            .background(DS.panel, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous)
                                .stroke(DS.line, lineWidth: 1))
                        }
                    }
                    .padding(DS.gapL)
                }
                .background(DS.sunken.opacity(0.25))
            }
        }
        .task {
            if state.checkpoints.isEmpty { await state.loadCheckpoints() }
        }
        .safeAreaInset(edge: .bottom) {
            if let title = state.ui.cpDiffPath {
                VStack(spacing: 0) {
                    HStack(spacing: DS.gapS) {
                        IconChip(symbol: "clock.arrow.circlepath", color: .purple, size: 18)
                        Text(title).font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                            .lineLimit(1).truncationMode(.middle)
                        Spacer()
                        Picker("", selection: state.binding(\.ui.diffMode)) {
                            ForEach(DiffMode.allCases) { m in Text(m.rawValue).tag(m) }
                        }
                        .pickerStyle(.segmented).labelsHidden().frame(width: 110)
                        Button {
                            state.ui.cpDiffPath = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                        }
                        .buttonStyle(.borderless).foregroundStyle(DS.faint)
                    }
                    .padding(.horizontal, DS.gapM).padding(.vertical, 6)
                    Divider()
                    DiffViewer(before: state.ui.cpDiffBefore ?? "", after: state.ui.cpDiffAfter ?? "",
                               mode: state.ui.diffMode, maxHeight: 300)
                        .padding(DS.gapM)
                }
                .background(DS.panel)
            }
        }
    }
}

// MARK: - 改动（工作区 vs HEAD）

struct ChangesPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "arrow.triangle.branch", color: .accentColor, size: 20)
                Text(branchText).font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                Spacer()
                Text("\(state.ui.changes.count) 个文件有改动")
                    .font(.system(size: 11)).foregroundStyle(DS.faint).monospacedDigit()
                Picker("", selection: state.binding(\.ui.diffMode)) {
                    ForEach(DiffMode.allCases) { m in Text(m.rawValue).tag(m) }
                }
                .pickerStyle(.segmented).labelsHidden().frame(width: 110)
                Button {
                    Task { await state.loadGitDiff() }
                } label: {
                    if state.ui.changesLoading {
                        ProgressView().controlSize(.small)
                    } else {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                }
                .buttonStyle(.bordered).controlSize(.small)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel.opacity(0.6))
            Divider()
            if state.ui.changes.isEmpty {
                VStack(spacing: DS.gapS) {
                    Image(systemName: "checkmark.circle").font(.system(size: 28)).foregroundStyle(.green.opacity(0.7))
                    Text(state.ui.changesMeta?["is_repo"].boolOr() == false ? "工作区不是 git 仓库" : "工作区干净，没有未提交改动")
                        .font(.callout).foregroundStyle(DS.sub)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(DS.sunken.opacity(0.25))
            } else {
                HSplitView {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 1) {
                            ForEach(Array(state.ui.changes.enumerated()), id: \.offset) { _, f in
                                changeRow(f)
                            }
                        }
                        .padding(DS.gapS)
                    }
                    .frame(minWidth: 240, idealWidth: 280)
                    .background(DS.sunken.opacity(0.2))
                    VStack(spacing: 0) {
                        if let skip = state.ui.changes.first(where: { $0["path"].text == (state.ui.changePath ?? "") })?["skipped"].string,
                           !skip.isEmpty {
                            Label(skip, systemImage: "exclamationmark.triangle")
                                .font(.system(size: 11)).foregroundStyle(.orange)
                                .padding(DS.gapS)
                        }
                        DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                                   mode: state.ui.diffMode, maxHeight: 100000)
                            .padding(DS.gapM)
                    }
                    .frame(minWidth: 460)
                }
            }
        }
        .task {
            if state.ui.changes.isEmpty { await state.loadGitDiff() }
        }
    }

    private var branchText: String {
        guard let m = state.ui.changesMeta else { return "—" }
        return "\(m["branch"].text.isEmpty ? "detached" : m["branch"].text) · 对比基准 \(m["base"].text)"
    }

    private func changeRow(_ f: J) -> some View {
        let path = f["path"].text
        let st = f["status"].text
        let selected = state.ui.changePath == path
        return Button {
            state.selectChange(f)
        } label: {
            HStack(spacing: 6) {
                Text(statusMark(st))
                    .font(.system(size: 10, design: .monospaced).weight(.bold))
                    .foregroundStyle(.white)
                    .frame(width: 16, height: 16)
                    .background(statusColor(st), in: RoundedRectangle(cornerRadius: 4))
                Text(path)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(selected ? DS.text : DS.sub)
                    .lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 2)
                if f["binary"].boolOr() {
                    Text("bin").font(.system(size: 9)).foregroundStyle(DS.faint)
                }
            }
            .padding(.horizontal, 6).padding(.vertical, 4)
            .background(selected ? Color.accentColor.opacity(0.16) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 6, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func statusMark(_ st: String) -> String {
        switch st {
        case "added", "untracked": return "A"
        case "deleted": return "D"
        case "renamed": return "R"
        default: return "M"
        }
    }

    private func statusColor(_ st: String) -> Color {
        switch st {
        case "added", "untracked": return .green
        case "deleted": return .red
        case "renamed": return .purple
        default: return .orange
        }
    }
}

// MARK: - 截图

struct ShotsPane: View {
    let state: AppState

    var body: some View {
        HSplitView {
            ScrollView {
                VStack(alignment: .leading, spacing: 2) {
                    ForEach(Array(state.ui.shots.enumerated()), id: \.offset) { _, s in
                        Button {
                            Task { await state.openShot(s["name"].text) }
                        } label: {
                            HStack(spacing: 6) {
                                Image(systemName: "photo")
                                    .font(.system(size: 10)).foregroundStyle(DS.faint)
                                Text(s["name"].text)
                                    .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                                    .lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 2)
                                Text("\(s["bytes"].intOr() / 1024)KB")
                                    .font(.system(size: 10, design: .monospaced)).foregroundStyle(DS.faint)
                            }
                            .padding(.horizontal, 6).padding(.vertical, 4)
                            .background(state.ui.shotName == s["name"].text
                                        ? Color.accentColor.opacity(0.16) : Color.clear,
                                        in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(DS.gapS)
            }
            .frame(minWidth: 220, idealWidth: 260)
            .background(DS.sunken.opacity(0.2))
            Group {
                if let img = state.ui.shotImage {
                    ScrollView([.horizontal, .vertical]) {
                        Image(nsImage: img).resizable().aspectRatio(contentMode: .fit).padding(DS.gapM)
                    }
                    .background(DS.sunken.opacity(0.35))
                } else {
                    VStack(spacing: DS.gapS) {
                        Image(systemName: "photo.on.rectangle.angled")
                            .font(.system(size: 28)).foregroundStyle(DS.faint)
                        Text(state.ui.shots.isEmpty ? "这个会话还没有截图" : "选左侧截图查看")
                            .font(.callout).foregroundStyle(DS.sub)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(DS.sunken.opacity(0.25))
                }
            }
            .frame(minWidth: 420)
        }
        .task {
            if state.ui.shots.isEmpty { await state.loadScreenshots() }
        }
    }
}

// MARK: - 新建会话

struct NewSessionSheet: View {
    let state: AppState

    var body: some View {
        VStack(alignment: .leading, spacing: DS.gapL) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "plus.square.on.square", color: .accentColor, size: 26)
                Text("新建会话").font(.title3.weight(.semibold))
            }
            VStack(alignment: .leading, spacing: 6) {
                fieldLabel("工作区")
                HStack(spacing: DS.gapS) {
                    TextField("绝对路径，例如 /Users/you/project", text: state.binding(\.ui.newWorkspace))
                        .textFieldStyle(.roundedBorder)
                        .font(.system(size: 12, design: .monospaced))
                    Button {
                        pick()
                    } label: {
                        Label("选择…", systemImage: "folder")
                    }
                    .buttonStyle(.bordered)
                }
            }
            HStack(alignment: .top, spacing: DS.gapL) {
                VStack(alignment: .leading, spacing: 6) {
                    fieldLabel("模式")
                    Picker("", selection: state.binding(\.ui.newMode)) {
                        Text("READ_ONLY · 只读").tag("READ_ONLY")
                        Text("PLAN · 规划").tag("PLAN")
                        Text("ASK · 逐次确认").tag("ASK")
                        Text("AUTO · 全自动").tag("AUTO")
                    }
                    .labelsHidden().frame(width: 200)
                }
                VStack(alignment: .leading, spacing: 6) {
                    fieldLabel("模型")
                    Picker("", selection: state.binding(\.ui.newModel)) {
                        Text("auto · 成本/窗口路由").tag("auto")
                        ForEach(state.models) { m in
                            Text("\(m.id) · \(m.contextWindow / 1000)k\(m.vision ? " · 视觉" : "")").tag(m.id)
                        }
                    }
                    .labelsHidden().frame(width: 250)
                }
            }
            Toggle(isOn: state.binding(\.ui.newIsolated)) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("隔离 worktree").font(.callout.weight(.medium))
                    Text("改动落在独立分支，不碰主工作区，可事后合并或丢弃")
                        .font(.system(size: 11)).foregroundStyle(DS.sub)
                }
            }
            .toggleStyle(.switch)
            if state.ui.newMode == "AUTO" {
                Label("AUTO 只受 deny 规则与高危识别约束；切换前需要 Touch ID。",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.system(size: 11)).foregroundStyle(.orange)
                    .padding(DS.gapS)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.orange.opacity(0.1), in: RoundedRectangle(cornerRadius: 7))
            }
            HStack {
                Spacer()
                Button("取消") { state.ui.showNew = false }
                    .buttonStyle(.bordered).keyboardShortcut(.cancelAction)
                Button {
                    Task {
                        await state.createSession(workspace: state.ui.newWorkspace,
                                                  mode: state.ui.newMode,
                                                  model: state.ui.newModel,
                                                  isolation: state.ui.newIsolated ? "worktree" : nil)
                        state.ui.showNew = false
                    }
                } label: {
                    Label("创建会话", systemImage: "arrow.right.circle.fill")
                }
                .buttonStyle(.borderedProminent)
                .keyboardShortcut(.defaultAction)
                .disabled(state.ui.newWorkspace.isEmpty)
            }
        }
        .padding(20)
        .frame(width: 560)
        .onAppear {
            if state.ui.newWorkspace.isEmpty {
                state.ui.newWorkspace = state.live.first?.workspace
                    ?? state.persisted.first?.workspace ?? ""
            }
            if !state.models.contains(where: { $0.id == state.ui.newModel }) {
                state.ui.newModel = state.models.first?.id ?? "auto"
            }
        }
    }

    private func fieldLabel(_ s: String) -> some View {
        Text(s).font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.faint)
            .tracking(0.6)
    }

    private func pick() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.message = "选择工作区目录（授权后 App 才能读写这里的文件）"
        if panel.runModal() == .OK, let url = panel.url {
            state.ui.newWorkspace = url.path
            // 安全作用域书签：系统更新或权限重置后仍能访问同一目录
            if let data = try? url.bookmarkData(options: [.withSecurityScope],
                                                includingResourceValuesForKeys: nil,
                                                relativeTo: nil) {
                try? Keychain.save(data.base64EncodedString(), account: "bookmark." + url.lastPathComponent)
            }
        }
    }
}

// MARK: - 设置

struct SettingsSheet: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            TabView(selection: state.binding(\.ui.settingsTab)) {
                connectionTab.tag(0).tabItem { Label("连接", systemImage: "network") }
                securityTab.tag(1).tabItem { Label("安全", systemImage: "lock.shield") }
                modelsTab.tag(2).tabItem { Label("模型", systemImage: "cpu") }
                aboutTab.tag(3).tabItem { Label("关于", systemImage: "info.circle") }
            }
            Divider()
            HStack {
                Spacer()
                Button("完成") { state.ui.showSettings = false }
                    .buttonStyle(.borderedProminent).keyboardShortcut(.defaultAction)
            }.padding(DS.gapM)
        }
        .frame(width: 660, height: 520)
        .onAppear {
            state.ui.baseURLDraft = Keychain.load(account: Keychain.Account.baseURL) ?? Backend.defaultBase
            state.ui.tokenDraft = Keychain.load(account: Keychain.Account.token) ?? ""
            state.ui.keychainAccounts = Keychain.accounts()
        }
    }

    private var connectionTab: some View {
        Form {
            Section("后端") {
                LabeledContent("Base URL") {
                    TextField("http://127.0.0.1:8104", text: state.binding(\.ui.baseURLDraft))
                        .textFieldStyle(.roundedBorder)
                        .font(.system(size: 12, design: .monospaced))
                }
                LabeledContent("访问令牌") {
                    SecureField("后端启用鉴权后填", text: state.binding(\.ui.tokenDraft))
                        .textFieldStyle(.roundedBorder)
                }
                Button {
                    try? Keychain.save(state.ui.baseURLDraft, account: Keychain.Account.baseURL)
                    if state.ui.tokenDraft.isEmpty { Keychain.delete(account: Keychain.Account.token) }
                    else { try? Keychain.save(state.ui.tokenDraft, account: Keychain.Account.token) }
                    Task { await state.reconnectBase() }
                } label: {
                    Label("保存并重连", systemImage: "arrow.triangle.2.circlepath")
                }
                .buttonStyle(.borderedProminent)
                Text("凭据只进 Keychain，不写配置文件、不打日志。")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
            }
            Section("通知") {
                Toggle("待审批推送系统通知（横幅可直接批准/拒绝）", isOn: state.binding(\.notifyOnApproval))
                Toggle("跨整元成本提醒推送", isOn: state.binding(\.notifyOnCost))
                LabeledContent("授权状态") {
                    Text(Notifier.shared.authorized ? "已授权" : "未授权")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(Notifier.shared.authorized ? .green : .orange)
                }
                Button {
                    if let u = URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings") {
                        NSWorkspace.shared.open(u)
                    }
                } label: {
                    Label("打开系统通知设置", systemImage: "bell.badge")
                }
                .buttonStyle(.bordered)
            }
        }
        .formStyle(.grouped)
    }

    private var securityTab: some View {
        Form {
            Section("Touch ID 门控") {
                Toggle("宽授权与危险操作前验指纹", isOn: state.binding(\.touchIDEnabled))
                Text("生效场景：切 AUTO 模式、本目录/本会话级授权、高危命令审批、检查点回退。")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
                LabeledContent("本机生物识别") {
                    Text(BiometricGate.biometricsAvailable ? "可用" : "不可用（退化为口令）")
                        .font(.system(size: 12))
                        .foregroundStyle(BiometricGate.biometricsAvailable ? .green : .orange)
                }
                Button {
                    Task {
                        let ok = await BiometricGate.request(reason: "测试 code-agent 门控")
                        state.notice = ok ? "验证通过" : "未通过"
                        state.failure = ok ? nil : "Touch ID 未通过"
                    }
                } label: {
                    Label("测试 Touch ID", systemImage: "touchid")
                }
                .buttonStyle(.bordered)
            }
            Section("Keychain 条目") {
                if state.ui.keychainAccounts.isEmpty {
                    Text("（空）").font(.system(size: 11)).foregroundStyle(DS.faint)
                }
                ForEach(state.ui.keychainAccounts, id: \.self) { a in
                    LabeledContent(a) {
                        Button {
                            Keychain.delete(account: a)
                            state.ui.keychainAccounts = Keychain.accounts()
                        } label: {
                            Label("删除", systemImage: "trash")
                        }
                        .buttonStyle(.bordered).controlSize(.small)
                    }
                }
            }
        }
        .formStyle(.grouped)
    }

    private var modelsTab: some View {
        List {
            ForEach(state.models) { m in
                HStack(spacing: DS.gapS) {
                    IconChip(symbol: m.vision ? "eye" : "cpu", color: .accentColor, size: 22)
                    Text(m.id).font(.callout.weight(.medium))
                    Spacer()
                    badge("\(m.contextWindow / 1000)k 窗口", DS.sub)
                    if m.vision { badge("视觉", .blue) }
                    badge(m.keyConfigured ? "已配 Key" : "缺 Key", m.keyConfigured ? .green : .red)
                }
                .padding(.vertical, 2)
            }
            Text("MCP / 技能 / 团队在后端配置，客户端只读展示。")
                .font(.system(size: 11)).foregroundStyle(DS.sub)
        }
        .task { await state.refreshModels() }
    }

    private func badge(_ text: String, _ color: Color) -> some View {
        Text(text).font(.system(size: 10, weight: .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 6).padding(.vertical, 2)
            .background(color.opacity(0.12), in: Capsule())
    }

    private var aboutTab: some View {
        VStack(alignment: .leading, spacing: DS.gapS) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "terminal", color: .accentColor, size: 30)
                VStack(alignment: .leading, spacing: 1) {
                    Text("code-agent 原生客户端").font(.headline)
                    Text(state.backend.base.absoluteString)
                        .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                }
            }
            Divider().padding(.vertical, 4)
            aboutRow("antenna.radiowaves.left.and.right", "事件流：SSE + Last-Event-ID 断线补发")
            aboutRow("hand.raised", "审批：通知横幅动作 + Touch ID 门控")
            aboutRow("keyboard", "快捷键：⌥⌘A 唤出窗口 · ⌘↵ 发送 · ⌘. 中断")
            aboutRow("key", "凭据：Keychain（service com.codeagent.native）")
            Spacer()
        }
        .padding(DS.gapL)
    }

    private func aboutRow(_ symbol: String, _ text: String) -> some View {
        HStack(spacing: DS.gapS) {
            Image(systemName: symbol).font(.system(size: 12)).foregroundStyle(DS.sub)
                .frame(width: 20)
            Text(text).font(.system(size: 12)).foregroundStyle(DS.sub)
        }
    }
}

// MARK: - 菜单栏弹出视图

struct MenuBarView: View {
    let state: AppState
    let onOpen: () -> Void
    let onQuit: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: DS.gapS) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "terminal", color: .accentColor, size: 22)
                Text("code-agent").font(.callout.weight(.semibold))
                Spacer()
                Button {
                    onQuit()
                } label: {
                    Image(systemName: "power").font(.system(size: 11))
                }
                .buttonStyle(.borderless).foregroundStyle(DS.sub).help("退出")
            }
            HStack(spacing: DS.gapM) {
                Stat(label: "今日成本", value: String(format: "¥%.2f", state.todayCost))
                Stat(label: "运行中", value: "\(state.live.count)")
                Stat(label: "待审批", value: "\(state.pendingCount)",
                     color: state.pendingCount > 0 ? .orange : DS.text)
                Spacer()
            }
            .frame(maxWidth: .infinity)
            Divider()
            if state.live.isEmpty {
                Text("没有运行中的会话").font(.caption).foregroundStyle(DS.faint).padding(.vertical, 4)
            }
            ForEach(state.live) { s in
                Button {
                    state.select(s.id)
                    onOpen()
                } label: {
                    HStack(spacing: 6) {
                        Circle().fill(DS.stateColor(s.state)).frame(width: 6, height: 6)
                        Text(s.title).font(.system(size: 12)).lineLimit(1)
                        Spacer()
                        if s.pending > 0 {
                            Text("\(s.pending)").font(.system(size: 10, weight: .bold))
                                .foregroundStyle(.white).padding(.horizontal, 5).padding(.vertical, 1)
                                .background(Color.orange, in: Capsule())
                        }
                        Text(s.mode).font(.system(size: 10)).foregroundStyle(DS.faint)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            Divider()
            HStack(spacing: DS.gapS) {
                Button {
                    onOpen()
                } label: {
                    Label("主窗口", systemImage: "macwindow").frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                Button {
                    Task { await state.refreshSessions() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise").frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
            }
            .controlSize(.small)
        }
        .padding(DS.gapM)
        .frame(width: 320)
    }
}
