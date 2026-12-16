import SwiftUI
import AppKit
import UniformTypeIdentifiers

/// 现场日志：GUI 进程的 print 会被丢弃，空白类问题需要事后取证
enum Trace {
    private static let path = ProcessInfo.processInfo.environment["CA_TRACE_FILE"] ?? "/tmp/ca_trace.log"

    static func log(_ msg: String) {
        let line = "\(Int(Date().timeIntervalSince1970)) \(msg)\n"
        let url = URL(fileURLWithPath: path)
        if let h = try? FileHandle(forWritingTo: url) {
            h.seekToEndOfFile()
            h.write(line.data(using: .utf8) ?? Data())
            try? h.close()
        } else {
            try? line.write(to: url, atomically: true, encoding: .utf8)
        }
    }
}

// MARK: - 设计令牌
//
// 与 B/S 端 src/main/resources/static/app.css 的 :root 一一对应：同一套深色底、
// 同一套等宽字体、同一套语义色，客户端和浏览器看起来是同一个产品。
// 说明：本机 SDK 没有 SwiftUI 宏插件（@State/@Binding 展不开），
// 所以局部 UI 状态统一挂在 AppState.ui 上，用手写 Binding 读写。

func hex(_ v: UInt32, _ a: Double = 1) -> Color {
    Color(red: Double((v >> 16) & 0xFF) / 255, green: Double((v >> 8) & 0xFF) / 255,
          blue: Double(v & 0xFF) / 255, opacity: a)
}

enum DS {
    // 间距
    static let gapXS: CGFloat = 4
    static let gapS: CGFloat = 8
    static let gapM: CGFloat = 12
    static let gapL: CGFloat = 16

    // --bg / --bg2 / --panel / --panel2 / --panel3
    static let bg = hex(0x0D1017)
    static let bg2 = hex(0x10141C)
    static let panel = hex(0x151A23)
    static let panel2 = hex(0x1B212C)
    static let panel3 = hex(0x212936)
    // --line / --line2
    static let line = hex(0x2A3240)
    static let line2 = hex(0x374152)
    // --fg / --dim / --dim2
    static let fg = hex(0xDBE3EE)
    static let dim = hex(0x8B97A8)
    static let dim2 = hex(0x6B7688)
    // --accent / --accent2 / --ok / --warn / --err
    static let accent = hex(0x4C9FFE)
    static let accent2 = hex(0x6FB6FF)
    static let ok = hex(0x3FB950)
    static let warn = hex(0xD29922)
    static let err = hex(0xF85149)
    // diff 专用前景：.diff-line.changed.add/.del .diff-code
    static let addText = hex(0x9AF0A5)
    static let delText = hex(0xFFB4AE)
    static let addText2 = hex(0x7EE787)
    static let delText2 = hex(0xFF9B95)
    // 语法高亮：.tok-*
    static let tokKeyword = hex(0xFF7B72)
    static let tokString = hex(0xA5D6FF)
    static let tokNumber = hex(0xD2A8FF)
    static let tokLiteral = hex(0xFFA657)

    static let ring = accent.opacity(0.35)

    // --r-sm / --r-md / --r-lg / .modal-card
    static let rSM: CGFloat = 6
    static let rMD: CGFloat = 8
    static let rLG: CGFloat = 10
    static let rCard: CGFloat = 12

    /// var(--mono)：全站等宽，13px 基准
    static func mono(_ size: CGFloat = 12, _ w: Font.Weight = .regular) -> Font {
        .system(size: size, weight: w, design: .monospaced)
    }

    /// 旧名字保持可用，统一映射到 B/S 令牌
    static let text = fg
    static let sub = dim
    static let faint = dim2
    static let surface = bg2
    static let sunken = bg

    static func tint(_ l: TimelineItem.Level) -> Color {
        switch l {
        case .ok: return ok
        case .warn: return warn
        case .error: return err
        case .think: return accent2
        case .tool: return accent
        case .info: return accent
        }
    }

    /// .state-idle / .state-running / .state-awaiting
    static func stateColor(_ s: String) -> Color {
        switch s {
        case "RUNNING": return ok
        case "AWAITING_APPROVAL": return warn
        case "ERROR", "FAILED": return err
        case "IDLE": return dim
        default: return dim2
        }
    }

    /// color-mix(in srgb, <c> <p>%, var(--line))：状态色边框
    static func mixedBorder(_ c: Color, _ p: Double = 0.55) -> Color {
        c.opacity(p)
    }
}

/// .event-glyph：小圆角方块 + 图标，比裸 emoji 整齐
struct IconChip: View {
    let symbol: String
    let color: Color
    var size: CGFloat = 22

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.5, weight: .semibold))
            .foregroundStyle(color)
            .frame(width: size, height: size)
            .background(color.opacity(0.10), in: RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous)
                .stroke(color.opacity(0.42), lineWidth: 1))
    }
}

/// .event-stat：竖排标签 + 数值
struct Stat: View {
    let label: String
    let value: String
    var color: Color = DS.fg

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(label).font(DS.mono(10)).foregroundStyle(DS.dim2)
            Text(value).font(DS.mono(12, .semibold))
                .foregroundStyle(color).monospacedDigit().lineLimit(1)
        }
        .padding(.horizontal, 10).padding(.vertical, 7)
        .frame(minWidth: 82, alignment: .leading)
        .background(DS.bg2.opacity(0.72), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
    }
}

/// .chip：胶囊标签
struct Chip: View {
    let text: String
    var color: Color = DS.dim
    var border: Color?
    var dot: Bool = false

    var body: some View {
        HStack(spacing: 6) {
            if dot { Circle().fill(color).frame(width: 6, height: 6) }
            Text(text).font(DS.mono(11)).foregroundStyle(color)
                .lineLimit(1).truncationMode(.tail)
        }
        .padding(.horizontal, 9).padding(.vertical, 3)
        .background(DS.panel2, in: Capsule())
        .overlay(Capsule().stroke(border ?? DS.line, lineWidth: 1))
    }
}

/// .badge / .event-badge：语义色胶囊
struct Badge: View {
    let text: String
    var color: Color = DS.dim

    var body: some View {
        Text(text).font(DS.mono(10, .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 8).padding(.vertical, 2)
            .background(color.opacity(0.09), in: Capsule())
            .overlay(Capsule().stroke(color.opacity(0.48), lineWidth: 1))
    }
}

/// .track + .fill + .mark：预算/上下文进度条，80% 处有一条刻度
struct BudgetTrack: View {
    let pct: Double
    var tone: Color = DS.accent

    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(DS.panel2)
                    .overlay(Capsule().stroke(DS.line, lineWidth: 1))
                Capsule()
                    .fill(LinearGradient(colors: [tone, tone.opacity(0.75)],
                                         startPoint: .leading, endPoint: .trailing))
                    .frame(width: max(0, min(1, pct)) * g.size.width)
                Rectangle().fill(DS.dim2).frame(width: 1)
                    .offset(x: g.size.width * 0.8)
            }
        }
        .frame(height: 6)
    }
}

/// .mon-label / .chg-sec-head / .result-changes-head：小号大写分区标题
struct SectionLabel: View {
    let text: String
    var body: some View {
        Text(text.uppercased()).font(DS.mono(10, .semibold))
            .foregroundStyle(DS.dim2).tracking(0.8)
    }
}

// MARK: - 按钮（button / button.ghost / .approval button.y / .n）

struct WebButtonStyle: ButtonStyle {
    enum Kind { case primary, ghost, ok, no, seg, segOn }
    var kind: Kind = .primary
    var padH: CGFloat = 14
    var padV: CGFloat = 6
    var fontSize: CGFloat? = nil

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(DS.mono(fontSize ?? (kind == .primary || kind == .ok || kind == .no ? 12 : 11),
                          kind == .ghost ? .regular : .semibold))
            .foregroundStyle(fg)
            .padding(.horizontal, padH).padding(.vertical, padV)
            .background(background(pressed))
            .clipShape(RoundedRectangle(cornerRadius: kind == .seg || kind == .segOn ? 7 : DS.rMD, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: kind == .seg || kind == .segOn ? 7 : DS.rMD, style: .continuous)
                .stroke(kind == .ghost ? DS.line : .clear, lineWidth: 1))
            .opacity(configuration.isPressed ? 0.9 : 1)
            .offset(y: pressed ? 1 : 0)
    }

    private var fg: Color {
        switch kind {
        case .primary: return hex(0x06121F)
        case .ok: return hex(0x06210C)
        case .no: return hex(0x2A0705)
        case .ghost: return DS.fg
        case .seg: return DS.dim
        case .segOn: return DS.fg
        }
    }

    @ViewBuilder
    private func background(_ pressed: Bool) -> some View {
        switch kind {
        case .primary:
            LinearGradient(colors: [DS.accent2, DS.accent], startPoint: .top, endPoint: .bottom)
        case .ok:
            LinearGradient(colors: [hex(0x4AC95E), DS.ok], startPoint: .top, endPoint: .bottom)
        case .no:
            LinearGradient(colors: [hex(0xFF6B63), DS.err], startPoint: .top, endPoint: .bottom)
        case .ghost:
            (pressed ? DS.panel3 : DS.panel2)
        case .seg:
            Color.clear
        case .segOn:
            DS.accent.opacity(0.16)
        }
    }
}

extension ButtonStyle where Self == WebButtonStyle {
    static var webPrimary: WebButtonStyle { WebButtonStyle(kind: .primary) }
    static var webGhost: WebButtonStyle { WebButtonStyle(kind: .ghost) }
    static var webOK: WebButtonStyle { WebButtonStyle(kind: .ok) }
    static var webNo: WebButtonStyle { WebButtonStyle(kind: .no) }
    static var webMini: WebButtonStyle { WebButtonStyle(kind: .ghost, padH: 8, padV: 2) }
    /// 预览/对比工具条上的小按钮：比 webMini 再小一号字
    static var webToolbar: WebButtonStyle { WebButtonStyle(kind: .ghost, padH: 7, padV: 2, fontSize: 10) }
    static var webSeg: WebButtonStyle { WebButtonStyle(kind: .seg, padH: 10, padV: 4) }
    static var webSegOn: WebButtonStyle { WebButtonStyle(kind: .segOn, padH: 10, padV: 4) }
}

/// .card / .modal-card：面板 + 1px 边 + 圆角
struct CardBG: View {
    var radius: CGFloat = DS.rLG
    var fill: Color = DS.panel
    var stroke: Color = DS.line
    var body: some View {
        RoundedRectangle(cornerRadius: radius, style: .continuous)
            .fill(fill)
            .overlay(RoundedRectangle(cornerRadius: radius, style: .continuous).stroke(stroke, lineWidth: 1))
    }
}

/// .pick-btn：胶囊选择器外观
struct PickPill: View {
    let label: String
    let value: String
    var warn = false
    var body: some View {
        HStack(spacing: 6) {
            Text(label).font(DS.mono(11)).foregroundStyle(DS.dim)
            Text(value).font(DS.mono(10, .semibold)).foregroundStyle(warn ? DS.warn : DS.fg).lineLimit(1)
            Text("▾").font(DS.mono(9)).foregroundStyle(DS.dim2)
        }
        .padding(.horizontal, 12).padding(.vertical, 4)
        .background(DS.panel2, in: Capsule())
        .overlay(Capsule().stroke(DS.line, lineWidth: 1))
    }
}

/// NSMenu 回调（SwiftUI Menu 的 borderlessButton 样式在 macOS 26 只画第一个 Text，吞掉自定义标签）
private final class PillPick: NSObject {
    let id: String
    let pick: (String) -> Void
    init(_ id: String, _ p: @escaping (String) -> Void) { self.id = id; pick = p }
}

private final class PillMenuTarget: NSObject {
    @objc func fire(_ item: NSMenuItem) {
        guard let p = item.representedObject as? PillPick else { return }
        p.pick(p.id)
    }
}

private let pillMenuTarget = PillMenuTarget()

// MARK: - 根视图

struct RootView: View {
    let state: AppState

