import SwiftUI
import AppKit
import UniformTypeIdentifiers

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
                    ForEach(Array(pausedBuckets.enumerated()), id: \.offset) { _, b in
                        group("本地记录 · \(b.0)", b.1, empty: nil, kind: .paused, bucket: b.0)
                    }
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

    /// 已暂停会话按活动日期分桶（今天 / 昨天 / 近 7 天 / 更早），过滤后空桶不渲染
    private var pausedBuckets: [(String, [SessionInfo])] {
        let q = state.ui.sidebarFilter.lowercased()
        let rows = state.orderedByMeta(state.persisted).filter { s in
            q.isEmpty || [s.title, s.id, s.workspace].joined(separator: " ").lowercased().contains(q)
        }
        return ["今天", "昨天", "近 7 天", "更早"].compactMap { k in
            let xs = rows.filter { $0.dateBucket == k }
            return xs.isEmpty ? nil : (k, xs)
        }
    }

    /// .sess-group：小号大写分组标题；有待审批时整组标黄
    @ViewBuilder
    private func group(_ title: String, _ rows: [SessionInfo], empty: String?,
                         kind: SessionKind, needs: Bool = false, bucket: String? = nil) -> some View {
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
        ForEach(state.displayOrder(filtered)) { s in
            SessionRow(session: s, state: state, kind: kind, active: state.selectedID == s.id,
                       dragBucket: bucket) {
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
        state.displayOrder(rows)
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
private extension View {
    /// 已暂停分区：行可拖拽，落到目标行上半=插到前面、下半=插到后面（与 Web drop 判定一致）
    @ViewBuilder
    func sessionDragDrop(enabled: Bool, id: String, bucket: String, state: AppState) -> some View {
        if enabled {
            self
                .draggable(id)
                .dropDestination(for: String.self) { items, location in
                    guard let src = items.first, src != id else { return false }
                    Task { @MainActor in
                        let h = state.ui.sessionRowH[id] ?? 58
                        let after = location.y > h / 2
                        await state.moveSession(bucket: bucket, draggedID: src, targetID: id, after: after)
                    }
                    return true
                }
        } else {
            self
        }
    }
}

struct SessionRow: View {
    let session: SessionInfo
    let state: AppState
    var kind: SessionKind = .live
    let active: Bool
    /// 非 nil 表示该行处于可按日期桶拖拽排序的「已暂停」分区
    var dragBucket: String? = nil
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
                    if !session.sideOf.isEmpty {
                        tag("Side of " + String(session.sideOf.prefix(10)), DS.accent2)
                            .help(session.sideOfTitle.isEmpty ? session.sideOf : session.sideOfTitle)
                    }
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
        .background(GeometryReader { g in
            Color.clear.onAppear { state.ui.sessionRowH[session.id] = g.size.height }
        })
        .sessionDragDrop(enabled: dragBucket != nil && kind == .paused,
                         id: session.id, bucket: dragBucket ?? "", state: state)
    }

    /// .sess-acts：行内迷你动作；live=删除，paused=加载/归档，archived=加载/派生 Side/永久删除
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
                rowAct("派生 Side", help: "基于该归档会话的工作区/模式/模型派生独立 Side task") {
                    Task { await state.sideTask(session.id) }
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
struct SummaryBarAnchorKey: PreferenceKey {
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