    var body: some View {
        // 不用 NavigationSplitView：它的分隔线在深色下是 1px 纯黑竖缝，和主题 line 色不一致，
        // 两栏之间看出一条「缝隙」。这里自绘分隔条（主题线色 + 可拖拽调宽）。
        HStack(spacing: 0) {
            if !state.ui.sidebarCollapsed {
                sidebar.frame(width: state.ui.sidebarWidth)
                splitter
            }
            Group {
                if state.selectedID == nil { NoSessionView(state: state) } else { SessionDetailView(state: state) }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(DS.bg)
        .sheet(isPresented: state.binding(\.ui.showNew)) { NewSessionSheet(state: state) }
        .sheet(isPresented: state.binding(\.ui.showSettings)) { SettingsSheet(state: state) }
        .sheet(isPresented: state.binding(\.ui.viewerOpen)) { ImageViewerSheet(state: state) }
        .frame(minWidth: 1040, minHeight: 660)
        .preferredColorScheme(.dark)
        .alert("出错了", isPresented: Binding(get: { state.failure != nil },
                                              set: { if !$0 { state.failure = nil } })) {
            Button("好", role: .cancel) {}
        } message: {
            Text(state.failure ?? "").font(DS.mono(12))
        }
    }

    /// 1px 分隔条：命中区向两侧各扩 4pt 用于拖拽，宽度限制 340–520
    private var splitter: some View {
        Rectangle()
            .fill(DS.line)
            .frame(width: 1)
            .frame(maxHeight: .infinity)
            .overlay {
                Color.clear
                    .frame(width: 9)
                    .contentShape(Rectangle())
                    .onHover { inside in
                        guard state.ui.splitterHover != inside else { return }
                        state.ui.splitterHover = inside
                        if inside { NSCursor.resizeLeftRight.push() } else { NSCursor.pop() }
                    }
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { v in
                                if state.ui.splitterDragStart == nil {
                                    state.ui.splitterDragStart = state.ui.sidebarWidth
                                }
                                let start = state.ui.splitterDragStart ?? state.ui.sidebarWidth
                                state.ui.sidebarWidth = max(340, min(520, start + v.translation.width))
                            }
                            .onEnded { _ in
                                state.ui.splitterDragStart = nil
                                UserDefaults.standard.set(Double(state.ui.sidebarWidth), forKey: "caSidebarWidth")
                            }
                    )
            }
    }

    /// .drawer：整块 panel 底 = 头部 + 搜索 + 分组列表 + 成本页脚
    private var sidebar: some View {
        let wsText = (state.snapshot?["workspace"].text).flatMap { $0.isEmpty ? nil : $0 }
            ?? state.live.first?.workspace ?? ""
        return VStack(spacing: 0) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 8) {
                    SidebarToggleBtn(state: state)
                    Circle().fill(DS.accent).frame(width: 8, height: 8)
                        .shadow(color: DS.ring, radius: 4)
                    Text("code-agent").font(DS.mono(13, .bold))
                        .foregroundStyle(DS.accent2).tracking(0.6)
                        .lineLimit(1).fixedSize()
                    Spacer(minLength: 4)
                    iconButton("plus", "新建会话（⌘N）") { state.ui.showNew = true }
                    iconButton("arrow.clockwise", "刷新会话列表（⌘R）") { Task { await state.refreshSessions() } }
                    iconButton("gearshape", "设置") { state.ui.showSettings = true }
                }
                if !wsText.isEmpty {
                    Text(wsText).font(DS.mono(9))
                        .foregroundStyle(DS.dim2)
                        .lineLimit(1).truncationMode(.middle)
                        .help(wsText)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            // 30pt 顶部留白：窗口是 fullSizeContentView，红绿灯压在这一行上
            .padding(.horizontal, 14).padding(.top, 30).padding(.bottom, 10)
            .overlay(alignment: .bottom) { Rectangle().fill(DS.line).frame(height: 1) }

            searchField
                .padding(.horizontal, 12).padding(.vertical, 10)

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 4) {
                    group("运行中", state.live, empty: "没有运行中的会话", kind: .live,
                          needs: state.pendingCount > 0)
                    if !state.persisted.isEmpty { group("本地记录", state.persisted, empty: nil, kind: .paused) }
                    if !state.archived.isEmpty { group("归档", state.archived, empty: nil, kind: .archived) }
                }
                .padding(.horizontal, 8).padding(.bottom, 8)
            }
            sidebarFooter
        }
        .background(DS.panel)
        .frame(minWidth: 340)
    }

    private var searchField: some View {
        HStack(spacing: 6) {
            Image(systemName: "magnifyingglass").font(.system(size: 10)).foregroundStyle(DS.dim2)
            TextField("过滤会话", text: state.binding(\.ui.sidebarFilter))
                .textFieldStyle(.plain).font(DS.mono(12)).foregroundStyle(DS.fg)
            if !state.ui.sidebarFilter.isEmpty {
                Button {
                    state.ui.sidebarFilter = ""
                } label: {
                    Image(systemName: "xmark.circle.fill").font(.system(size: 10))
                }
                .buttonStyle(.plain).foregroundStyle(DS.dim2)
            }
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
    }

    private func iconButton(_ symbol: String, _ help: String, _ act: @escaping () -> Void) -> some View {
        Button(action: act) {
            Image(systemName: symbol).font(.system(size: 11, weight: .medium))
                .foregroundStyle(DS.dim)
                .frame(width: 24, height: 22)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(help)
    }

    /// .sess-group：小号大写分组标题；有待审批时整组标黄
    @ViewBuilder
    private func group(_ title: String, _ rows: [SessionInfo], empty: String?,
                         kind: SessionKind, needs: Bool = false) -> some View {
        let filtered = self.filtered(rows)
        HStack(spacing: 6) {
            SectionLabel(text: title)
            if needs, !filtered.isEmpty {
                Image(systemName: "hand.raised.fill").font(.system(size: 9)).foregroundStyle(DS.warn)
            }
            Text("\(rows.count)").font(DS.mono(10)).foregroundStyle(DS.dim2)
            Spacer(minLength: 0)
        }
        .padding(.leading, 6).padding(.top, 8).padding(.bottom, 2)
        if filtered.isEmpty, let empty {
            Text(empty).font(DS.mono(12)).foregroundStyle(DS.dim2).padding(.horizontal, 8).padding(.vertical, 6)
        }
        ForEach(ordered(filtered)) { s in
            SessionRow(session: s, state: state, kind: kind, active: state.selectedID == s.id) {
                if kind == .live { state.select(s.id) } else { Task { await state.loadSession(s.id) } }
            }
        }
    }

    private var sidebarFooter: some View {
        VStack(spacing: 6) {
            HStack(spacing: 6) {
                Chip(text: String(format: "今日 ¥%.2f", state.todayCost), color: DS.dim, dot: false)
                Spacer(minLength: 4)
                if state.pendingCount > 0 {
                    Chip(text: "\(state.pendingCount) 待审批", color: DS.warn,
                         border: DS.mixedBorder(DS.warn), dot: true)
                }
                Chip(text: state.live.isEmpty ? "空闲" : "\(state.live.count) 运行",
                     color: state.live.isEmpty ? DS.dim : DS.ok,
                     border: state.live.isEmpty ? DS.line : DS.mixedBorder(DS.ok), dot: true)
            }
        }
        .padding(.horizontal, 10).padding(.vertical, 8)
        .background(DS.panel)
        .overlay(alignment: .top) { Rectangle().fill(DS.line).frame(height: 1) }
    }

    private func filtered(_ rows: [SessionInfo]) -> [SessionInfo] {
        let q = state.ui.sidebarFilter.lowercased()
        guard !q.isEmpty else { return rows }
        return rows.filter {
            $0.title.lowercased().contains(q) || $0.id.lowercased().contains(q)
                || $0.workspace.lowercased().contains(q)
        }
    }

    private func ordered(_ rows: [SessionInfo]) -> [SessionInfo] {
        rows.filter(\.pinned) + rows.filter { !$0.pinned }
    }
}

/// .welcome：没有选中会话时的落地页
struct NoSessionView: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            Spacer()
            Text("code-agent").font(DS.mono(22, .bold))
                .foregroundStyle(DS.accent2).tracking(0.6)
            Text("本地 Agent 后端 · 原生控制台").font(DS.mono(12))
                .foregroundStyle(DS.dim).padding(.top, 6).padding(.bottom, 18)
            HStack(spacing: 10) {
                starter("新建会话", "选工作区、模式与模型", "plus.square.on.square") { state.ui.showNew = true }
                starter("刷新列表", "拉取运行中与本地记录", "arrow.clockwise") {
                    Task { await state.refreshSessions() }
                }
            }
            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(DS.bg)
        .overlay(alignment: .topLeading) {
            if state.ui.sidebarCollapsed {
                SidebarToggleBtn(state: state).padding(.leading, 12).padding(.top, 34)
            }
        }
    }

    /// .starter：卡片式快捷入口
    private func starter(_ title: String, _ sub: String, _ symbol: String,
                         _ act: @escaping () -> Void) -> some View {
        Button(action: act) {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 6) {
                    Image(systemName: symbol).font(.system(size: 11)).foregroundStyle(DS.accent2)
                    Text(title).font(DS.mono(13, .semibold)).foregroundStyle(DS.accent2)
                }
                Text(sub).font(DS.mono(11)).foregroundStyle(DS.dim2)
            }
            .frame(width: 190, alignment: .leading)
            .padding(.horizontal, 14).padding(.vertical, 12)
            .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous).stroke(DS.line, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// 会话所在分组，决定行内动作（与 B/S 端 .sess-acts 一致）
enum SessionKind { case live, paused, archived }

/// .sess-item：一张卡，选中态用 accent 描边 + ring
struct SessionRow: View {
    let session: SessionInfo
    let state: AppState
    var kind: SessionKind = .live
    let active: Bool
    let onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 5) {
                    Circle().fill(DS.stateColor(session.state)).frame(width: 6, height: 6)
                    if session.unread {
                        Circle().fill(DS.accent).frame(width: 5, height: 5).help("未读")
                    }
                    Text(session.title)
                        .font(DS.mono(12, active ? .semibold : .regular))
                        .foregroundStyle(active ? DS.accent2 : DS.fg)
                        .lineLimit(1).truncationMode(.tail)
                    if session.pinned {
                        Image(systemName: "pin.fill").font(.system(size: 8)).foregroundStyle(DS.warn)
                            .help("已置顶")
                    }
                    Spacer(minLength: 4)
                    rowActs
                    if session.pending > 0 {
                        Text("\(session.pending)")
                            .font(DS.mono(10, .bold))
                            .foregroundStyle(hex(0x1A1200))
                            .padding(.horizontal, 5).padding(.vertical, 1)
                            .background(DS.warn, in: Capsule())
                    }
                    if session.isolated {
                        Image(systemName: "arrow.triangle.branch")
                            .font(.system(size: 9)).foregroundStyle(DS.dim2)
                            .help("隔离 worktree")
                    }
                }
                HStack(spacing: 6) {
                    if !session.group.isEmpty { tag(session.group, DS.accent2) }
                    if !session.mode.isEmpty { tag(session.mode, DS.accent) }
                    if !session.model.isEmpty { tag(session.model, DS.dim2) }
                    Spacer(minLength: 4)
                    Text(String(format: "¥%.2f", session.cost))
                        .font(DS.mono(11)).foregroundStyle(DS.dim)
                }
                Text(session.workspace)
                    .font(DS.mono(10))
                    .foregroundStyle(DS.dim2).lineLimit(1).truncationMode(.middle)
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(active ? DS.accent.opacity(0.10) : DS.panel2,
                        in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
                .stroke(active ? DS.accent : DS.line, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    /// .sess-acts：行内迷你动作；live=删除，paused=加载/归档，archived=加载/永久删除
    @ViewBuilder
    private var rowActs: some View {
        HStack(spacing: 4) {
            switch kind {
            case .live:
                rowAct("改名", help: "修改会话标题") { renamePrompt() }
                rowAct("删除", danger: true, help: "结束会话并移入归档（可从已归档恢复）") { confirmDeleteLive() }
            case .paused:
                rowAct("加载", help: "原会话就地加载并继续（不复制新会话）") {
                    Task { await state.loadSession(session.id) }
                }
                rowAct("归档", help: "仅手动归档；加载即可继续") {
                    Task { await state.archiveSession(session.id) }
                }
            case .archived:
                rowAct("加载", help: "原会话就地加载并继续（不复制新会话）") {
                    Task { await state.loadSession(session.id) }
                }
                rowAct("删除", danger: true, help: "永久删除归档，不可恢复") { confirmDeleteArchived() }
            }
            moreMenu
        }
    }

    /// ⋯ 菜单：置顶 / 分组 / 未读（与 B/S 端 meta 侧车一致）
    private var moreMenu: some View {
        Menu {
            Button(session.pinned ? "取消置顶" : "置顶") {
                Task { await state.setMeta(session.id, ["pinned": !session.pinned]) }
            }
            Button("设置分组…") { groupPrompt() }
            if !session.group.isEmpty {
                Button("清除分组") { Task { await state.setMeta(session.id, ["group": ""]) } }
            }
            Button(session.unread ? "标记已读" : "标记未读") {
                Task { await state.setMeta(session.id, ["unread": !session.unread]) }
            }
        } label: {
            Text("⋯")
                .font(.system(size: 11, weight: .bold))
                .foregroundStyle(DS.dim)
                .frame(width: 20, height: 16)
                .background(DS.panel3, in: RoundedRectangle(cornerRadius: 5, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 5, style: .continuous)
                    .stroke(DS.line2, lineWidth: 1))
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .frame(width: 24, height: 18)
        .help("更多：置顶 / 分组 / 未读")
    }

    private func renamePrompt() {
        let a = NSAlert()
        a.messageText = "会话改名"
        let f = NSTextField(string: session.title)
        f.frame = NSRect(x: 0, y: 0, width: 260, height: 24)
        a.accessoryView = f
        a.addButton(withTitle: "保存")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            let t = f.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if !t.isEmpty { Task { await state.renameSession(session.id, t) } }
        }
    }

    private func groupPrompt() {
        let a = NSAlert()
        a.messageText = "设置分组"
        a.informativeText = "分组名最长 40 字符；留空表示清除。"
        let f = NSTextField(string: session.group)
        f.frame = NSRect(x: 0, y: 0, width: 260, height: 24)
        a.accessoryView = f
        a.addButton(withTitle: "保存")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.setMeta(session.id, ["group": f.stringValue]) }
        }
    }

    private func rowAct(_ text: String, danger: Bool = false, help: String,
                        _ act: @escaping () -> Void) -> some View {
        Button(action: act) {
            Text(text).font(DS.mono(10, .medium))
                .foregroundStyle(danger ? DS.err : DS.dim)
                .padding(.horizontal, 6).padding(.vertical, 2)
                .background(DS.panel3, in: RoundedRectangle(cornerRadius: 5, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 5, style: .continuous)
                    .stroke(danger ? DS.err.opacity(0.45) : DS.line2, lineWidth: 1))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(help)
    }

    private func confirmDeleteLive() {
        let a = NSAlert()
        a.messageText = "删除会话"
        a.informativeText = "结束「\(session.title)」并移入归档（可从已归档恢复）。"
        a.alertStyle = .warning
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteSession(session.id) }
        }
    }

    private func confirmDeleteArchived() {
        let a = NSAlert()
        a.messageText = "永久删除归档会话"
        a.informativeText = "「\(session.title)」及其轨迹、检查点一并删除，不可恢复。"
        a.alertStyle = .critical
        a.addButton(withTitle: "永久删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteArchived(session.id) }
        }
    }

    /// .chg-file-kind：小方块状态标记
    private func tag(_ text: String, _ color: Color) -> some View {
        Text(text)
            .font(DS.mono(10, .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 5).padding(.vertical, 1)
            .overlay(RoundedRectangle(cornerRadius: 5, style: .continuous)
                .stroke(color.opacity(0.45), lineWidth: 1))
            .lineLimit(1)
    }
}

// MARK: - 会话详情

/// 底部汇总条的锚点：概览浮层挂到详情页顶层渲染，才能让「点外面任意处收起」的遮罩盖住整块聊天区。
private struct SummaryBarAnchorKey: PreferenceKey {
    static var defaultValue: Anchor<CGRect>? = nil
    static func reduce(value: inout Anchor<CGRect>?, nextValue: () -> Anchor<CGRect>?) {
        value = nextValue() ?? value
    }
}

struct SessionDetailView: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            header
            tabBar
            Rectangle().fill(DS.line).frame(height: 1)
            HStack(spacing: 0) {
                TimelinePane(state: state)
                if state.ui.tab != 0 {
                    Rectangle().fill(DS.line).frame(width: 1)
                    rightPanel.frame(width: 560)
                }
            }
            if state.turnSummaryVisible {
                TurnSummaryBar(state: state)
            }
            if !state.approvals.isEmpty {
                ApprovalTray(state: state)
            }
            composer
        }
        .background(DS.bg)
        .overlayPreferenceValue(SummaryBarAnchorKey.self) { anchor in
            if state.ui.turnSummaryOpen, let anchor {
                GeometryReader { proxy in
                    let r = proxy[anchor]
                    ZStack(alignment: .topLeading) {
                        Color.clear
                            .contentShape(Rectangle())
                            .onTapGesture {
                                withAnimation(.easeOut(duration: 0.12)) { state.ui.turnSummaryOpen = false }
                            }
                        TurnSummaryPopover(state: state)
                            .background(GeometryReader { g in
                                Color.clear.preference(key: TurnSummaryHKey.self, value: g.size.height)
                            })
                            .onPreferenceChange(TurnSummaryHKey.self) { h in
                                if abs(state.ui.turnSummaryPopH - h) > 0.5 { state.ui.turnSummaryPopH = h }
                            }
                            .offset(x: r.midX - 310, y: r.minY - state.ui.turnSummaryPopH - 6)
                            .transition(.opacity)
                    }
                }
            }
        }
    }

    /// 右侧面板（与 B/S 抽屉一致）：文件 / 检查点 / 改动 / 截图 / 监控
    @ViewBuilder
    private var rightPanel: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                Text(rightTitle).font(DS.mono(11, .semibold)).foregroundStyle(DS.sub)
                Spacer(minLength: 0)
                Button {
                    state.ui.tab = 0
                } label: {
                    Image(systemName: "xmark").font(.system(size: 9, weight: .bold))
                        .foregroundStyle(DS.dim)
                }
                .buttonStyle(.plain)
                .help("收起右侧面板")
            }
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            switch state.ui.tab {
            case 1: FilesPane(state: state)
            case 2: CheckpointsPane(state: state)
            case 3: ChangesPane(state: state)
            case 4: ShotsPane(state: state)
            case 6: DiagnosticsPane(state: state)
            default: MonitorPane(state: state)
            }
        }
        .background(DS.bg)
    }

    private var rightTitle: String {
        switch state.ui.tab {
        case 1: return "文件"
        case 2: return "检查点 · \(state.checkpoints.count)"
        case 3: return "改动 · \(state.ui.changes.count)"
        case 4: return "截图 · \(state.ui.shots.count)"
        case 6: return "诊断 · 用量/索引/百科/LSP"
        default: return "任务监控"
        }
    }

    /// 顶栏：页签组右对齐，中断紧跟「监控」（B/S 顺序）
    private var tabBar: some View {
        HStack(spacing: 8) {
            Spacer(minLength: 0)
            HStack(spacing: 0) {
                tabButton(1, "文件", "folder", count: 0)
                tabButton(2, "检查点", "clock.arrow.circlepath", count: state.checkpoints.count)
                tabButton(3, "改动", "plusminus", count: state.ui.changes.count)
                tabButton(4, "截图", "photo.on.rectangle", count: state.ui.shots.count)
                tabButton(5, "监控", "waveform.path.ecg", count: state.ui.monitorTasks.filter {
                    ["running", "queued"].contains($0["status"].text)
                }.count)
                tabButton(6, "诊断", "stethoscope", count: 0)
            }
            .background(DS.bg, in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 7, style: .continuous).stroke(DS.line2, lineWidth: 1))
            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
            // B/S 顶栏：中断紧跟在「监控」后面
            Button {
                Task { await state.interrupt() }
            } label: {
                Text("中断")
            }
            .buttonStyle(.webGhost)
            .disabled((state.snapshot?["state"].text ?? "") != "RUNNING")
            .help("中断本轮（⌘.）")
        }
        .padding(.horizontal, DS.gapL).padding(.vertical, 8)
        .background(DS.panel)
        .overlay(alignment: .bottom) { Rectangle().fill(DS.line).frame(height: 1) }
    }

    /// .chg-seg-btn：格与格之间 1px 分隔线；再点当前格收起右栏
    private func tabButton(_ idx: Int, _ title: String, _ symbol: String, count: Int) -> some View {
        let on = state.ui.tab == idx
        return Button {
            state.ui.tab = on ? 0 : idx
        } label: {
            HStack(spacing: 5) {
                Image(systemName: symbol).font(.system(size: 9, weight: .semibold))
                    .foregroundStyle(on ? DS.accent2 : DS.dim2)
                Text(title).font(DS.mono(11, on ? .semibold : .regular))
                    .foregroundStyle(on ? DS.fg : DS.dim)
                if count > 0 {
                    Text("\(count)").font(DS.mono(10, .bold))
                        .foregroundStyle(DS.dim2)
                }
            }
            .padding(.horizontal, 11).padding(.vertical, 5)
            .background(on ? DS.accent.opacity(0.16) : Color.clear)
            .overlay(alignment: .trailing) {
                if idx < 6 { Rectangle().fill(DS.line2).frame(width: 1) }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(title)
    }

    // MARK: 头部（#bar：状态点 + 标题 + 工作区 + 选择器，第二行是预算条与成本）

    private var header: some View {
        let s = state.snapshot
        let st = s?["state"].text ?? "-"
        let rawTitle = s?["title"].text ?? ""
        let titleText = rawTitle.isEmpty ? (state.selectedID ?? "-") : rawTitle
        return VStack(spacing: 0) {
            HStack(alignment: .center, spacing: 10) {
                if state.ui.sidebarCollapsed { SidebarToggleBtn(state: state) }
                Circle().fill(DS.stateColor(st)).frame(width: 8, height: 8)
                    .shadow(color: DS.stateColor(st).opacity(0.55), radius: 4)
                Text(titleText).font(DS.mono(13, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                    .fixedSize()
                Badge(text: state.selectedID ?? "", color: DS.dim)
                    .opacity(state.selectedID?.isEmpty ?? true ? 0 : 1)
                Spacer(minLength: 8)
                statusChip(st)
                Button {
                    exportTrajectory()
                } label: {
                    Image(systemName: "square.and.arrow.up")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(DS.dim)
                }
                .buttonStyle(.plain)
                .help("导出会话轨迹（JSON）")
            }
            // 侧栏展开时红绿灯压在侧栏上，详情头部只需小留白；收起时才让位给红绿灯
            .padding(.horizontal, 12)
            .padding(.top, state.ui.sidebarCollapsed ? 30 : 10)
            .padding(.bottom, 6)

            HStack(alignment: .center, spacing: 8) {
                Text(contextText(s)).font(DS.mono(11)).foregroundStyle(DS.dim).monospacedDigit()
                BudgetTrack(pct: contextPct(s), tone: contextColor(s))
                    .frame(minWidth: 70, maxWidth: 320)
                costSpans(s)
                // B/S btnNeeds：待审批提醒紧跟成本串（排在「排队 N」之后），页签按钮随之位于提醒之后
                if state.approvals.count > 0 {
                    Chip(text: "待审批 \(state.approvals.count)", color: DS.warn,
                         border: DS.mixedBorder(DS.warn), dot: true)
                        .padding(.leading, 4)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12).padding(.bottom, 6)
        }
        .background(DS.panel.opacity(0.92))
        .overlay(alignment: .bottom) { Rectangle().fill(DS.line).frame(height: 1) }
    }

    /// .cost：竖线分隔的一串数字（与 B/S 顶栏对齐：费用/缓存/活跃/轮次/排队）
    private func costSpans(_ s: J?) -> some View {
        let c = s?["cost"]
        let hit = (c?["cache_hit_rate"].doubleOr(0)) ?? 0
        let activeS = (s?["active_ms"].intOr(0) ?? 0) / 1000
        let live = state.liveBudget
        let rounds = state.liveCumRounds ?? (s?["rounds"].intOr(0) ?? 0)
        let turnStart = s?["turn_start_round"].intOr(rounds) ?? rounds
        let liveRounds = live?["turn_rounds"].int
        let liveMax = live?["max_rounds"].intOr(0) ?? 0
        let maxRounds = liveMax > 0 ? liveMax : (s?["last_max_rounds"].intOr(0) ?? 0)
        return HStack(spacing: 0) {
            costSpan("会话 \(costText(s))", DS.dim)
            if hit > 0 { costSpan(String(format: "缓存 %.1f%%", hit * 100), DS.dim) }
            if activeS > 0 { costSpan("活跃 \(activeS)s", DS.dim) }
            if let lr = liveRounds, lr > 0, maxRounds > 0 {
                costSpan("轮 \(lr)/\(maxRounds)（累计 \(rounds)）", DS.dim)
            } else {
                costSpan(maxRounds > 0 ? "轮 \(max(0, rounds - turnStart))/\(maxRounds)（累计 \(rounds)）"
                                       : "轮次 \(rounds)", DS.dim)
            }
            costSpan("排队 \(s?["queued_messages"].array.count ?? 0)",
                     (s?["queued_messages"].array.count ?? 0) > 0 ? DS.warn : DS.dim)
        }
    }

    private func costSpan(_ text: String, _ color: Color) -> some View {
        HStack(spacing: 8) {
            Rectangle().fill(DS.line).frame(width: 1).frame(height: 10)
            Text(text).font(DS.mono(11)).foregroundStyle(color).monospacedDigit().lineLimit(1)
        }
        .padding(.leading, 8)
    }

    private func nonEmpty(_ t: String?) -> String {
        let v = (t ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return v.isEmpty ? "-" : v
    }

    private func exportTrajectory() {
        guard let id = state.selectedID else { return }
        Task {
            do {
                let data = try await state.exportTrajectoryData(id)
                let p = NSSavePanel()
                p.nameFieldStringValue = "\(id)-trajectory.json"
                guard p.runModal() == .OK, let u = p.url else { return }
                try data.write(to: u)
            } catch {
                state.failure = error.localizedDescription
            }
        }
    }

    /// .chip.state-*：圆点 + 状态文本，边框与文字同色系
    private func statusChip(_ st: String) -> some View {
        let c = DS.stateColor(st)
        return Chip(text: st, color: c, border: DS.mixedBorder(c), dot: true)
    }

    /// .pick-btn：胶囊选择器，点开是原生菜单（NSMenu 保证自定义标签完整渲染）
    /// 不可用项仍展示（便于发现未配 Key 的模型），但标灰禁用；titles 只影响展示文本，回调始终拿到原始 id
    private func pillMenu(_ label: String, _ value: String,
                          options: @escaping () -> [String],
                          titles: @escaping () -> [String: String] = { [:] },
                          disabled: @escaping () -> Set<String> = { [] },
                          warn: Bool = false,
                          prepare: (() async -> Void)? = nil,
                          pick: @escaping (String) -> Void) -> some View {
        Button {
            let show = {
                let opts = options()
                let t = titles()
                let d = disabled()
                let menu = NSMenu()
                menu.autoenablesItems = false
                for m in opts {
                    let it = NSMenuItem(title: t[m] ?? m, action: #selector(PillMenuTarget.fire(_:)), keyEquivalent: "")
                    it.target = pillMenuTarget
                    it.representedObject = PillPick(m, pick)
                    it.state = m == value ? .on : .off
                    it.isEnabled = !d.contains(m)
                    menu.addItem(it)
                }
                menu.popUp(positioning: nil, at: NSEvent.mouseLocation, in: nil)
            }
            if let prepare {
                Task { @MainActor in
                    await prepare()
                    show()
                }
            } else {
                show()
            }
        } label: {
            PickPill(label: label, value: value, warn: warn)
        }
        .buttonStyle(.plain)
        .help(label)
    }

    private func costText(_ s: J?) -> String {
        guard let s else { return "—" }
        let c = s["cost"]
        // 快照里是 cost_total/display_cost_total；列表行里 cost 直接是数字
        let total = c["display_cost_total"].doubleOr(c["cost_total"].doubleOr(s["cost"].doubleOr()))
        let cur = c["display_currency"].text.isEmpty
            ? (c["currency"].text.isEmpty ? s["cost_currency"].text : c["currency"].text)
            : c["display_currency"].text
        let sym = cur == "CNY" || cur.isEmpty ? "¥" : cur
        return "\(sym)\(String(format: "%.4f", total))"
    }

    private func contextText(_ s: J?) -> String {
        guard let s else { return "—" }
        let b = state.liveBudget ?? s["breakdown"]
        let pct = b["percent"].doubleOr(contextPct(s) * 100)
        return String(format: "%.1f%% · %.1fk / %dk", pct, Double(b["total"].intOr()) / 1000, b["window"].intOr() / 1000)
    }

    private func contextPct(_ s: J?) -> Double {
        guard let s else { return 0 }
        let b = state.liveBudget ?? s["breakdown"]
        let w = b["window"].intOr()
        guard w > 0 else { return 0 }
        return Double(b["total"].intOr()) / Double(w)
    }

    private func contextColor(_ s: J?) -> Color {
        guard let s else { return DS.accent }
        let pct = contextPct(s)
        guard pct > 0 else { return DS.accent }
        return pct > 0.85 ? DS.err : pct > 0.65 ? DS.warn : DS.accent
    }

    private var streamColor: Color {
        switch state.streamState {
        case .open: return DS.ok
        case .connecting: return DS.warn
        case .closed: return DS.err
        case .idle: return DS.dim2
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

    /// #composer：与 Web 同构——图片/发送在输入行右侧；下行 模式·模型·中断 + 排队提示 + 隔离/插话勾选
    private var composer: some View {
        let hot = !state.input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let canSend = !state.sending && (hot || !state.ui.pendingImages.isEmpty)
        let busy = ["RUNNING", "AWAITING_APPROVAL"].contains(state.snapshot?["state"].text ?? "")
        let curModel = nonEmpty(state.snapshot?["model"].text)
        let curNoKey = state.models.first { $0.id == curModel }?.keyConfigured == false
        return VStack(spacing: 8) {
            queuePanel
            planCard
            slashSuggest
            HStack(alignment: .bottom, spacing: 8) {
                // 图片 chip 放在输入框内部上方：与文字同框，一次发送即同一条图文消息
                VStack(alignment: .leading, spacing: 0) {
                    imageChips
                        .padding(.horizontal, 8)
                        .padding(.top, 6)
                    ZStack(alignment: .topLeading) {
                        ComposerEditor(text: state.binding(\.input), onPasteImage: { name, dataURL in
                            state.ui.pendingImages.append(PendingImage(name: name, dataURL: dataURL))
                        })
                            .frame(height: editorHeight - 12)
                            .padding(.horizontal, 8).padding(.vertical, 6)
                        if state.input.isEmpty {
                            Text("输入消息，/ 触发命令；⌘↵ 发送，↵ 换行，⌘. 中断")
                                .font(DS.mono(13))
                                .foregroundStyle(DS.dim2)
                                .padding(.horizontal, 13).padding(.vertical, 14)
                                .allowsHitTesting(false)
                        }
                    }
                }
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                    .stroke(hot ? DS.accent : DS.line, lineWidth: 1))
                .shadow(color: hot ? DS.ring : .clear, radius: 3)

                Button {
                    attachImages()
                } label: {
                    Text("图片")
                }
                .buttonStyle(.webGhost)
                .help("附加图片（需视觉模型）")

                Button {
                    Task { await state.send() }
                } label: {
                    HStack(spacing: 5) {
                        if state.sending {
                            ProgressView().controlSize(.small).frame(width: 11, height: 11)
                        }
                        Text(busy ? "排队" : "发送")
                    }
                    .frame(minWidth: 44)
                }
                .buttonStyle(.webPrimary)
                .keyboardShortcut(.return, modifiers: .command)
                .disabled(!canSend)
                .help(busy ? "会话运行中：发送将排队，空闲后自动执行（⌘↵）" : "发送（⌘↵）")
            }

            HStack(spacing: 8) {
                pillMenu("模式", nonEmpty(state.snapshot?["mode"].text),
                         options: { ["READ_ONLY", "PLAN", "ASK", "AUTO"] }) { m in
                    Task { await state.switchMode(m) }
                }
                pillMenu("模型", curNoKey ? curModel + " · 未配 Key" : curModel,
                         options: { ["auto"] + state.models.map(\.id) },
                         titles: {
                             Dictionary(uniqueKeysWithValues: state.models
                                 .filter { !$0.keyConfigured }
                                 .map { ($0.id, "\($0.id)（未配 Key，不可用）") })
                         },
                         disabled: { Set(state.models.filter { !$0.keyConfigured }.map(\.id)) },
                         warn: curNoKey,
                         prepare: {
                             if state.models.isEmpty { await state.refreshModels(quiet: true) }
                         }) { m in
                    Task { await state.switchModel(m) }
                }
                Spacer(minLength: 12)
                Text("运行中输入默认排队；勾选「插话」在轮次边界抢占")
                    .font(DS.mono(11)).foregroundStyle(DS.dim2)
                Toggle(isOn: state.binding(\.ui.iso)) {
                    Text("隔离").font(DS.mono(11)).foregroundStyle(DS.sub)
                }
                .toggleStyle(.checkbox)
                .help("新会话使用独立 git 工作树；要求工作区是干净的 git 仓库")
                Toggle(isOn: state.binding(\.ui.steer)) {
                    Text("插话").font(DS.mono(11)).foregroundStyle(DS.sub)
                }
                .toggleStyle(.checkbox)
                .help("运行中发送时以 priority=HIGH 在轮次边界抢占排队")
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .background(DS.panel)
        .overlay(alignment: .top) { Rectangle().fill(DS.line).frame(height: 1) }
        .shadow(color: .black.opacity(0.25), radius: 9, y: -6)
        .onChange(of: state.input) { _, _ in state.inputChanged() }
    }

    /// 斜杠命令补全（B/S .suggest 同构：↑↓ 选择 / Tab·↵ 应用 / Esc 关闭）
    @ViewBuilder
    private var slashSuggest: some View {
        let items = state.suggestItems
        let sel = min(max(0, state.ui.sugIdx), max(0, items.count - 1))
        if !items.isEmpty && !state.ui.sugDismissed {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(items.enumerated()), id: \.element.id) { i, it in
                        Button {
                            state.applySuggest(at: i)
                        } label: {
                            HStack(spacing: 8) {
                                Text("/" + it.name)
                                    .font(DS.mono(11)).foregroundStyle(DS.accent2)
                                    .frame(minWidth: 120, alignment: .leading)
                                Text(it.description + "（" + (it.kind == "CONTROL" ? "控制类" : "提示类") + "）")
                                    .font(DS.mono(11)).foregroundStyle(DS.dim)
                                    .lineLimit(1).truncationMode(.tail)
                                Spacer(minLength: 0)
                            }
                            .padding(.horizontal, 12).padding(.vertical, 5)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(i == sel ? DS.panel3 : Color.clear)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .frame(height: min(CGFloat(items.count) * 27 + 6, 224))
            .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous).stroke(DS.line2, lineWidth: 1))
            .shadow(color: .black.opacity(0.35), radius: 8, y: 3)
        }
    }

    /// 排队消息：空闲自动发送，可插队或删除（与 B/S 端 .queue 一致）
    @ViewBuilder
    private var queuePanel: some View {
        let q = state.snapshot?["queued_messages"].array ?? []
        if !q.isEmpty {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 5) {
                    Image(systemName: "tray.full").font(.system(size: 9)).foregroundStyle(DS.warn)
                    Text("\(q.count) 条排队中，空闲时自动发送").font(.system(size: 10)).foregroundStyle(DS.dim)
                    Spacer(minLength: 0)
                }
                ForEach(q.indices, id: \.self) { i in
                    let qid = q[i]["id"].text
                    if state.ui.editingQueueID == qid {
                        HStack(spacing: 6) {
                            TextField("编辑待发送消息", text: state.binding(\.ui.queueDraft))
                                .textFieldStyle(.roundedBorder)
                                .font(DS.mono(11))
                                .onSubmit {
                                    let t = state.ui.queueDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                                    if !t.isEmpty { Task { await state.saveQueueEdit(queueID: qid, text: t) } }
                                }
                            Button("保存") {
                                let t = state.ui.queueDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !t.isEmpty else { return }
                                Task { await state.saveQueueEdit(queueID: qid, text: t) }
                            }
                            .buttonStyle(.webPrimary)
                            Button("取消") {
                                state.ui.editingQueueID = nil
                                state.ui.queueDraft = ""
                            }
                            .buttonStyle(.webGhost)
                        }
                        .padding(.horizontal, 8).padding(.vertical, 4)
                        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous)
                            .stroke(DS.accent, lineWidth: 1))
                    } else {
                        HStack(spacing: 6) {
                            if q[i]["internal"].boolOr() {
                                // 子代理回执由宿主自动送达，正文是结构化 JSON，不允许编辑/插队
                                Text("子代理回执 · 轮次边界自动送达")
                                    .font(DS.mono(11)).foregroundStyle(DS.sub)
                                    .lineLimit(1).truncationMode(.tail)
                                Spacer(minLength: 4)
                                Button("移除") { Task { await state.dropQueue(queueID: qid) } }
                                    .buttonStyle(.webMini)
                            } else {
                                Text(q[i]["text"].text).font(DS.mono(11)).foregroundStyle(DS.sub)
                                    .lineLimit(1).truncationMode(.tail)
                                Spacer(minLength: 4)
                                Button("编辑") {
                                    state.ui.editingQueueID = qid
                                    state.ui.queueDraft = q[i]["text"].text
                                }
                                .buttonStyle(.webMini)
                                Button("插队") { Task { await state.promote(queueID: qid) } }
                                    .buttonStyle(.webMini)
                                    .help("在下一轮次边界提前执行")
                                Button("移除") { Task { await state.dropQueue(queueID: qid) } }
                                    .buttonStyle(.webMini)
                            }
                        }
                        .padding(.horizontal, 8).padding(.vertical, 4)
                        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).stroke(DS.line, lineWidth: 1))
                    }
                }
            }
        }
    }

    /// PLAN 模式轮末计划卡：确认后执行（与 B/S 端 .plan-card 一致）
    @ViewBuilder
    private var planCard: some View {
        if !state.ui.planText.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 6) {
                    Image(systemName: "checklist").font(.system(size: 10, weight: .bold)).foregroundStyle(DS.accent2)
                    Text("计划待确认").font(.system(size: 11, weight: .semibold)).foregroundStyle(DS.accent2)
                    Spacer(minLength: 0)
                }
                MDBlocksView(source: state.ui.planText)
                    .frame(maxWidth: .infinity, alignment: .leading)
                HStack(spacing: 8) {
                    Spacer(minLength: 0)
                    Button("确认执行") { Task { await state.approvePlan() } }.buttonStyle(.webPrimary)
                    Button("关闭") { state.ui.planText = "" }.buttonStyle(.webGhost)
                }
            }
            .padding(12)
            .background(DS.accent.opacity(0.08), in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous)
                .stroke(DS.mixedBorder(DS.accent, 0.6), lineWidth: 1))
        }
    }

    @ViewBuilder
    private var imageChips: some View {
        if !state.ui.pendingImages.isEmpty {
            HStack(spacing: 6) {
                ForEach(state.ui.pendingImages) { img in
                    HStack(spacing: 4) {
                        Image(systemName: "photo").font(.system(size: 9)).foregroundStyle(DS.accent2)
                        Text(img.name).font(.system(size: 10))
                            .foregroundStyle(DS.sub).lineLimit(1)
                        Button {
                            state.ui.pendingImages.removeAll { $0.id == img.id }
                        } label: {
                            Image(systemName: "xmark").font(.system(size: 8, weight: .bold)).foregroundStyle(DS.dim)
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.horizontal, 6).padding(.vertical, 3)
                    .background(DS.panel3, in: RoundedRectangle(cornerRadius: 5, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 5, style: .continuous).stroke(DS.line, lineWidth: 1))
                }
                Spacer(minLength: 0)
            }
        }
    }

    private func attachImages() {
        let p = NSOpenPanel()
        p.canChooseFiles = true
        p.canChooseDirectories = false
        p.allowsMultipleSelection = true
        p.allowedContentTypes = [.png, .jpeg, .gif, .webP, .heic]
        guard p.runModal() == .OK else { return }
        for u in p.urls {
            guard let d = try? Data(contentsOf: u), d.count <= 5_000_000 else { continue }
            let ext = u.pathExtension.lowercased()
            let mime = ext == "png" ? "image/png" : (ext == "gif" ? "image/gif" : (ext == "webp" ? "image/webp" : "image/jpeg"))
            state.ui.pendingImages.append(PendingImage(
                name: u.lastPathComponent,
                dataURL: "data:\(mime);base64," + d.base64EncodedString()))
        }
    }
}

// MARK: - 会话栏收起/展开（与 B/S 端汉堡按钮同位）

/// 输入框上方固定审批托盘（对齐 B/S）：允许/拒绝 + 授权范围 + 拒绝理由 + 超时倒计时条
struct ApprovalTray: View {
    let state: AppState
    /// 托盘最高占位：审批卡正文再长也不能把按钮和输入区顶出窗口
    private static let maxH: CGFloat = 280

    var body: some View {
        ScrollView(.vertical) {
            VStack(spacing: 6) {
                ForEach(state.approvals) { a in card(a) }
            }
            .padding(.horizontal, DS.gapL)
            .padding(.top, 8)
            .background(GeometryReader { g in
                Color.clear.preference(key: ApprovalTrayHKey.self, value: g.size.height)
            })
        }
        .scrollIndicators(.visible)
        .frame(height: min(max(64, state.ui.approvalTrayH), Self.maxH))
        .onPreferenceChange(ApprovalTrayHKey.self) { h in
            if abs(state.ui.approvalTrayH - h) > 0.5 { state.ui.approvalTrayH = h }
        }
    }

    private func card(_ a: Approval) -> some View {
        TimelineView(.periodic(from: .now, by: 1)) { ctx in
            let remain = max(0, Int(Double(a.expiresAt) / 1000 - ctx.date.timeIntervalSince1970))
            let scope = state.ui.trayScopes[a.id] ?? "once"
            VStack(alignment: .leading, spacing: 6) {
                Text("需要审批：\(a.tool)")
                    .font(.system(size: 13, weight: .bold)).foregroundStyle(DS.warn)
                if !a.reason.isEmpty {
                    Text(a.reason).font(DS.mono(11)).foregroundStyle(DS.sub)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if !a.detail.isEmpty {
                    Text(a.detail).font(DS.mono(11)).foregroundStyle(DS.dim)
                        .fixedSize(horizontal: false, vertical: true)
                }
                // 参数正文可滚动限高：Bash 长命令会把卡片撑到窗口外，按钮就点不到了
                ScrollView(.vertical) {
                    Text(argsJSON(a)).font(DS.mono(11)).foregroundStyle(DS.fg)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(8)
                }
                .frame(height: 100)
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6))
                HStack(spacing: 8) {
                    Button("允许 (y)") {
                        Task { await state.decide(requestID: a.id, decision: "allow", scope: scope) }
                    }
                    .buttonStyle(.webOK)
                    Button("拒绝 (n)") { state.ui.denyTarget = a.id }
                        .buttonStyle(.webNo)
                    Picker("", selection: Binding(
                        get: { scope },
                        set: { state.ui.trayScopes[a.id] = $0 }
                    )) {
                        Text("仅本次").tag("once")
                        Text("本目录放行").tag("session_dir")
                        Text("本会话放行").tag("session")
                    }
                    .labelsHidden().frame(width: 130)
                    if state.ui.denyTarget == a.id {
                        TextField("拒绝理由（可选）", text: state.binding(\.ui.denyReason))
                            .textFieldStyle(.roundedBorder).frame(maxWidth: 200)
                        Button("确认拒绝") {
                            let r = state.ui.denyReason
                            Task {
                                await state.decide(requestID: a.id, decision: "deny",
                                                    scope: "once", reason: r)
                                state.ui.denyTarget = nil
                                state.ui.denyReason = ""
                            }
                        }
                        .buttonStyle(.webNo)
                    }
                    Spacer(minLength: 0)
                    Text("超时 \(remain)s 自动拒绝")
                        .font(DS.mono(10)).foregroundStyle(DS.dim2).monospacedDigit()
                }
                .font(.system(size: 11))
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Capsule().fill(DS.panel2)
                        Capsule().fill(DS.warn)
                            .frame(width: geo.size.width * min(1.0, Double(remain) / 300.0))
                    }
                }
                .frame(height: 3)
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD))
            .overlay(RoundedRectangle(cornerRadius: DS.rMD).stroke(DS.warn.opacity(0.6), lineWidth: 1))
        }
    }

    private func argsJSON(_ a: Approval) -> String {
        guard !a.args.isEmpty else { return "{}" }
        let body = a.args.keys.sorted().map { k in
            let v = a.args[k]!
                .replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"")
                .replacingOccurrences(of: "\n", with: "\\n")
            return "  \"\(k)\": \"\(v)\""
        }.joined(separator: ",\n")
        return "{\n\(body)\n}"
    }
}

/// 审批托盘内容高度（未限高前）：托盘按内容自适应，超过上限才滚动
private struct ApprovalTrayHKey: PreferenceKey {
    static var defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

struct SidebarToggleBtn: View {
    let state: AppState

    var body: some View {
        Button(action: { state.ui.sidebarCollapsed.toggle() }) {
            Image(systemName: "line.3.horizontal")
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(DS.sub)
                .frame(width: 28, height: 22)
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).stroke(DS.line, lineWidth: 1))
                .contentShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
        .buttonStyle(.plain)
        .keyboardShortcut("b", modifiers: .command)
        .help(state.ui.sidebarCollapsed ? "展开会话栏（⌘B）" : "收起会话栏（⌘B）")
    }
}

// MARK: - 时间线

/// 时间线用户滚动探针：内容撑高/布局重排同样会移动底部锚点，单看几何变化分不清
/// 「用户上翻」与「流式增长」。直接挂到外层 NSScrollView，只有真实滚动（触控板/滚轮/
/// 滚动条/键盘翻页）才会改 contentView 的 bounds——用它判定贴底，内容增长不会把
/// 正在回看的用户拽回底部。
private struct TimelineScrollProbe: NSViewRepresentable {
    let onScroll: (_ atBottom: Bool) -> Void

    final class ProbeView: NSView {
        var onScroll: ((Bool) -> Void)?
        private weak var scrollView: NSScrollView?
        private var tokens: [NSObjectProtocol] = []

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            bind()
        }

        override func viewDidMoveToSuperview() {
            super.viewDidMoveToSuperview()
            bind()
        }

        deinit { unbind() }

        private func bind() {
            unbind()
            guard window != nil, let sv = enclosingScrollView else { return }
            scrollView = sv
            sv.contentView.postsBoundsChangedNotifications = true
            let center = NotificationCenter.default
            tokens.append(center.addObserver(forName: NSView.boundsDidChangeNotification,
                                             object: sv.contentView, queue: .main) { [weak self] _ in
                self?.report()
            })
            for name in [NSScrollView.willStartLiveScrollNotification,
                         NSScrollView.didLiveScrollNotification,
                         NSScrollView.didEndLiveScrollNotification] {
                tokens.append(center.addObserver(forName: name, object: sv, queue: .main) { [weak self] _ in
                    self?.report()
                })
            }
        }

        private func unbind() {
            let center = NotificationCenter.default
            tokens.forEach { center.removeObserver($0) }
            tokens.removeAll()
            scrollView = nil
        }

        private func report() {
            guard let sv = scrollView, let doc = sv.documentView else { return }
            let vis = sv.contentView.documentVisibleRect
            let gap = doc.isFlipped
                ? doc.bounds.height - vis.maxY
                : vis.minY - doc.bounds.minY
            onScroll?(gap <= 40)
        }
    }

    func makeNSView(context: Context) -> ProbeView {
        let v = ProbeView()
        v.onScroll = onScroll
        return v
    }

    func updateNSView(_ v: ProbeView, context: Context) {
        v.onScroll = onScroll
    }
}

struct TimelinePane: View {
    let state: AppState

    /// 固定顶部锚点：内容被清空/整体替换时把视口拉回来，旧滚动偏移不能落在新内容之外
    private static let topAnchorID = "__tl_top_anchor__"
    /// 固定底部锚点：跟随滚动只认这个稳定 id，不跟着 groups.last 的 id 每批变化
    private static let bottomAnchorID = "__tl_bottom_anchor__"

    private var streamColor: Color {
        switch state.streamState {
        case .open: return DS.ok
        case .connecting: return DS.warn
        case .closed: return DS.err
        case .idle: return DS.dim2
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

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapM) {
                Toggle("只看重要", isOn: state.binding(\.ui.onlyImportant))
                    .toggleStyle(.switch).controlSize(.mini)
                    .font(.caption)
                HStack(spacing: 5) {
                    Circle().fill(streamColor).frame(width: 6, height: 6)
                    Text(streamLabel).font(DS.mono(10)).foregroundStyle(DS.dim)
                }
                .help("SSE 事件流状态；断线会用 Last-Event-ID 补发")
                Spacer()
                Text("\(rows.count) 条")
                    .font(.system(size: 11)).foregroundStyle(DS.faint).monospacedDigit()
                Button {
                    state.clearTimeline()
                } label: {
                    Label("清空", systemImage: "trash").font(.system(size: 11))
                }
                .buttonStyle(.borderless).foregroundStyle(DS.sub)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, 6)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            ScrollViewReader { proxy in
                ScrollView {
                    // 锚点必须放在 LazyVStack 外面：懒容器里未被实例化的子视图没有布局，
                    // scrollTo 到这种 id 会落空/错位（整片空白的主因）；外层 VStack 的子视图始终存在
                    VStack(alignment: .leading, spacing: 2) {
                        Color.clear.frame(height: 1).id(Self.topAnchorID)
                        if groups.isEmpty {
                            TimelinePlaceholder(state: state)
                        }
                        // 分组数在百级（事件已折叠进轮次卡），用普通 VStack 全量实例化：
                        // LazyVStack 在整段替换/裁剪后可能停在未实例化空白带，这是空白的根源
                        VStack(alignment: .leading, spacing: 2) {
                            ForEach(groups) { g in
                                switch g {
                                case .plain(let item):
                                    TimelineRow(state: state, item: item).id(item.id)
                                case .turn(let turn):
                                    TurnGroupView(state: state, turn: turn).id(turn.id)
                                }
                            }
                        }
                        // 过滤切换/结构缩行时换身份强制重建：LazyVStack 会复用旧的惰性布局
                        // 缓存，行集合被整体替换后容易停在未实例化状态（整片空白）
                        .id("tl-\(state.ui.onlyImportant ? "imp" : "all")-\(state.ui.repaintEpoch)")
                        Color.clear.frame(height: 1).id(Self.bottomAnchorID)
                    }
                    .padding(.leading, DS.gapS).padding(.trailing, DS.gapM).padding(.vertical, DS.gapS)
                    .background(TimelineScrollProbe { at in
                        // 只有用户滚动会走到这里：上翻摘跟随、回底恢复；异步落状态避免改在视图更新中
                        DispatchQueue.main.async {
                            guard state.ui.tlFollow != at else { return }
                            state.ui.tlFollow = at
                            Trace.log("tl_follow \(at ? 1 : 0)")
                        }
                    })
                }
                .background(DS.bg)
                // 左侧留白与表头/侧栏同色：否则表头贴边、正文左侧却是一条暗色竖带，
                // 两栏之间看起来多出一道「缝隙」
                .overlay(alignment: .leading) {
                    if !state.ui.sidebarCollapsed {
                        Rectangle().fill(DS.panel).frame(width: DS.gapS).allowsHitTesting(false)
                    }
                }
                .onChange(of: state.selectedID) { _, _ in
                    // 切会话会整段替换内容；旧滚动偏移若比新内容还深，视口就停在空白背景上
                    // （占位提示在顶部，用户看不到）。内容还没到时先把视口拉回顶部，
                    // 回放到达后由跟随逻辑带到底部。
                    guard groups.isEmpty else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.topAnchorID, anchor: .top) }
                }
                .onChange(of: state.timeline.count) { old, new in
                    if new < old && new == 0 {
                        // 时间线被清空（切会话/后端重启后重建连接）：把视口拉回占位提示处
                        DispatchQueue.main.async { proxy.scrollTo(Self.topAnchorID, anchor: .top) }
                    }
                    guard state.ui.tlFollow, !groups.isEmpty else { return }
                    followScroll(proxy)
                }
                .onChange(of: state.turnSummaryVisible) { _, _ in
                    // 概览条出现/消失会改时间线高度，底部对齐随之失效，重新贴底
                    guard state.ui.tlFollow, !groups.isEmpty else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .onChange(of: state.ui.onlyImportant) { _, _ in
                    // 过滤开关会整体替换行集合：旧偏移比新内容深就会停在空白背景上。
                    // 立刻按当前视角重钉（跟随态贴底、上翻态回顶），布局落定后再校一次
                    guard !groups.isEmpty else { return }
                    let target = state.ui.tlFollow ? Self.bottomAnchorID : Self.topAnchorID
                    let anchor: UnitPoint = state.ui.tlFollow ? .bottom : .top
                    DispatchQueue.main.async { proxy.scrollTo(target, anchor: anchor) }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                        proxy.scrollTo(target, anchor: anchor)
                    }
                }
                .onChange(of: state.ui.repaintEpoch) { _, _ in
                    guard !groups.isEmpty else { return }
                    let target = state.ui.tlFollow ? Self.bottomAnchorID : Self.topAnchorID
                    let anchor: UnitPoint = state.ui.tlFollow ? .bottom : .top
                    DispatchQueue.main.async { proxy.scrollTo(target, anchor: anchor) }
                }
                .onChange(of: groups.count) { old, new in
                    Trace.log("groups \(old)->\(new) follow=\(state.ui.tlFollow) events=\(state.timeline.count)")
                    // 上下文压缩/历史裁剪会把一批行合并或删除：只有跟随态才重建并贴底，
                    // 上翻回看的用户不能被拽回底部
                    guard new < old, !groups.isEmpty, state.ui.tlFollow else { return }
                    state.ui.repaintEpoch &+= 1
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResizeNotification)) { _ in
                    // 窗口尺寸变化后 LazyVStack 偶发整片失配：跟随态下重新对齐底部锚点
                    guard state.ui.tlFollow, !groups.isEmpty else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .task(id: state.selectedID) {
                    // 兜底自愈：滚动区偶发停在未实例化区域（整片空白）时，
                    // 周期性无动画对齐底部锚点把行拉回来；用户上翻会摘掉跟随，不会打架
                    while !Task.isCancelled {
                        try? await Task.sleep(nanoseconds: 1_500_000_000)
                        if Task.isCancelled { return }
                        guard state.ui.tlFollow, !groups.isEmpty else { continue }
                        proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom)
                    }
                }
            }
        }
    }

    /// 跟随滚动：无动画。
    /// 100ms 批冲下每批都发 scrollTo 动画会互相打断，LazyVStack 可能停在未实例化的空白带（整片空白）。
    private func followScroll(_ proxy: ScrollViewProxy) {
        proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom)
        // 新行撑高是异步的，首跳可能落短；补一次静默校正
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.12) {
            guard state.ui.tlFollow else { return }
            proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom)
        }
    }

    /// 空时间线不是「页面空白」：按流状态给出人话提示，
    /// 大轨迹回放/切换会话的头几秒也要让用户知道在加载而不是卡死。
    private struct TimelinePlaceholder: View {
        let state: AppState

        var body: some View {
            VStack(spacing: 10) {
                switch (state.selectedID, state.streamState) {
                case (nil, _):
                    Text("未选择会话").font(.system(size: 12)).foregroundStyle(DS.dim)
                case (_, .connecting), (_, .idle):
                    ProgressView().controlSize(.small)
                    Text("正在连接事件流…").font(.system(size: 12)).foregroundStyle(DS.dim)
                case let (_, .closed(msg)):
                    Text("事件流断开：\(msg)").font(.system(size: 12)).foregroundStyle(DS.err)
                    Text("正在重连，稍候会自动补发历史").font(.system(size: 11)).foregroundStyle(DS.faint)
                case (_, .open):
                    if state.ui.onlyImportant && !state.timeline.isEmpty {
                        Text("当前筛选下没有重要消息（共 \(state.timeline.count) 条）")
                            .font(.system(size: 12)).foregroundStyle(DS.dim)
                    } else {
                        Text("暂无消息，发送一条指令开始").font(.system(size: 12)).foregroundStyle(DS.dim)
                    }
                }
            }
            .frame(maxWidth: .infinity)
            .padding(.top, 48)
        }
    }

    /// 与 B/S 同构的分段：一次用户指令到 result 之间的过程事件折进「执行中/执行完成」卡，
    /// 用户消息与 hello/queue_changed 等全程性事件留在卡外。
    private var groups: [TimelineGroup] {
        let turnBody: Set<String> = ["thinking", "message", "tool_call",
                                     "cost_notice", "cost_estimate", "model_switch", "error", "permission_result",
                                     "subagent_start", "subagent_progress",
                                     "subagent_done", "plan_approved"]
        var out: [TimelineGroup] = []
        var cur: [TimelineItem] = []
        // 执行卡进行中到达的卡外事件（queue_changed/compressed/hello…）：B/S 先 push 行进流、不关执行卡
        var pending: [TimelineItem] = []
        func flush(_ result: TimelineItem?) {
            if !cur.isEmpty || result != nil {
                out.append(.turn(TurnSlice(items: cur, result: result)))
                cur.removeAll()
            }
            for p in pending { out.append(.plain(p)) }
            pending.removeAll()
        }
        for it in rows {
            if it.event == "user_message" {
                // 仅 user_message / result 收卡；其他事件不能切段
                flush(nil)
                out.append(.plain(it))
            } else if it.event == "result" {
                flush(it)
            } else if it.event == "question_ask" {
                // 提问卡独立成行：先把已累积的过程收成一段并标记 awaiting（这一轮并没有结束）
                if !cur.isEmpty {
                    out.append(.turn(TurnSlice(items: cur, result: nil, awaiting: true)))
                    cur.removeAll()
                }
                for p in pending { out.append(.plain(p)) }
                pending.removeAll()
                out.append(.plain(it))
            } else if turnBody.contains(it.event) {
                cur.append(it)
            } else if cur.isEmpty {
                out.append(.plain(it))
            } else {
                pending.append(it)
            }
        }
        flush(nil)
        // B/S finishTimeline：中途注入的用户消息把上一段标成「执行完成」，只有末段还可能是运行中
        if let i = out.lastIndex(where: { if case .turn = $0 { return true } else { return false } }),
           case .turn(var t) = out[i] {
            t.isLast = true
            out[i] = .turn(t)
        }
        // 提问已作答/继续执行：前一段的 awaiting 收口，按「执行完成」展示（仍在等待的保持可交互态）
        for i in out.indices {
            guard case .turn(var t) = out[i], t.awaiting else { continue }
            var waiting = false
            if i + 1 < out.count, case .plain(let q) = out[i + 1], q.event == "question_ask" {
                waiting = state.isAskPending(q.payload["request_id"].text)
            }
            if !t.isLast && !waiting {
                t.awaiting = false
                out[i] = .turn(t)
            }
        }
        return out
    }

    private var rows: [TimelineItem] {
        guard state.ui.onlyImportant else { return state.timeline }
        return state.timeline.filter {
            [.warn, .error, .ok].contains($0.level)
                || ["permission_result", "result", "error", "cost_notice", "model_switch"]
                    .contains($0.event)
        }
    }
}

// MARK: - 本轮概览（B/S #turnSummary 同构）

private struct TurnSummaryHKey: PreferenceKey {
    static var defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}

/// 底部汇总条：任务 d/t · 步骤 d/t · 文件 · +A −M · 状态；点击向上弹出概览浮层
struct TurnSummaryBar: View {
    let state: AppState

    private var files: [TurnFile] { state.turnFiles }
    private var taskTotal: Int { state.turnTasks.filter { $0.status != "dropped" }.count }
    private var taskDone: Int { state.turnTasks.filter { $0.status == "completed" }.count }
    private var stepDone: Int { state.turnSteps.filter { $0.status == "completed" }.count }
    private var failures: Int { state.turnFailureCount }
    private var running: Bool { !state.turnFinished }
    private var summaryColor: Color { failures > 0 ? DS.err : running ? DS.accent : DS.ok }
    private var stateText: String {
        failures > 0 ? "\(failures) 失败" : !state.turnHasTools ? "就绪" : state.turnFinished ? "已完成" : "运行中"
    }
    private var filesText: String {
        if !files.isEmpty { return "\(files.count) 个文件已修改" }
        return state.turnFinished ? "本轮无文件变更" : "暂无文件变更"
    }

    var body: some View {
        VStack(spacing: 0) {
            Button {
                let opening = !state.ui.turnSummaryOpen
                withAnimation(.easeOut(duration: 0.12)) { state.ui.turnSummaryOpen = opening }
                // 打开时校准一次快照：空闲会话自上次轮末后可能没再收到事件，起点停在上上轮
                if opening, let id = state.selectedID {
                    Task { await state.loadSnapshot(id, quiet: true) }
                }
            } label: {
                HStack(spacing: 10) {
                    if running {
                        ProgressView().controlSize(.mini).scaleEffect(0.7)
                            .frame(width: 12, height: 12).tint(summaryColor)
                    } else {
                        Circle().fill(summaryColor).frame(width: 8, height: 8)
                    }
                    if taskTotal > 0 {
                        Text("任务 \(taskDone)/\(taskTotal)")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(taskDone == taskTotal ? DS.ok : summaryColor)
                    }
                    if !state.turnSteps.isEmpty {
                        Text("步骤 \(stepDone)/\(state.turnSteps.count)")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(stepDone == state.turnSteps.count ? DS.ok : summaryColor)
                    }
                    Text(filesText).font(.system(size: 12)).foregroundStyle(DS.dim)
                        .lineLimit(1).truncationMode(.tail)
                    Spacer(minLength: 8)
                    if files.contains(where: { $0.hasStat }) {
                        let stat = files.filter { $0.hasStat }
                        HStack(spacing: 6) {
                            Text("+\(stat.reduce(0) { $0 + $1.add })").foregroundStyle(DS.addText)
                            Text("−\(stat.reduce(0) { $0 + $1.del })").foregroundStyle(DS.delText)
                        }.font(DS.mono(11, .bold))
                    }
                    Text(stateText)
                        .font(.system(size: 10, weight: .medium))
                        .foregroundStyle(summaryColor)
                        .padding(.horizontal, 7).padding(.vertical, 1)
                        .overlay(Capsule().stroke(summaryColor.opacity(0.45), lineWidth: 1))
                    Image(systemName: state.ui.turnSummaryOpen ? "chevron.down" : "chevron.up")
                        .font(.system(size: 9, weight: .semibold)).foregroundStyle(DS.dim2)
                }
                .padding(.horizontal, 12).padding(.vertical, 7)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(DS.panel2, in: Capsule())
                .overlay(Capsule().stroke(DS.line2, lineWidth: 1))
                .shadow(color: .black.opacity(0.35), radius: 12, y: -2)
                .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .frame(maxWidth: 720)
            .help("本轮任务 / 执行步骤 / 变更文件")
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 16).padding(.bottom, 8)
        // 概览浮层由 SessionDetailView 顶层渲染（可盖全聊天区做「点外部收起」），这里只提供锚点
        .anchorPreference(key: SummaryBarAnchorKey.self, value: .bounds) { $0 }
    }
}

/// 「本轮任务 / 本轮执行步骤 / 变更文件」浮层（对应 B/S #turnSummaryPopover）
struct TurnSummaryPopover: View {
    let state: AppState

    private var sortedTasks: [TurnStep] {
        let order: [String: Int] = ["in_progress": 0, "pending": 1, "completed": 2, "dropped": 3]
        return state.turnTasks.sorted { (order[$0.status] ?? 9) < (order[$1.status] ?? 9) }
    }
    private var allOpen: Bool { state.ui.allDetail == true }
    private var showSections: Bool { !state.turnTasks.isEmpty || !state.turnSteps.isEmpty }
    /// overlay 里拿不到宽高提案，ScrollView 会塌成 0 高；按行数预算固定内容高度
    private var contentHeight: CGFloat {
        var h: CGFloat = 0
        if !sortedTasks.isEmpty { h += 22 + CGFloat(sortedTasks.count) * 23 }
        if !state.turnSteps.isEmpty { h += 22 + CGFloat(state.turnSteps.count) * 23 }
        if showSections || !state.turnFiles.isEmpty {
            h += 22
            h += state.turnFiles.isEmpty ? 42 : CGFloat(state.turnFiles.count) * 29
        }
        return min(h + 8, 360)
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Text("本轮概览").font(.system(size: 13, weight: .bold)).foregroundStyle(DS.fg)
                Spacer(minLength: 8)
                mini("全部变更") {
                    state.ui.turnSummaryOpen = false
                    state.ui.chgScope = -1
                    state.ui.tab = 3
                }
                mini(allOpen ? "收起全部明细" : "展开全部明细") {
                    let open = !allOpen
                    withAnimation(.easeOut(duration: 0.12)) {
                        state.ui.allDetail = open
                        // 与 B/S 一致：只联动步骤卡/工具卡，不展开正文消息
                        let ids = Set(state.turnItems.filter { $0.event == "tool_call" }.map(\.id))
                        if open { state.ui.expanded.formUnion(ids) }
                        else { state.ui.expanded.subtract(ids) }
                    }
                }
            }
            .padding(.horizontal, 12).padding(.vertical, 9)
            .background(DS.panel2)
            Rectangle().fill(DS.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if !sortedTasks.isEmpty {
                        secHead("本轮任务")
                        ForEach(sortedTasks) { summaryRow($0) }
                    }
                    if !state.turnSteps.isEmpty {
                        secHead("本轮执行步骤")
                        ForEach(state.turnSteps) { summaryRow($0) }
                    }
                    if showSections || !state.turnFiles.isEmpty {
                        secHead(state.turnFiles.isEmpty ? "变更文件"
                                : "变更文件 · \(state.turnFiles.count)")
                        if state.turnFiles.isEmpty {
                            Text("本轮暂无文件变更")
                                .font(.system(size: 12)).foregroundStyle(DS.dim2)
                                .frame(maxWidth: .infinity).padding(.vertical, 14)
                        } else {
                            ForEach(state.turnFiles) { fileRow($0) }
                        }
                    }
                }
                .padding(.bottom, 6)
            }
            .frame(height: contentHeight)
        }
        .frame(width: 620)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(DS.line2, lineWidth: 1))
        .shadow(color: .black.opacity(0.5), radius: 22, y: 10)
        .onExitCommand { state.ui.turnSummaryOpen = false }
        .background(
            Button("") { state.ui.turnSummaryOpen = false }
                .keyboardShortcut(.escape, modifiers: [])
                .opacity(0).frame(width: 0, height: 0)
        )
    }

    private func mini(_ t: String, _ act: @escaping () -> Void) -> some View {
        Button(action: act) {
            Text(t).font(.system(size: 11, weight: .medium)).foregroundStyle(DS.sub)
                .padding(.horizontal, 9).padding(.vertical, 3)
                .background(DS.panel3, in: Capsule())
                .overlay(Capsule().stroke(DS.line, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private func secHead(_ t: String) -> some View {
        Text(t).font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.dim2).kerning(0.6)
            .padding(.horizontal, 12).padding(.top, 9).padding(.bottom, 3)
            .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func summaryRow(_ s: TurnStep) -> some View {
        HStack(spacing: 8) {
            if s.status == "in_progress" {
                SpinCircle(color: color(s.status)).frame(width: 14)
            } else {
                Image(systemName: glyph(s.status))
                    .font(.system(size: 11)).foregroundStyle(color(s.status))
                    .frame(width: 14)
            }
            Text(s.text).font(.system(size: 12))
                .foregroundStyle(s.status == "completed" || s.status == "dropped" ? DS.dim2 : DS.dim)
                .strikethrough(s.status == "dropped", color: DS.dim2)
                .lineLimit(1).truncationMode(.tail)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 12).padding(.vertical, 4)
    }

    private func fileRow(_ f: TurnFile) -> some View {
        let created = f.created
        return HStack(spacing: 10) {
            Text(created ? "新增" : "修改")
                .font(DS.mono(10, .medium))
                .foregroundStyle(created ? DS.ok : DS.accent2)
                .padding(.horizontal, 5).padding(.vertical, 1)
                .overlay(RoundedRectangle(cornerRadius: 5)
                    .stroke((created ? DS.ok : DS.accent2).opacity(0.45), lineWidth: 1))
            Button {
                state.ui.turnSummaryOpen = false
                state.openTurnFile(f)
            } label: {
                Text(f.path).font(DS.mono(11)).foregroundStyle(DS.accent2)
                    .lineLimit(1).truncationMode(.middle)
            }
            .buttonStyle(.plain)
            .help("在变更窗口中查看完整对比：\(f.path)")
            Spacer(minLength: 6)
            if f.hasStat {
                Text("+\(f.add)").font(DS.mono(10, .bold)).foregroundStyle(DS.addText)
                Text("−\(f.del)").font(DS.mono(10, .bold)).foregroundStyle(DS.delText)
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 7)
        .overlay(alignment: .bottom) { Rectangle().fill(DS.line).frame(height: 1) }
    }

    private func glyph(_ status: String) -> String {
        switch status {
        case "completed", "done", "success": return "checkmark.circle.fill"
        case "in_progress", "running", "doing": return "circle.dashed"
        case "dropped", "cancelled": return "nosign"
        default: return "circle"
        }
    }

    private func color(_ status: String) -> Color {
        switch status {
        case "completed", "done", "success": return DS.ok
        case "in_progress", "running", "doing": return DS.accent
        default: return DS.dim2
        }
    }
}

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

/// 提问卡（AskUserQuestion）：对话内选择卡，不占审批托盘。
/// 单题单选点选即提交；多题或多选点「提交」；作答结果原地回显。
struct AskCardView: View {
    let state: AppState
    let item: TimelineItem

    private var qid: String { item.payload["request_id"].text }
    private var questions: [AskQuestion] { item.askQuestions }
    private var answers: [AskAnswerLine] { item.askAnswerLines }
    private var status: String { item.askStatus }
    private var pending: Bool { state.isAskPending(qid) && !state.isAskSubmitted(qid) }
    private var submitting: Bool { state.isAskSubmitting(qid) }
    private var singleChoice: Bool { questions.count == 1 && !(questions.first?.multi ?? false) }

    private var statusLabel: String {
        if submitting { return "提交中…" }
        if state.isAskSubmitted(qid) { return "已提交" }
        if !status.isEmpty {
            return ["answered": "已作答", "timeout": "超时·按首选项继续", "interrupted": "已中断",
                    "error": "提问失败"][status] ?? status
        }
        return pending ? "\(questions.count) 个问题" : "已结束"
    }

    private var statusColor: Color {
        if status == "answered" { return DS.ok }
        if ["timeout", "interrupted", "error"].contains(status) { return DS.warn }
        return pending ? DS.accent : DS.dim2
    }

    private var noteText: String {
        if submitting { return "已提交，等待 Agent 继续…" }
        if state.isAskSubmitted(qid) { return "已提交，等待 Agent 继续…" }
        if !status.isEmpty { return item.askNote }
        if !pending { return "该提问已结束" }
        let missing = state.askMissing(qid, payload: item.payload)
        if !missing.isEmpty { return "请作答第 " + missing.map(String.init).joined(separator: "、") + " 题" }
        return singleChoice ? "选中即提交，也可以填「其他」" : "答案会直接回传给 Agent 继续执行"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "hand.raised.fill")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(statusColor)
                    .frame(width: 20, height: 20)
                    .background(statusColor.opacity(0.10), in: RoundedRectangle(cornerRadius: DS.rSM))
                    .overlay(RoundedRectangle(cornerRadius: DS.rSM)
                        .stroke(statusColor.opacity(0.42), lineWidth: 1))
                Text("需要你拍板")
                    .font(DS.mono(12, .semibold)).foregroundStyle(DS.fg)
                Spacer(minLength: 6)
                Badge(text: statusLabel, color: statusColor)
            }
            ForEach(Array(questions.enumerated()), id: \.offset) { qi, q in
                questionBlock(qi, q)
            }
            if !answers.isEmpty {
                resultBlock
            } else if !status.isEmpty && !pending {
                Text(statusLabel + (item.askNote.isEmpty ? "" : "：" + item.askNote))
                    .font(DS.mono(10.5)).foregroundStyle(DS.dim)
                    .fixedSize(horizontal: false, vertical: true)
            }
            foot
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(pending ? DS.accent.opacity(0.55) : DS.line, lineWidth: 1))
        .padding(.vertical, 3)
    }

    private func questionBlock(_ qi: Int, _ q: AskQuestion) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top, spacing: 6) {
                Text("\(qi + 1)")
                    .font(DS.mono(10, .bold)).foregroundStyle(DS.accent2)
                    .frame(width: 16, height: 16)
                    .background(DS.accent2.opacity(0.12), in: Circle())
                Text(q.question)
                    .font(.system(size: 12.5, weight: .medium)).foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
                if q.multi {
                    Text("可多选").font(DS.mono(9)).foregroundStyle(DS.dim2)
                        .padding(.horizontal, 5).padding(.vertical, 1)
                        .overlay(Capsule().stroke(DS.line, lineWidth: 1))
                }
            }
            ForEach(Array(q.options.enumerated()), id: \.offset) { oi, opt in
                optionButton(qi, q, oi, opt)
            }
            TextField("其他（可选，填了就按自定义答案提交）",
                      text: Binding(
                        get: { state.askOtherText(qid, qi) },
                        set: { state.askSetOther(qid, index: qi, text: $0, count: questions.count) }
                      ))
                .textFieldStyle(.plain)
                .font(.system(size: 11.5))
                .padding(.horizontal, 9).padding(.vertical, 6)
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6))
                .overlay(RoundedRectangle(cornerRadius: 6).stroke(DS.line, lineWidth: 1))
                .disabled(!pending)
                .onSubmit { Task { await state.askSubmit(qid, payload: item.payload) } }
        }
    }

    private func optionButton(_ qi: Int, _ q: AskQuestion, _ oi: Int, _ opt: AskOption) -> some View {
        let picked = state.askPicked(qid, qi, opt.label)
        return Button {
            guard pending else { return }
            state.askToggle(qid, index: qi, label: opt.label, multi: q.multi, count: questions.count)
            if singleChoice {
                Task { await state.askSubmit(qid, payload: item.payload) }
            }
        } label: {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: picked ? "largecircle.fill.circle" : (q.multi ? "square" : "circle"))
                    .font(.system(size: 11))
                    .foregroundStyle(picked ? DS.accent : DS.dim2)
                    .padding(.top, 1)
                VStack(alignment: .leading, spacing: 2) {
                    Text(opt.label)
                        .font(.system(size: 12, weight: picked ? .semibold : .regular))
                        .foregroundStyle(DS.fg)
                    if !opt.description.isEmpty {
                        Text(opt.description)
                            .font(DS.mono(10.5)).foregroundStyle(DS.dim)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 10).padding(.vertical, 7)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(picked ? DS.accent.opacity(0.12) : DS.panel2,
                        in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 7, style: .continuous)
                .stroke(picked ? DS.accent.opacity(0.55) : DS.line, lineWidth: 1))
            .contentShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(!pending)
        .opacity(pending ? 1 : 0.75)
    }

    private var resultBlock: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(statusLabel).font(.system(size: 10, weight: .bold)).foregroundStyle(statusColor)
            ForEach(Array(answers.enumerated()), id: \.offset) { _, a in
                HStack(alignment: .top, spacing: 6) {
                    Text(a.question).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                        .fixedSize(horizontal: false, vertical: true)
                    Text("→").font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                    Text(a.text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(9)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 7))
    }

    private var foot: some View {
        HStack(spacing: 10) {
            if pending {
                Button(submitting ? "提交中…" : "提交选择") {
                    Task { await state.askSubmit(qid, payload: item.payload) }
                }
                .buttonStyle(.webOK)
                .controlSize(.small)
                .disabled(submitting || state.askAnswers(qid, payload: item.payload) == nil)
            }
            Text(noteText)
                .font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }
}

/// 附图放大面板：应用内查看，不跳系统浏览器；× / Esc 关闭
private struct ImageViewerSheet: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Text(state.ui.viewerName.isEmpty ? "附图" : state.ui.viewerName)
                    .font(DS.mono(11, .semibold))
                    .foregroundStyle(DS.dim)
                    .lineLimit(1)
                Spacer(minLength: 8)
                Button { state.ui.viewerOpen = false } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.system(size: 17))
                        .foregroundStyle(DS.dim)
                }
                .buttonStyle(.plain)
                .keyboardShortcut(.cancelAction)
                .help("关闭（Esc）")
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            ZStack {
                Color.black
                content
            }
            .frame(minWidth: 480, minHeight: 320)
        }
        .frame(minWidth: 560, idealWidth: 960, minHeight: 400, idealHeight: 680)
        .background(DS.bg)
    }

    @ViewBuilder
    private var content: some View {
        if state.ui.viewerPath.hasPrefix("data:") {
            if let img = decodePayload {
                Image(nsImage: img).resizable().scaledToFit()
            } else {
                Text("图片解不开").font(.system(size: 12)).foregroundStyle(DS.dim)
            }
        } else if let url = URL(string: state.ui.viewerPath, relativeTo: state.backend.base) {
            AsyncImage(url: url) { phase in
                if let image = phase.image {
                    image.resizable().scaledToFit()
                } else if phase.error != nil {
                    Text("原图加载失败").font(.system(size: 12)).foregroundStyle(DS.dim)
                } else {
                    ProgressView().controlSize(.regular)
                }
            }
        } else {
            Text("图片地址无效").font(.system(size: 12)).foregroundStyle(DS.dim)
        }
    }

    private var decodePayload: NSImage? {
        let raw = state.ui.viewerPath
        guard let comma = raw.firstIndex(of: ","),
              let data = Data(base64Encoded: String(raw[raw.index(after: comma)...]),
                              options: .ignoreUnknownCharacters) else { return nil }
        return NSImage(data: data)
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

// MARK: - 监控（会话 / 后台进程 / SubAgent / 团队，3s 轮询）

struct MonitorPane: View {
    let state: AppState

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapM) {
                section("会话 · \(state.live.count) 在册") {
                    if state.live.isEmpty { empty("无在册会话") }
                    ForEach(state.live) { s in sessionRow(s) }
                }
                section("后台进程" + (state.selectedID == nil ? "" : " · 当前会话")) {
                    let bash = state.ui.monitorTasks.filter { $0["kind"].text != "subagent" }
                    if bash.isEmpty {
                        empty(state.selectedID == nil ? "进入会话后展示其后台进程" : "无后台进程")
                    }
                    ForEach(Array(bash.enumerated()), id: \.offset) { _, t in procRow(t) }
                }
                section("SubAgent 任务" + (state.selectedID == nil ? "" : " · 当前会话")) {
                    let agents = state.ui.monitorTasks.filter { $0["kind"].text == "subagent" }
                    if agents.isEmpty {
                        empty(state.selectedID == nil ? "进入会话后展示其 SubAgent 任务" : "无 SubAgent 任务")
                    }
                    ForEach(Array(agents.enumerated()), id: \.offset) { _, t in agentRow(t) }
                }
                if !state.ui.monitorTeams.isEmpty {
                    section("团队 · \(state.ui.monitorTeams.count)") {
                        ForEach(Array(state.ui.monitorTeams.enumerated()), id: \.offset) { _, t in teamRow(t) }
                    }
                }
                if !state.ui.monitorNote.isEmpty {
                    Text("加载失败：\(state.ui.monitorNote)")
                        .font(.system(size: 11)).foregroundStyle(DS.err)
                }
            }
            .padding(DS.gapL)
        }
        .background(DS.bg)
        .task(id: state.selectedID) {
            await state.refreshMonitor()
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if Task.isCancelled { break }
                await state.refreshMonitor()
            }
        }
    }

    private func section<C: View>(_ label: String, @ViewBuilder _ content: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            SectionLabel(text: label)
            VStack(alignment: .leading, spacing: 6) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
                    .stroke(DS.line, lineWidth: 1))
        }
    }

    private func empty(_ text: String) -> some View {
        Text(text).font(.system(size: 11)).foregroundStyle(DS.faint)
    }

    private func sessionRow(_ s: SessionInfo) -> some View {
        let running = s.state == "RUNNING" || s.state == "AWAITING_APPROVAL"
        let current = s.id == state.selectedID
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                Circle().fill(DS.stateColor(s.state)).frame(width: 6, height: 6)
                Text(s.title).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Badge(text: s.state, color: running ? DS.warn : DS.ok)
                Spacer(minLength: 4)
                Button(current ? "当前" : "查看") {
                    if !current { state.select(s.id); state.ui.tab = 0 }
                }
                .buttonStyle(.webMini).disabled(current)
                if running {
                    Button("中断") { Task { await state.interruptSession(s.id) } }
                        .buttonStyle(.webMini)
                        .foregroundStyle(DS.err)
                }
            }
            Text("轮 \(s.rounds) · \(s.currency == "USD" ? "$" : "¥")\(String(format: "%.4f", s.cost))"
                 + (s.pending > 0 ? " · 待审批 \(s.pending)" : "")
                 + (s.queued > 0 ? " · 排队 \(s.queued)" : ""))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }

    private func procRow(_ t: J) -> some View {
        let running = t["status"].text == "running"
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                if running { ProgressView().controlSize(.mini).frame(width: 12, height: 12) }
                Text(t["command"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
                Text(t["status"].text + (t["exit_code"].int.map { " · exit \($0)" } ?? ""))
                    .font(DS.mono(10)).foregroundStyle(running ? DS.warn : DS.dim2)
            }
            Text("已运行 \(Int(t["elapsed_ms"].doubleOr(0) / 1000))s"
                 + (t["lost"].boolOr() ? " · 进程句柄丢失" : ""))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }

    private func agentRow(_ t: J) -> some View {
        let active = ["queued", "running"].contains(t["status"].text)
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                if active { ProgressView().controlSize(.mini).frame(width: 12, height: 12) }
                Text(t["description"].text.isEmpty ? "SubAgent 任务" : t["description"].text)
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
                Text(TimelineItem.subLabel(t["status"].text))
                    .font(DS.mono(10)).foregroundStyle(active ? DS.warn : DS.dim2)
            }
            Text("\(t["task_id"].text) · \(t["type"].text)"
                 + " · 轮 \(t["round"].intOr(0))/\(t["max_rounds"].intOr(30))"
                 + " · 工具 \(t["completed_tools"].intOr(0))"
                 + (t["failed_tools"].intOr(0) > 0 ? "/\(t["failed_tools"].intOr(0)) 失败" : "")
                 + " · Token \(t["prompt_tokens"].intOr(0) + t["completion_tokens"].intOr(0))"
                 + " · \(String(format: "%.1f", t["elapsed_ms"].doubleOr(0) / 1000))s"
                 + (t["current_tool"].text.isEmpty ? "" : " · 当前 \(t["current_tool"].text)"))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
            let note = t["error"].text.isEmpty ? (t["conclusion"].text.isEmpty ? t["activity"].text : t["conclusion"].text) : t["error"].text
            if !note.isEmpty {
                Text(note).font(DS.mono(10)).foregroundStyle(DS.sub)
                    .lineLimit(2).truncationMode(.tail)
            }
        }
        .padding(.vertical, 2)
    }

    private func teamRow(_ t: J) -> some View {
        let alive = !t["terminated"].boolOr()
        return HStack(spacing: 6) {
            Text(t["name"].text.isEmpty ? t["team_id"].text : t["name"].text)
                .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
            Badge(text: alive ? "运行中" : "已终止", color: alive ? DS.ok : DS.dim2)
            Spacer(minLength: 4)
            Text("lead \(t["lead"].text.isEmpty ? "?" : t["lead"].text) · 成员 \(t["members"].array.count)")
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }
}

// MARK: - 诊断（用量 / auto 路由 / 索引 / 百科 / LSP）

/// 对应 Web 设置面板里的新入口：跨会话用量、auto 路由透明化、embedding 索引状态与重建、百科新鲜度、LSP 生效服务。
struct DiagnosticsPane: View {
    let state: AppState

    private var usage: J { state.ui.diagUsage }
    private var totals: J { usage["totals"] }
    private var idx: J { state.ui.diagIndex }
    private var wiki: J { state.ui.diagWiki }
    private var lsp: J { state.ui.diagLsp }
    private var auto: J { state.ui.diagAuto }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "stethoscope", color: DS.accent2, size: 20)
                Text("用量 · 路由 · 索引 · 百科 · LSP")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
                Spacer()
                if state.ui.diagRebuilding { ProgressView().controlSize(.mini) }
                Button {
                    Task { await state.loadDiagnostics() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.webGhost)
                .disabled(state.ui.diagLoading)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: DS.gapM) {
                    usageSection
                    autoSection
                    indexSection
                    wikiSection
                    lspSection
                    if !state.ui.diagNote.isEmpty {
                        Text(state.ui.diagNote).font(.system(size: 11)).foregroundStyle(DS.err)
                    }
                }
                .padding(DS.gapL)
            }
            .background(DS.bg)
        }
        .task(id: state.selectedID) { await state.loadDiagnostics() }
    }

    private func section<C: View>(_ label: String, @ViewBuilder _ content: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            SectionLabel(text: label)
            VStack(alignment: .leading, spacing: 6) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
                    .stroke(DS.line, lineWidth: 1))
        }
    }

    private func empty(_ text: String) -> some View {
        Text(text).font(.system(size: 11)).foregroundStyle(DS.faint)
    }

    private var usageSection: some View {
        section("用量 · 近 \(usage["days"].int ?? 30) 天"
                + (totals.exists ? " · \(totals["sessions"].intOr(0)) 个会话" : "")) {
            if !totals.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无用量数据")
            } else {
                usageRow("轮次 / 对话", "\(totals["rounds"].intOr(0)) 轮 · \(totals["turns"].intOr(0)) 次提交")
                usageRow("输入 / 输出", fmtM(totals["prompt_tokens"].intOr(0)) + " / " + fmtM(totals["completion_tokens"].intOr(0))
                    + (totals["in_out_ratio"].double.map { " · 比 \(ratioText($0)):1" } ?? ""))
                usageRow("缓存命中", pctText(totals["cache_hit_rate"].double))
                usageRow("金额", "¥" + String(format: "%.4f", totals["cost"].doubleOr(0))
                    + "（各会话累计值之和"
                    + (totals["fx_usd_cny"].double.map { "，USD 按 \(ratioText($0)) 折算" } ?? "")
                    + "）")
                if totals["cost_unconverted"].doubleOr(0) > 0 {
                    usageRow("未折算金额", String(format: "%.4f", totals["cost_unconverted"].doubleOr(0))
                        + "（缺分币种明细，未计入上方总额）")
                }
                usageRow("工具调用 / 结果字符", "\(totals["tool_calls"].intOr(0)) 次 · \(fmtM(totals["tool_result_chars"].intOr(0))) 字符")
                let basis = totals["cost_basis"].text
                if !basis.isEmpty {
                    Text(basis).font(.system(size: 10)).foregroundStyle(DS.faint)
                }

                let tools = usage["top_tools"].array
                if !tools.isEmpty {
                    usageSubhead("工具用量 TOP")
                    ForEach(Array(tools.enumerated()), id: \.offset) { _, x in
                        usageRow(x["name"].text, "\(x["calls"].intOr(0)) 次")
                    }
                }
                let reads = usage["top_read_files"].array
                if !reads.isEmpty {
                    usageSubhead("重复读取 TOP（读得越多越值得做摘要/台账）")
                    ForEach(Array(reads.enumerated()), id: \.offset) { _, x in
                        usageRow(x["path"].text, "\(x["reads"].intOr(0)) 次", truncateMiddle: true)
                    }
                }
                let sessions = usage["sessions"].array
                if !sessions.isEmpty {
                    usageSubhead("会话明细（按金额降序）")
                    ForEach(Array(sessions.enumerated()), id: \.offset) { _, s in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(spacing: 8) {
                                Text(s["id"].text).font(DS.mono(10, .semibold)).foregroundStyle(DS.sub)
                                    .lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 4)
                                Text("¥" + String(format: "%.4f", s["cost"].doubleOr(0)))
                                    .font(DS.mono(10, .semibold)).foregroundStyle(DS.fg)
                            }
                            Text(sessionBits(s)).font(DS.mono(9)).foregroundStyle(DS.faint)
                                .lineLimit(2).truncationMode(.tail)
                            if !s["last_active"].text.isEmpty {
                                Text(s["last_active"].text).font(DS.mono(9)).foregroundStyle(DS.faint)
                                    .lineLimit(1)
                            }
                        }
                    }
                }
            }
        }
    }

    private func usageRow(_ label: String, _ value: String, truncateMiddle: Bool = false) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(label).font(DS.mono(10)).foregroundStyle(DS.dim)
                .lineLimit(1).truncationMode(.middle)
            Spacer(minLength: 8)
            Text(value).font(DS.mono(10, .semibold)).foregroundStyle(DS.fg)
                .lineLimit(1).truncationMode(truncateMiddle ? .middle : .tail)
        }
    }

    private func usageSubhead(_ text: String) -> some View {
        Text(text).font(DS.mono(10, .semibold)).foregroundStyle(DS.dim)
            .padding(.top, 2)
    }

    private func sessionBits(_ s: J) -> String {
        var bits = [
            "\(s["rounds"].intOr(0)) 轮", "\(s["turns"].intOr(0)) 提交",
            "in " + fmtM(s["prompt_tokens"].intOr(0)), "out " + fmtM(s["completion_tokens"].intOr(0))
        ]
        if let hit = s["cache_hit_rate"].double { bits.append("缓存 " + pctText(hit)) }
        bits.append("\(s["tool_calls"].intOr(0)) 工具")
        bits.append("\(s["compressions"].intOr(0)) 压缩")
        if s["subagents"].intOr(0) > 0 { bits.append("\(s["subagents"].intOr(0)) 子代理") }
        return bits.joined(separator: " · ")
    }

    private var autoSection: some View {
        section("模型路由 auto" + (state.selectedID == nil ? " · 进入会话看实际选择" : " · 当前会话")) {
            if !auto.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无路由信息")
            } else {
                Text("强模型 \(auto["strong"].text.isEmpty ? "-" : auto["strong"].text)"
                     + " · 默认 \(auto["default"].text.isEmpty ? "-" : auto["default"].text)")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                ForEach(Array(routeRows.enumerated()), id: \.offset) { _, r in
                    HStack(spacing: 6) {
                        Text(r.0).font(DS.mono(10)).foregroundStyle(DS.dim)
                            .frame(width: 44, alignment: .leading)
                        Text(r.1).font(DS.mono(10, .semibold)).foregroundStyle(DS.accent2)
                        Text(r.2).font(DS.mono(10)).foregroundStyle(DS.dim2)
                            .lineLimit(1).truncationMode(.tail)
                    }
                }
                let note = auto["note"].text
                if !note.isEmpty {
                    Text(note).font(.system(size: 10)).foregroundStyle(DS.faint)
                }
            }
        }
    }

    /// 工作/计划/轻量三档的实际选择（后端按当前会话实测成本算出，无会话时为空）
    private var routeRows: [(String, String, String)] {
        [("工作", "work"), ("计划", "plan"), ("轻量", "light")].compactMap { label, key in
            let d = auto[key]
            guard d["model"].exists else { return nil }
            return (label, d["model"].text, d["reason"].text)
        }
    }

    private var indexSection: some View {
        section("向量索引 / 语义检索") {
            if !idx.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无索引状态")
            } else {
                Text((idx["enabled"].boolOr(true) ? "启用" : "关闭")
                     + " · embedder \(idx["embedder"].text.isEmpty ? "未建" : idx["embedder"].text)"
                     + " · \(idx["files"].intOr(0)) 文件 / \(idx["chunks"].intOr(0)) chunks")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                if !idx["built_at"].text.isEmpty {
                    Text("构建 \(idx["built_at"].text)").font(DS.mono(10)).foregroundStyle(DS.dim2)
                }
                if !idx["note"].text.isEmpty {
                    Text(idx["note"].text).font(.system(size: 10)).foregroundStyle(DS.warn)
                }
                HStack(spacing: 8) {
                    Button(state.ui.diagRebuilding ? "重建中…" : "重建索引") {
                        Task { await state.rebuildIndex() }
                    }
                    .buttonStyle(.webGhost).controlSize(.small)
                    .disabled(state.ui.diagRebuilding)
                    if !idx["dir"].text.isEmpty {
                        Text(idx["dir"].text).font(DS.mono(9)).foregroundStyle(DS.faint)
                            .lineLimit(1).truncationMode(.middle)
                    }
                }
            }
        }
    }

    private var wikiSection: some View {
        section("代码库百科") {
            if !wiki.exists {
                empty(state.ui.diagLoading ? "读取中…" : "尚未读取百科状态")
            } else if wiki["exists"].boolOr() {
                Text("\(fmtBytes(wiki["bytes"].intOr(0))) · 更新于 \(wiki["modified_at"].text)")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                if wiki["plan_exists"].boolOr() {
                    Badge(text: "wiki-plan 已配置", color: DS.ok)
                }
                if !wiki["hint"].text.isEmpty {
                    Text(wiki["hint"].text).font(.system(size: 10)).foregroundStyle(DS.dim2)
                }
            } else {
                Text(wiki["hint"].text.isEmpty ? "尚未生成" : wiki["hint"].text)
                    .font(.system(size: 10)).foregroundStyle(DS.dim2)
            }
        }
    }

    private var lspSection: some View {
        section("LSP 生效服务" + (lsp["servers"].array.isEmpty ? "" : " · \(lsp["servers"].array.count)")) {
            if !lsp.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无 LSP 状态")
            } else if lsp["servers"].array.isEmpty {
                empty(lsp["hint"].text.isEmpty ? "未配置且 PATH 未发现语言服务" : lsp["hint"].text)
            } else {
                ForEach(Array(lsp["servers"].array.enumerated()), id: \.offset) { _, sv in
                    HStack(spacing: 6) {
                        Circle().fill(sv["running"].boolOr() ? DS.ok : DS.dim2).frame(width: 6, height: 6)
                        Text(sv["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                        Text(sv["extensions"].array.map { $0.text }.joined(separator: ","))
                            .font(DS.mono(10)).foregroundStyle(DS.dim2)
                            .lineLimit(1).truncationMode(.tail)
                        Spacer(minLength: 4)
                        Badge(text: sv["source"].text == "detected" ? "PATH 发现" : "配置", color: DS.sub)
                    }
                }
            }
        }
    }

    /// 与 Web 用量面板同口径：token/字符一律按百万两位小数展示
    private func fmtM(_ n: Int) -> String {
        String(format: "%.2fM", Double(n) / 1_000_000)
    }

    private func pctText(_ hit: Double?) -> String {
        guard let hit else { return "-" }
        return String(format: "%.1f%%", hit * 100)
    }

    private func ratioText(_ v: Double) -> String {
        String(format: "%g", v)
    }

    private func fmtBytes(_ n: Int) -> String {
        if n >= 1_048_576 { return String(format: "%.1f MB", Double(n) / 1_048_576) }
        if n >= 1024 { return String(format: "%.1f KB", Double(n) / 1024) }
        return "\(n) B"
    }
}

// MARK: - 文件

/// 渲染/源码互斥按钮：选中态实心胶囊，未选中描边，二者只能亮一个
private func previewModeBtn(_ title: String, on: Bool, _ act: @escaping () -> Void) -> some View {
    Button(action: act) {
        Text(title)
            .font(.system(size: 10, weight: on ? .semibold : .regular))
            .foregroundStyle(on ? DS.bg : DS.sub)
            .padding(.horizontal, 7).padding(.vertical, 2)
            .background(on ? DS.accent2 : Color.clear, in: Capsule())
            .overlay(Capsule().stroke(on ? DS.accent2 : DS.line, lineWidth: 1))
            .contentShape(Capsule())
    }
    .buttonStyle(.plain)
    .help(on ? "当前展示方式：\(title)（与另一种互斥）" : "切换到\(title)展示")
}

struct FilesPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                Image(systemName: "folder.badge.magnifyingglass").foregroundStyle(DS.faint)
                TextField("相对工作区路径，留空为根", text: state.binding(\.ui.filePath))
                    .textFieldStyle(.roundedBorder)
                    .font(.system(size: 12, design: .monospaced))
                TextField("搜文件名 / 内容…", text: state.binding(\.ui.fileQuery))
                    .textFieldStyle(.roundedBorder)
                    .font(.system(size: 12, design: .monospaced))
                    .frame(maxWidth: 180)
                    .onSubmit { Task { await state.searchFiles(state.ui.fileQuery) } }
                if !state.ui.fileResults.isEmpty {
                    Button("清除搜索") { state.ui.fileResults = [] }
                        .buttonStyle(.webGhost).controlSize(.small)
                }
                Button {
                    Task { await state.loadTree(path: state.ui.filePath) }
                } label: {
                    Label("加载", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.webGhost)
                Button {
                    Task { await state.loadTree(path: state.ui.filePath, refresh: true) }
                } label: {
                    Label("重建索引", systemImage: "arrow.triangle.2.circlepath")
                }
                .buttonStyle(.webGhost)
            }
            .controlSize(.regular)
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    Image(systemName: "folder").font(.system(size: 10)).foregroundStyle(DS.faint)
                    Text(state.ui.treeCollapsed ? "目录树已收起" : "目录树")
                        .font(.system(size: 11)).foregroundStyle(DS.sub)
                    Spacer()
                    Button {
                        state.ui.treeCollapsed.toggle()
                    } label: {
                        Image(systemName: state.ui.treeCollapsed ? "chevron.down" : "xmark")
                            .font(.system(size: 9, weight: .bold))
                            .frame(width: 18, height: 16).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).foregroundStyle(DS.dim2)
                    .help(state.ui.treeCollapsed ? "展开目录树" : "收起目录树")
                }
                .padding(.horizontal, DS.gapS).padding(.vertical, 4)
                .background(DS.panel2)
                if !state.ui.treeCollapsed {
                    ScrollViewReader { proxy in
                        ScrollView {
                            VStack(alignment: .leading, spacing: 1) {
                                ForEach(treeRows, id: \.path) { row in
                                    let active = row.path == state.ui.previewPath
                                    Button {
                                        Task { await open(row) }
                                    } label: {
                                        HStack(spacing: 5) {
                                            Image(systemName: row.isDir ? "folder.fill" : "doc")
                                                .font(.system(size: 10))
                                                .foregroundStyle(row.isDir
                                                    ? DS.accent.opacity(0.75) : (active ? DS.accent : DS.faint))
                                            Text(row.display)
                                                .font(.system(size: 11, design: .monospaced))
                                                .foregroundStyle(active ? DS.fg : DS.sub)
                                            Spacer(minLength: 0)
                                        }
                                        .padding(.horizontal, 6).padding(.vertical, 3)
                                        .background(active ? DS.accent.opacity(0.14) : Color.clear,
                                                    in: RoundedRectangle(cornerRadius: 4))
                                        .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)
                                    .id(row.path)
                                }
                            }
                            .padding(DS.gapS)
                        }
                        .onChange(of: state.ui.treeScrollTick) { _, _ in scrollTree(proxy) }
                        .frame(height: 230)
                        .background(DS.bg)
                    }
                    Rectangle().fill(DS.line).frame(height: 1)
                }
                VStack(spacing: 0) {
                    HStack(spacing: DS.gapS) {
                        Image(systemName: "doc.text").font(.system(size: 10)).foregroundStyle(DS.faint)
                        Text(state.ui.previewPath.isEmpty ? "未选择文件" : state.ui.previewPath)
                            .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                            .lineLimit(1).truncationMode(.middle)
                        if !state.ui.previewPath.isEmpty {
                            previewModeBtn("渲染", on: state.ui.mdRender) { state.ui.mdRender = true }
                            previewModeBtn("源码", on: !state.ui.mdRender) { state.ui.mdRender = false }
                        }
                        Spacer()
                        if !state.ui.previewPath.isEmpty {
                            Button {
                                Task {
                                    await state.diffFileSmart(path: state.ui.previewPath)
                                }
                            } label: {
                                Label("与 HEAD 对比", systemImage: "plusminus")
                                    .lineLimit(1).fixedSize()
                            }
                            .buttonStyle(.webToolbar)
                            Button {
                                let ws = state.snapshot?["workspace"].text ?? ""
                                if !ws.isEmpty {
                                    NSWorkspace.shared.activateFileViewerSelecting(
                                        [URL(fileURLWithPath: ws + "/" + state.ui.previewPath)])
                                }
                            } label: {
                                Label("在 Finder 中显示", systemImage: "folder")
                                    .lineLimit(1).fixedSize()
                            }
                            .buttonStyle(.webToolbar)
                            Button {
                                PreviewWindowManager.shared.open(state: state)
                            } label: {
                                Image(systemName: "arrow.up.left.and.arrow.down.right").font(.system(size: 9))
                                    .frame(width: 12)
                            }
                            .buttonStyle(.webToolbar)
                            .help("在新窗口打开预览（可拖动、可缩放）")
                            Button {
                                state.closePreview()
                            } label: {
                                Image(systemName: "xmark").font(.system(size: 8, weight: .bold))
                                    .frame(width: 12)
                            }
                            .buttonStyle(.webToolbar)
                            .help("关闭预览")
                        }
                    }
                    .padding(.horizontal, DS.gapS).padding(.vertical, 5)
                    .background(DS.panel)
                    Rectangle().fill(DS.line).frame(height: 1)
                    if !state.ui.previewNote.isEmpty && state.ui.previewData != nil {
                        HStack(spacing: 6) {
                            Image(systemName: "info.circle").font(.system(size: 10))
                            Text(state.ui.previewNote).font(.system(size: 11)).lineLimit(2)
                            Spacer(minLength: 0)
                        }
                        .foregroundStyle(DS.warn)
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .background(DS.warn.opacity(0.08))
                    }
                    FilePreview(path: state.ui.previewPath, data: state.ui.previewData,
                                note: state.ui.previewNote, mdRender: state.ui.mdRender)
                }
                .frame(maxHeight: .infinity)
            }
        }
        .task(id: state.selectedID) {
            // 有待定位的预览文件时交给 locatePreviewFile 决定加载哪个目录，避免并发抢 tree
            if state.tree == nil && (state.ui.previewPath.isEmpty || state.ui.previewOpenSeq == 0) {
                await state.loadTree(path: "")
            }
        }
        .task(id: state.ui.previewOpenSeq) {
            await locatePreviewFile()
        }
    }

    /// 预览文件变化时让目录树跟过去：不在当前列表就切到父目录，再滚动并高亮该行
    private func locatePreviewFile() async {
        guard state.ui.previewOpenSeq > 0 else { return }
        let path = state.ui.previewPath
        guard state.selectedID != nil, !path.isEmpty else { return }
        if !treeRows.contains(where: { $0.path == path }) {
            if !state.ui.fileResults.isEmpty { state.ui.fileResults = [] }
            await state.loadTree(path: (path as NSString).deletingLastPathComponent)
            guard state.ui.previewPath == path else { return }
            state.ui.treeCollapsed = false
            try? await Task.sleep(nanoseconds: 80_000_000)
            guard state.ui.previewPath == path else { return }
        }
        state.ui.treeScrollPath = path
        state.ui.treeScrollTick += 1
    }

    private func scrollTree(_ proxy: ScrollViewProxy) {
        let path = state.ui.treeScrollPath
        guard !path.isEmpty else { return }
        proxy.scrollTo(path, anchor: .center)
        // 行尚未完成布局时同步滚动可能落空，双击补两次
        for delay in [0.12, 0.35] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                withAnimation(.easeOut(duration: 0.14)) { proxy.scrollTo(path, anchor: .center) }
            }
        }
    }

    /// 大窗预览：独立 NSWindow 承载，渲染/源码互斥，右上角关闭
    struct BigFilePreview: View {
        let state: AppState
        let onClose: () -> Void

        var body: some View {
            VStack(spacing: 0) {
                HStack(spacing: DS.gapS) {
                    Image(systemName: "doc.text").font(.system(size: 11)).foregroundStyle(DS.faint)
                    Text(state.ui.previewPath)
                        .font(.system(size: 12, design: .monospaced)).foregroundStyle(DS.fg)
                        .lineLimit(1).truncationMode(.middle)
                    previewModeBtn("渲染", on: state.ui.mdRender) { state.ui.mdRender = true }
                    previewModeBtn("源码", on: !state.ui.mdRender) { state.ui.mdRender = false }
                    Spacer()
                    Button {
                        onClose()
                    } label: {
                        Label("关闭", systemImage: "xmark.circle")
                    }
                    .buttonStyle(.webToolbar)
                }
                .padding(.horizontal, DS.gapL).padding(.vertical, 6)
                .background(DS.panel)
                Rectangle().fill(DS.line).frame(height: 1)
                if !state.ui.previewNote.isEmpty && state.ui.previewData != nil {
                    HStack(spacing: 6) {
                        Image(systemName: "info.circle").font(.system(size: 10))
                        Text(state.ui.previewNote).font(.system(size: 11)).lineLimit(2)
                        Spacer(minLength: 0)
                    }
                    .foregroundStyle(DS.warn)
                    .padding(.horizontal, 10).padding(.vertical, 5)
                    .background(DS.warn.opacity(0.08))
                }
                FilePreview(path: state.ui.previewPath, data: state.ui.previewData,
                            note: state.ui.previewNote, mdRender: state.ui.mdRender)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .preferredColorScheme(.dark)
        }
    }

    private struct TRow { let path: String; let display: String; let isDir: Bool }

    private var treeRows: [TRow] {
        if !state.ui.fileResults.isEmpty {
            return state.ui.fileResults.map {
                let dir = $0["dir"].boolOr()
                let p = $0["path"].text
                return TRow(path: p, display: dir ? p + "/" : p + "  \($0["size"].intOr())B", isDir: dir)
            }
        }
        guard let tree = state.tree else { return [] }
        var out: [TRow] = []
        func walk(_ node: J, _ depth: Int, _ parent: String) {
            let name = node["name"].text
            let kind = node["type"].text.isEmpty ? (node["dir"].boolOr() ? "dir" : "file") : node["type"].text
            // 用后端给的完整相对路径：自行拼名会丢掉已加载目录的前缀，进子目录后点击/定位全错位
            let rel = node["path"].text.isEmpty ? (parent.isEmpty ? name : parent + "/" + name) : node["path"].text
            let pad = String(repeating: "   ", count: depth)
            let suffix = kind == "dir" ? "/" : "  \(node["size"].intOr())B"
            if !name.isEmpty { out.append(TRow(path: rel, display: pad + name + suffix, isDir: kind == "dir")) }
            for c in node["children"].array { walk(c, depth + 1, rel) }
        }
        let root = tree["root"].exists ? tree["root"] : tree
        let kids = root["children"].array.isEmpty ? tree["entries"].array : root["children"].array
        if kids.isEmpty {
            for c in tree.array { walk(c, 0, "") }
        } else {
            for c in kids { walk(c, 0, "") }
        }
        return out
    }

    private func open(_ row: TRow) async {
        guard state.selectedID != nil else { return }
        if row.isDir {
            await state.loadTree(path: row.path)
            return
        }
        await state.openFile(path: row.path)
    }
}

/// 预览大窗：独立 NSWindow，可拖动、可自由缩放，方便与主窗口并排对比。
final class PreviewWindowManager: NSObject, NSWindowDelegate {
    static let shared = PreviewWindowManager()
    private var window: NSWindow?

    func open(state: AppState) {
        if let w = window {
            w.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let host = NSHostingView(rootView: FilesPane.BigFilePreview(state: state,
                                                                   onClose: { [weak self] in self?.close() }))
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1100, height: 760),
                         styleMask: [.titled, .closable, .resizable, .miniaturizable],
                         backing: .buffered, defer: false)
        w.title = "文件预览"
        w.contentView = host
        w.minSize = NSSize(width: 640, height: 420)
        w.isReleasedWhenClosed = false
        w.appearance = NSAppearance(named: .darkAqua)
        w.backgroundColor = NSColor(DS.bg)
        w.delegate = self
        w.setFrameAutosaveName("CodeAgentFilePreview")
        w.center()
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = w
    }

    func close() {
        window?.close()
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}

/// 对比大窗：与文件预览同样独立成窗，可拖动、可自由缩放
final class DiffWindowManager: NSObject, NSWindowDelegate {
    static let shared = DiffWindowManager()
    private var window: NSWindow?

    func open(state: AppState) {
        if let w = window {
            w.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let host = NSHostingView(rootView: ChangesPane.BigDiff(state: state,
                                                               onClose: { [weak self] in self?.close() }))
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1200, height: 800),
                         styleMask: [.titled, .closable, .resizable, .miniaturizable],
                         backing: .buffered, defer: false)
        w.title = "文件对比"
        w.contentView = host
        w.minSize = NSSize(width: 720, height: 460)
        w.isReleasedWhenClosed = false
        w.appearance = NSAppearance(named: .darkAqua)
        w.backgroundColor = NSColor(DS.bg)
        w.delegate = self
        w.setFrameAutosaveName("CodeAgentDiffWindow")
        w.center()
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = w
    }

    func close() {
        window?.close()
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}

// MARK: - 检查点

struct CheckpointsPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "clock.arrow.circlepath", color: DS.accent, size: 20)
                Text("写前快照 · 可回退到任一轮之前")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
                Spacer()
                Text("\(state.checkpoints.count) 个").font(.system(size: 11)).foregroundStyle(DS.faint)
                Button {
                    Task { await state.loadCheckpoints() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.webGhost)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            if state.checkpoints.isEmpty {
                VStack(spacing: DS.gapS) {
                    Image(systemName: "clock").font(.system(size: 28)).foregroundStyle(DS.faint)
                    Text("还没有检查点").foregroundStyle(DS.sub)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(DS.bg)
            } else {
                ScrollView {
                    LazyVStack(spacing: DS.gapS) {
                        ForEach(Array(state.checkpoints.enumerated()), id: \.offset) { _, cp in
                            HStack(alignment: .top, spacing: DS.gapS) {
                                Text("R\(cp["round"].text)")
                                    .font(.system(size: 11, design: .monospaced).weight(.bold))
                                    .foregroundStyle(hex(0x1A1200))
                                    .padding(.horizontal, 6).padding(.vertical, 3)
                                    .background(DS.accent, in: RoundedRectangle(cornerRadius: 5))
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
                                .buttonStyle(.webGhost).controlSize(.small)
                            }
                            .padding(DS.gapM)
                            .background(DS.panel, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous)
                                .stroke(DS.line, lineWidth: 1))
                        }
                    }
                    .padding(DS.gapL)
                }
                .background(DS.bg)
            }
        }
        .task(id: state.selectedID) {
            if state.checkpoints.isEmpty { await state.loadCheckpoints() }
        }
        .safeAreaInset(edge: .bottom) {
            if let title = state.ui.cpDiffPath {
                VStack(spacing: 0) {
                    HStack(spacing: DS.gapS) {
                        IconChip(symbol: "clock.arrow.circlepath", color: DS.tokNumber, size: 18)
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
                    Rectangle().fill(DS.line).frame(height: 1)
                    DiffViewer(before: state.ui.cpDiffBefore ?? "", after: state.ui.cpDiffAfter ?? "",
                               mode: state.ui.diffMode, maxHeight: 300,
                               resetKey: state.ui.cpDiffPath ?? "")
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
        let hist = state.ui.chgScope >= 0 && state.ui.chgScope < state.turnHistory.count
            ? state.turnHistory[state.ui.chgScope] : nil
        let allScope = state.ui.chgScope == -2
        let agg = allScope ? state.allHistoryFiles : []
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "arrow.triangle.branch", color: DS.accent2, size: 20)
                if allScope {
                    Text("全部变更 · 事件快照（\(state.turnHistory.count) 轮）")
                        .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.warn)
                } else if hist == nil {
                    Text(branchText).font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                } else {
                    Text("历史轮次 · \(hist!.time) · \(hist!.rounds) 轮（截至第 \(hist!.endRound) 轮）")
                        .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.warn)
                }
                Picker("", selection: scopeBinding) {
                    Text("本轮 · vs HEAD").tag(-1)
                    if !state.turnHistory.isEmpty {
                        Text("全部变更 · 事件快照").tag(-2)
                    }
                    ForEach(Array(state.turnHistory.enumerated()), id: \.element.id) { i, t in
                        Text("第 \(t.time) 轮 · \(t.files.count) 文件").tag(i)
                    }
                }
                .labelsHidden().frame(width: 170)
                .help("diff 范围：本轮工作区对比、全部历史事件快照，或回放历史轮次的写前→写后")
                Spacer()
                Text(allScope ? "\(agg.count) 个文件（事件快照）"
                     : hist == nil ? "\(state.ui.changes.count) 个文件有改动"
                     : "\(hist!.files.count) 个文件（事件快照）")
                    .font(.system(size: 11)).foregroundStyle(DS.faint).monospacedDigit()
            }
            .padding(.horizontal, DS.gapL).padding(.top, DS.gapS)
            HStack(spacing: DS.gapS) {
                if hist == nil && !state.ui.changes.isEmpty {
                    Button("提交") { commitPrompt() }
                        .buttonStyle(.webOK).controlSize(.small)
                        .help("把当前改动提交到分支")
                }
                if state.snapshot?["isolated"].boolOr() == true {
                    Button("合并 worktree") { Task { await state.mergeWorktree() } }
                        .buttonStyle(.webGhost).controlSize(.small)
                        .help("隔离工作树合并回主工作区（冲突即中止）")
                    Button("丢弃 worktree") { confirmDiscardWorktree() }
                        .buttonStyle(.webNo).controlSize(.small)
                        .help("强制丢弃隔离工作树与分支")
                }
                Spacer()
                Button {
                    Task { await state.loadGitDiff() }
                } label: {
                    if state.ui.changesLoading {
                        ProgressView().controlSize(.small)
                    } else {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                }
                .buttonStyle(.webGhost).controlSize(.small)
            }
            .padding(.horizontal, DS.gapL).padding(.bottom, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            if allScope {
                if agg.isEmpty {
                    VStack(spacing: DS.gapS) {
                        Image(systemName: "doc.text.magnifyingglass").font(.system(size: 28)).foregroundStyle(DS.faint)
                        Text("还没有历史变更快照（轮末 result 后才有）。").font(.callout).foregroundStyle(DS.sub)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(DS.bg)
                } else {
                    VStack(spacing: 0) {
                        ScrollViewReader { proxy in
                            ScrollView {
                                VStack(alignment: .leading, spacing: 1) {
                                    ForEach(Array(agg.enumerated()), id: \.offset) { _, item in
                                        histRow(item.file, selected: state.ui.changePath == item.file.path) {
                                            state.selectAllHistoryChange(item.file, setIndex: item.set)
                                        }
                                        .id(item.file.path)
                                    }
                                }
                                .padding(DS.gapS)
                            }
                            .onAppear { locateSelected(proxy) }
                            .onChange(of: state.ui.changePath) { _, _ in locateSelected(proxy) }
                            .onChange(of: state.ui.chgScrollTick) { _, _ in locateSelected(proxy) }
                            .onChange(of: agg.count) { _, _ in locateSelected(proxy) }
                        }
                        .frame(height: 200)
                        .background(DS.bg)
                        Rectangle().fill(DS.line).frame(height: 1)
                        diffControls
                        DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                                   mode: state.ui.diffMode, onlyChanged: !state.ui.diffScopeAll, maxHeight: 100000,
                                   resetKey: "\(state.ui.chgScope)|\(state.ui.changePath ?? "")")
                            .padding(DS.gapM)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                }
            } else if let hist {
                if hist.files.isEmpty {
                    VStack(spacing: DS.gapS) {
                        Image(systemName: "doc.text.magnifyingglass").font(.system(size: 28)).foregroundStyle(DS.faint)
                        Text("该轮次没有文件变更。").font(.callout).foregroundStyle(DS.sub)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(DS.bg)
                } else {
                    VStack(spacing: 0) {
                        ScrollViewReader { proxy in
                            ScrollView {
                                VStack(alignment: .leading, spacing: 1) {
                                    ForEach(hist.files) { f in
                                        histRow(f, selected: state.ui.changePath == f.path)
                                            .id(f.path)
                                    }
                                }
                                .padding(DS.gapS)
                            }
                            .onAppear { locateSelected(proxy) }
                            .onChange(of: state.ui.changePath) { _, _ in locateSelected(proxy) }
                            .onChange(of: state.ui.chgScrollTick) { _, _ in locateSelected(proxy) }
                            .onChange(of: hist.files.count) { _, _ in locateSelected(proxy) }
                        }
                        .frame(height: 200)
                        .background(DS.bg)
                        Rectangle().fill(DS.line).frame(height: 1)
                        diffControls
                        DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                                   mode: state.ui.diffMode, onlyChanged: !state.ui.diffScopeAll, maxHeight: 100000,
                                   resetKey: "\(state.ui.chgScope)|\(state.ui.changePath ?? "")")
                            .padding(DS.gapM)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                }
            } else if state.ui.changes.isEmpty {
                if let clicked = state.ui.changePath, !clicked.isEmpty,
                   !((state.ui.changeBefore ?? "").isEmpty && (state.ui.changeAfter ?? "").isEmpty) {
                    // 从结果卡点进来的文件已不在未提交列表（已提交/被后续改动覆盖）：
                    // 空列表不能吞掉这次点击，仍按快照展示并给出说明
                    VStack(spacing: 0) {
                        HStack(spacing: 6) {
                            Image(systemName: "info.circle").font(.system(size: 10))
                            Text("工作区无未提交改动，以下为 \(clicked) 的最近快照")
                                .font(.system(size: 11, design: .monospaced)).lineLimit(1)
                                .truncationMode(.middle)
                            Spacer(minLength: 0)
                        }
                        .foregroundStyle(DS.warn)
                        .padding(.horizontal, DS.gapM).padding(.vertical, 6)
                        .background(DS.warn.opacity(0.08))
                        Rectangle().fill(DS.line).frame(height: 1)
                        diffControls
                        DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                                   mode: state.ui.diffMode, onlyChanged: !state.ui.diffScopeAll, maxHeight: 100000,
                                   resetKey: "\(state.ui.chgScope)|\(clicked)")
                            .padding(DS.gapM)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                } else {
                    VStack(spacing: DS.gapS) {
                        Image(systemName: "checkmark.circle").font(.system(size: 28)).foregroundStyle(DS.ok.opacity(0.7))
                        Text(state.ui.changesMeta?["is_repo"].boolOr() == false ? "工作区不是 git 仓库" : "工作区干净，没有未提交改动")
                            .font(.callout).foregroundStyle(DS.sub)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(DS.bg)
                }
            } else {
                VStack(spacing: 0) {
                    ScrollViewReader { proxy in
                        ScrollView {
                            VStack(alignment: .leading, spacing: 1) {
                                ForEach(Array(state.ui.changes.enumerated()), id: \.offset) { _, f in
                                    changeRow(f).id(f["path"].text)
                                }
                            }
                            .padding(DS.gapS)
                        }
                        .onAppear { locateSelected(proxy) }
                        .onChange(of: state.ui.changePath) { _, _ in locateSelected(proxy) }
                        .onChange(of: state.ui.chgScrollTick) { _, _ in locateSelected(proxy) }
                        .onChange(of: state.ui.changes.count) { _, _ in locateSelected(proxy) }
                    }
                    .frame(height: 200)
                    .background(DS.bg)
                    Rectangle().fill(DS.line).frame(height: 1)
                    VStack(spacing: 0) {
                        if let skip = state.ui.changes.first(where: { $0["path"].text == (state.ui.changePath ?? "") })?["skipped"].string,
                           !skip.isEmpty {
                            Label(skip, systemImage: "exclamationmark.triangle")
                                .font(.system(size: 11)).foregroundStyle(DS.warn)
                                .padding(DS.gapS)
                        }
                        diffControls
                        DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                                   mode: state.ui.diffMode, onlyChanged: !state.ui.diffScopeAll, maxHeight: 100000,
                                   resetKey: "\(state.ui.chgScope)|\(state.ui.changePath ?? "")")
                            .padding(DS.gapM)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
        }
        .task(id: state.selectedID) {
            if state.ui.changes.isEmpty { await state.loadGitDiff() }
        }
    }

    /// 只响应用户在范围菜单里的切换；程序化回退（非 git 工作区的 loadGitDiff 把 -1 改成 -2）
    /// 不能在这里再选首行，否则刚点开的文件会被聚合列表第一个文件顶掉
    private var scopeBinding: Binding<Int> {
        Binding(
            get: { state.ui.chgScope },
            set: { v in
                state.ui.chgScope = v
                if v == -2 {
                    if let first = state.allHistoryFiles.first {
                        state.selectAllHistoryChange(first.file, setIndex: first.set)
                    }
                } else if v >= 0, v < state.turnHistory.count,
                          let first = state.turnHistory[v].files.first {
                    state.selectHistoryChange(first)
                }
            }
        )
    }

    /// 选中文件后把列表滚到对应行。切面板/列表异步加载时 changePath 早已变化，
    /// onChange 拿不到这次跃迁，必须由 onAppear 与「列表条数变化」补位。
    private func locateSelected(_ proxy: ScrollViewProxy) {
        guard let p = state.ui.changePath, !p.isEmpty else { return }
        proxy.scrollTo(p, anchor: .center)
        // 行尚未完成布局时同步滚动可能落空，过一轮主线程再补一次
        DispatchQueue.main.async {
            withAnimation(.easeOut(duration: 0.12)) { proxy.scrollTo(p, anchor: .center) }
        }
    }

    /// 历史轮次行：数据来自事件 change 快照，未入库文件也能看写前→写后
    /// diff 展示开关：紧贴差异视图上方（行内/并排 + 全部/仅变更）
    private var diffControls: some View {
        HStack(spacing: DS.gapS) {
            Picker("", selection: state.binding(\.ui.diffMode)) {
                ForEach(DiffMode.allCases) { m in Text(m.rawValue).tag(m) }
            }
            .pickerStyle(.segmented).labelsHidden().frame(width: 96).controlSize(.small)
            .help("diff 展示方式：行内 / 并排")
            Picker("", selection: state.binding(\.ui.diffScopeAll)) {
                Text("全部对比").tag(true)
                Text("仅变更对比").tag(false)
            }
            .pickerStyle(.segmented).labelsHidden().frame(width: 132).controlSize(.small)
            .help("diff 内容范围：全部行或仅 +/- 变更行")
            Spacer()
            Button {
                DiffWindowManager.shared.open(state: state)
            } label: {
                Image(systemName: "arrow.up.left.and.arrow.down.right").font(.system(size: 9))
                    .frame(width: 12)
            }
            .buttonStyle(.webToolbar)
            .help("在新窗口打开对比（可拖动、可缩放）")
        }
        .padding(.horizontal, DS.gapM).padding(.top, DS.gapS)
    }

    /// 对比大窗内容：与文件预览同款独立窗口，顶部保留展示开关，底部铺满 diff
    struct BigDiff: View {
        let state: AppState
        let onClose: () -> Void

        var body: some View {
            VStack(spacing: 0) {
                HStack(spacing: DS.gapS) {
                    Image(systemName: "plusminus").font(.system(size: 11)).foregroundStyle(DS.faint)
                    Text(state.ui.changePath ?? "未选择文件")
                        .font(.system(size: 12, design: .monospaced)).foregroundStyle(DS.fg)
                        .lineLimit(1).truncationMode(.middle)
                    Picker("", selection: state.binding(\.ui.diffMode)) {
                        ForEach(DiffMode.allCases) { m in Text(m.rawValue).tag(m) }
                    }
                    .pickerStyle(.segmented).labelsHidden().frame(width: 96).controlSize(.small)
                    .help("diff 展示方式：行内 / 并排")
                    Picker("", selection: state.binding(\.ui.diffScopeAll)) {
                        Text("全部对比").tag(true)
                        Text("仅变更对比").tag(false)
                    }
                    .pickerStyle(.segmented).labelsHidden().frame(width: 132).controlSize(.small)
                    .help("diff 内容范围：全部行或仅 +/- 变更行")
                    Spacer()
                    Button {
                        onClose()
                    } label: {
                        Label("关闭", systemImage: "xmark.circle")
                    }
                    .buttonStyle(.webToolbar)
                }
                .padding(.horizontal, DS.gapL).padding(.vertical, 6)
                .background(DS.panel)
                Rectangle().fill(DS.line).frame(height: 1)
                DiffViewer(before: state.ui.changeBefore ?? "", after: state.ui.changeAfter ?? "",
                           mode: state.ui.diffMode, onlyChanged: !state.ui.diffScopeAll, maxHeight: 100000,
                           resetKey: "big|\(state.ui.chgScope)|\(state.ui.changePath ?? "")")
                    .padding(DS.gapM)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .preferredColorScheme(.dark)
        }
    }

    private func histRow(_ f: TurnFile, selected: Bool, action: (() -> Void)? = nil) -> some View {
        Button {
            if let action { action() } else { state.selectHistoryChange(f) }
        } label: {
            HStack(spacing: 6) {
                Text("±")
                    .font(.system(size: 10, design: .monospaced).weight(.bold))
                    .foregroundStyle(hex(0x1A1200))
                    .frame(width: 16, height: 16)
                    .background(DS.accent2, in: RoundedRectangle(cornerRadius: 4))
                Text(f.path)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(selected ? DS.text : DS.sub)
                    .lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 2)
                if f.hasStat {
                    Text("+\(f.add)").font(DS.mono(10, .bold)).foregroundStyle(DS.addText)
                    Text("−\(f.del)").font(DS.mono(10, .bold)).foregroundStyle(DS.delText)
                }
            }
            .padding(.horizontal, 6).padding(.vertical, 4)
            .background(selected ? DS.accent.opacity(0.16) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 6, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private var branchText: String {
        guard let m = state.ui.changesMeta else { return "—" }
        return "\(m["branch"].text.isEmpty ? "detached" : m["branch"].text) · 对比基准 \(m["base"].text)"
    }

    private func commitPrompt() {
        let a = NSAlert()
        a.messageText = "提交改动"
        a.informativeText = "将提交 \(state.ui.changes.count) 个文件到当前分支。"
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 300, height: 52))
        let tf = NSTextField(frame: NSRect(x: 0, y: 26, width: 300, height: 24))
        tf.placeholderString = "commit message"
        let cb = NSButton(checkboxWithTitle: "提交后 push 到远端", target: nil, action: nil)
        cb.frame = NSRect(x: 0, y: 0, width: 300, height: 22)
        box.addSubview(tf)
        box.addSubview(cb)
        a.accessoryView = box
        a.addButton(withTitle: "提交")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            let m = tf.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !m.isEmpty else { state.failure = "commit message 不能为空"; return }
            Task { await state.commit(message: m, push: cb.state == .on) }
        }
    }

    private func confirmDiscardWorktree() {
        let a = NSAlert()
        a.messageText = "丢弃隔离 worktree"
        a.informativeText = "工作树分支与未合并改动将被强制删除，不可恢复。"
        a.alertStyle = .critical
        a.addButton(withTitle: "丢弃")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.discardWorktree() }
        }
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
                    .foregroundStyle(hex(0x1A1200))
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
            .background(selected ? DS.accent.opacity(0.16) : Color.clear,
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
        case "added", "untracked": return DS.ok
        case "deleted": return DS.err
        case "renamed": return DS.tokNumber
        default: return DS.warn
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
                                        ? DS.accent.opacity(0.16) : Color.clear,
                                        in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(DS.gapS)
            }
            .frame(minWidth: 220, idealWidth: 260)
            .background(DS.bg)
            Group {
                if let img = state.ui.shotImage {
                    ScrollView([.horizontal, .vertical]) {
                        Image(nsImage: img).resizable().aspectRatio(contentMode: .fit).padding(DS.gapM)
                    }
                    .background(DS.bg)
                } else {
                    VStack(spacing: DS.gapS) {
                        Image(systemName: "photo.on.rectangle.angled")
                            .font(.system(size: 28)).foregroundStyle(DS.faint)
                        Text(state.ui.shots.isEmpty ? "这个会话还没有截图" : "选左侧截图查看")
                            .font(.callout).foregroundStyle(DS.sub)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(DS.bg)
                }
            }
            .frame(minWidth: 420)
        }
        .task(id: state.selectedID) {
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
                IconChip(symbol: "plus.square.on.square", color: DS.accent2, size: 26)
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
                    .buttonStyle(.webGhost)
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
                Label("AUTO 只受 deny 规则与高危识别约束。",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.system(size: 11)).foregroundStyle(DS.warn)
                    .padding(DS.gapS)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(DS.warn.opacity(0.1), in: RoundedRectangle(cornerRadius: 7))
            }
            HStack {
                Spacer()
                Button("取消") { state.ui.showNew = false }
                    .buttonStyle(.webGhost).keyboardShortcut(.cancelAction)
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
                .buttonStyle(.webPrimary)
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
                modelsTab.tag(2).tabItem { Label("管理", systemImage: "slider.horizontal.3") }
                aboutTab.tag(3).tabItem { Label("关于", systemImage: "info.circle") }
            }
            Rectangle().fill(DS.line).frame(height: 1)
            HStack {
                Spacer()
                Button("完成") { state.ui.showSettings = false }
                    .buttonStyle(.webPrimary).keyboardShortcut(.defaultAction)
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
                .buttonStyle(.webPrimary)
                Text("凭据只进 Keychain，不写配置文件、不打日志。")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
            }
            Section("通知") {
                Toggle("待审批推送系统通知（横幅可直接批准/拒绝）", isOn: state.binding(\.notifyOnApproval))
                Toggle("跨整元成本提醒推送", isOn: state.binding(\.notifyOnCost))
                LabeledContent("授权状态") {
                    Text(Notifier.shared.authorized ? "已授权" : "未授权")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(Notifier.shared.authorized ? DS.ok : DS.warn)
                }
                Button {
                    if let u = URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings") {
                        NSWorkspace.shared.open(u)
                    }
                } label: {
                    Label("打开系统通知设置", systemImage: "bell.badge")
                }
                .buttonStyle(.webGhost)
            }
        }
        .formStyle(.grouped)
    }

    private var securityTab: some View {
        Form {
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
                        .buttonStyle(.webGhost).controlSize(.small)
                    }
                }
            }
        }
        .formStyle(.grouped)
    }

    private var modelsTab: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapL) {
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "模型配置（自定义 OpenAI 兼容模型）")
                    if state.ui.mgModels.isEmpty {
                        Text("尚未配置模型").font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgModels.enumerated()), id: \.offset) { _, mo in
                        HStack(spacing: 6) {
                            VStack(alignment: .leading, spacing: 1) {
                                Text(mo["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                                Text(modelBits(mo)).font(DS.mono(10)).foregroundStyle(DS.dim2)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            Button("编辑") { openModelForm(mo) }.buttonStyle(.webMini)
                            Button("删除") { confirmDeleteModel(mo["name"].text) }
                                .buttonStyle(.webMini).foregroundStyle(DS.err)
                        }
                        .padding(.vertical, 3)
                    }
                    if state.ui.modelFormOpen { modelForm }
                    Button("+ 添加模型") { openModelForm(nil) }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("密钥不入界面：写入 \(state.ui.mgKeyDir.isEmpty ? "~/.config/code-agent" : state.ui.mgKeyDir)/<名称>.key（chmod 600）或设置对应环境变量。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "语义检索 embedding（OpenAI 兼容 /embeddings，可空）")
                    formRow("model", TextField("如 text-embedding-v4", text: state.binding(\.ui.embModel))
                        .textFieldStyle(.roundedBorder))
                    formRow("base_url", TextField("https://…/compatible-mode/v1", text: state.binding(\.ui.embBaseURL))
                        .textFieldStyle(.roundedBorder))
                    formRow("Key env", TextField("如 DASHSCOPE_API_KEY（默认 DASHSCOPE_API_KEY）",
                                                 text: state.binding(\.ui.embKeyEnv))
                        .textFieldStyle(.roundedBorder))
                    formRow("batch", TextField("默认 64；DashScope 上限 10", text: state.binding(\.ui.embBatchSize))
                        .textFieldStyle(.roundedBorder))
                    Button("保存 embedding") { Task { await state.saveEmbeddingDraft() } }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("不配则用本地 TF-IDF；批量被服务端拒绝会自动对半拆分。保存后到「诊断」面板重建索引生效；Key 同样只从环境变量或 ~/.config/code-agent/<model>.key 读取。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "MCP 服务器 \(state.ui.mgMCPMeta.isEmpty ? "" : "· " + state.ui.mgMCPMeta)")
                    if state.ui.mgMCP.isEmpty {
                        Text("尚未配置 MCP server").font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgMCP.enumerated()), id: \.offset) { _, sv in
                        let name = sv["name"].text.isEmpty ? sv["server"].text : sv["name"].text
                        HStack(spacing: 6) {
                            VStack(alignment: .leading, spacing: 1) {
                                Text(name).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                                Text(mcpBits(sv))
                                    .font(DS.mono(10)).foregroundStyle(DS.dim2)
                                    .lineLimit(1).truncationMode(.tail)
                            }
                            Spacer(minLength: 4)
                            Button("重连") { Task { await state.reconnectMCPRow(name) } }.buttonStyle(.webMini)
                            Button("编辑") { openMCPForm(name) }.buttonStyle(.webMini)
                            Button("删除") { confirmDeleteMCP(name) }
                                .buttonStyle(.webMini).foregroundStyle(DS.err)
                        }
                        .padding(.vertical, 3)
                    }
                    if state.ui.mcpFormOpen { mcpForm }
                    Button("+ 添加 server") { openMCPForm(nil) }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("写入用户级 settings.json 的 mcpServers 段并热加载；stdio 用 command，远程用 url（streamable-http）。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "Skills 目录 \(state.ui.mgSkills.count) 项")
                    if state.ui.mgSkills.isEmpty {
                        Text(state.ui.mgResident.isEmpty ? "无技能（进入会话后可查看）" : state.ui.mgResident)
                            .font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgSkills.enumerated()), id: \.offset) { _, sk in
                        HStack(spacing: 6) {
                            Text(sk["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                            if sk["loaded"].boolOr() { badge("已加载", DS.ok) }
                            badge(sk["scope"].text.isEmpty ? "workspace" : sk["scope"].text, DS.sub)
                            Text(sk["description"].text).font(DS.mono(10)).foregroundStyle(DS.dim2)
                                .lineLimit(1).truncationMode(.tail)
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
            .padding(DS.gapL)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(DS.bg)
        .task { await state.loadManagement() }
    }

    private func mcpBits(_ sv: J) -> String {
        let st = sv["state"].text.isEmpty ? "?" : sv["state"].text
        let tools = sv["tools"].intOr(-1) >= 0 ? "\(sv["tools"].intOr(0))" : "?"
        var s = "\(st) · 工具 \(tools)"
        if !sv["error"].text.isEmpty { s += " · \(sv["error"].text)" }
        return s
    }

    private func modelBits(_ mo: J) -> String {
        let sym = mo["price_currency"].text == "USD" ? "$" : "¥"
        let win = mo["context_window"].intOr(0)
        var s = win >= 1000 ? "\(win / 1000)k" : "\(win)"
        if mo["vision"].boolOr() { s += " · 视觉" }
        s += mo["input_price"].exists && !(mo["input_price"].raw is NSNull)
            ? " · \(sym)\(mo["input_price"].text)/\(sym)\(mo["output_price"].text) 每百万token"
            : " · 未定价"
        if mo["key_configured"].boolOr(true) == false { s += " · 未配Key" }
        return s
    }

    private func openModelForm(_ mo: J?) {
        state.ui.modelEditing = mo?["name"].text
        state.ui.mDraftName = mo?["name"].text ?? ""
        state.ui.mDraftURL = mo?["base_url"].text ?? ""
        state.ui.mDraftWin = mo == nil || mo!["context_window"].intOr(0) == 0 ? "" : "\(mo!["context_window"].intOr(128_000))"
        state.ui.mDraftEnv = mo?["api_key_env"].text ?? ""
        state.ui.mDraftVis = mo?["vision"].boolOr() ?? false
        state.ui.modelFormOpen = true
    }

    private var modelForm: some View {
        VStack(alignment: .leading, spacing: 6) {
            formRow("名称", TextField("字母数字 _-", text: state.binding(\.ui.mDraftName))
                .textFieldStyle(.roundedBorder).disabled(state.ui.modelEditing != nil))
            formRow("地址", TextField("https://…/v1", text: state.binding(\.ui.mDraftURL))
                .textFieldStyle(.roundedBorder))
            formRow("窗口", TextField("context_window（默认 128000）", text: state.binding(\.ui.mDraftWin))
                .textFieldStyle(.roundedBorder))
            formRow("Key env", TextField("默认 CODEAGENT_API_KEY", text: state.binding(\.ui.mDraftEnv))
                .textFieldStyle(.roundedBorder))
            Toggle("视觉", isOn: state.binding(\.ui.mDraftVis))
                .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
            HStack(spacing: 8) {
                Button("保存") { Task { await state.saveModelDraft() } }.buttonStyle(.webPrimary)
                Button("取消") { state.ui.modelFormOpen = false }.buttonStyle(.webGhost)
            }
        }
        .padding(10)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.accent, lineWidth: 1))
    }

    private func openMCPForm(_ name: String?) {
        state.ui.mcpEditing = name
        state.ui.pDraftName = name ?? ""
        state.ui.pDraftCmd = ""
        state.ui.pDraftArgs = ""
        state.ui.pDraftURL = ""
        state.ui.pDraftEnv = ""
        state.ui.pDraftDis = false
        state.ui.mcpFormOpen = true
    }

    private var mcpForm: some View {
        VStack(alignment: .leading, spacing: 6) {
            formRow("名称", TextField("字母数字 _-", text: state.binding(\.ui.pDraftName))
                .textFieldStyle(.roundedBorder).disabled(state.ui.mcpEditing != nil))
            formRow("command", TextField("stdio 必填，与 url 二选一", text: state.binding(\.ui.pDraftCmd))
                .textFieldStyle(.roundedBorder))
            formRow("args", TextField("每行一个", text: state.binding(\.ui.pDraftArgs))
                .textFieldStyle(.roundedBorder))
            formRow("url", TextField("streamable-http 必填", text: state.binding(\.ui.pDraftURL))
                .textFieldStyle(.roundedBorder))
            formRow("env", TextField("JSON 对象，可空", text: state.binding(\.ui.pDraftEnv))
                .textFieldStyle(.roundedBorder))
            Toggle("禁用", isOn: state.binding(\.ui.pDraftDis))
                .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
            HStack(spacing: 8) {
                Button("保存并连接") { Task { await state.saveMCPCDraft() } }.buttonStyle(.webPrimary)
                Button("取消") { state.ui.mcpFormOpen = false }.buttonStyle(.webGhost)
            }
        }
        .padding(10)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.accent, lineWidth: 1))
    }

    private func formRow(_ label: String, _ field: some View) -> some View {
        HStack(spacing: 8) {
            Text(label).font(.system(size: 11)).foregroundStyle(DS.dim).frame(width: 64, alignment: .leading)
            field
        }
    }

    private func confirmDeleteModel(_ name: String) {
        let a = NSAlert()
        a.messageText = "删除模型 \(name)？"
        a.informativeText = "仅删除连接配置；Key 文件不会被改动。"
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteModelRow(name) }
        }
    }

    private func confirmDeleteMCP(_ name: String) {
        let a = NSAlert()
        a.messageText = "删除 MCP server \(name)？"
        a.informativeText = "将从用户级 settings.json 移除并断开连接。"
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteMCPRow(name) }
        }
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
                IconChip(symbol: "terminal", color: DS.accent2, size: 30)
                VStack(alignment: .leading, spacing: 1) {
                    Text("code-agent 原生客户端").font(.headline)
                    Text(state.backend.base.absoluteString)
                        .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                }
            }
            Divider().padding(.vertical, 4)
            aboutRow("antenna.radiowaves.left.and.right", "事件流：SSE + Last-Event-ID 断线补发")
            aboutRow("hand.raised", "审批：横幅/卡片按钮点击即生效，不验指纹")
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
                IconChip(symbol: "terminal", color: DS.accent2, size: 22)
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
                     color: state.pendingCount > 0 ? DS.warn : DS.fg)
                Spacer()
            }
            .frame(maxWidth: .infinity)
            Rectangle().fill(DS.line).frame(height: 1)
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
                                .foregroundStyle(hex(0x1A1200)).padding(.horizontal, 5).padding(.vertical, 1)
                                .background(DS.warn, in: Capsule())
                        }
                        Text(s.mode).font(.system(size: 10)).foregroundStyle(DS.faint)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            Rectangle().fill(DS.line).frame(height: 1)
            HStack(spacing: DS.gapS) {
                Button {
                    onOpen()
                } label: {
                    Label("主窗口", systemImage: "macwindow").frame(maxWidth: .infinity)
                }
                .buttonStyle(.webGhost)
                Button {
                    Task { await state.refreshSessions() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise").frame(maxWidth: .infinity)
                }
                .buttonStyle(.webGhost)
            }
            .controlSize(.small)
        }
        .padding(DS.gapM)
        .frame(width: 320)
        .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous).stroke(DS.line2, lineWidth: 1))
    }
}
