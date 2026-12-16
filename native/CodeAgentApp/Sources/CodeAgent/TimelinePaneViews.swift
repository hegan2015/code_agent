import SwiftUI
import AppKit
import UniformTypeIdentifiers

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
                Text("\(state.tlCount) 条")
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
                        if state.tlV2 {
                            // v2 统一对话块：扁平 Qoder 式渲染；思考/工具默认折叠，最终答复唯一
                            if state.tlBlocks.isEmpty {
                                TimelinePlaceholder(state: state)
                            } else {
                                BlockTimelineList(state: state)
                                    .id("tlv2-\(state.ui.onlyImportant ? "imp" : "all")-\(state.ui.repaintEpoch)")
                            }
                        } else {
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
                        }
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
                    guard state.tlCount == 0 else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.topAnchorID, anchor: .top) }
                }
                .onChange(of: state.tlCount) { old, new in
                    if new < old && new == 0 {
                        // 时间线被清空（切会话/后端重启后重建连接）：把视口拉回占位提示处
                        DispatchQueue.main.async { proxy.scrollTo(Self.topAnchorID, anchor: .top) }
                    }
                    guard state.ui.tlFollow, state.tlCount > 0 else { return }
                    followScroll(proxy)
                }
                .onChange(of: state.turnSummaryVisible) { _, _ in
                    // 概览条出现/消失会改时间线高度，底部对齐随之失效，重新贴底
                    guard state.ui.tlFollow, state.tlCount > 0 else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .onChange(of: state.ui.onlyImportant) { _, _ in
                    // 过滤开关会整体替换行集合：旧偏移比新内容深就会停在空白背景上。
                    // 立刻按当前视角重钉（跟随态贴底、上翻态回顶），布局落定后再校一次
                    guard state.tlCount > 0 else { return }
                    let target = state.ui.tlFollow ? Self.bottomAnchorID : Self.topAnchorID
                    let anchor: UnitPoint = state.ui.tlFollow ? .bottom : .top
                    DispatchQueue.main.async { proxy.scrollTo(target, anchor: anchor) }
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                        proxy.scrollTo(target, anchor: anchor)
                    }
                }
                .onChange(of: state.ui.repaintEpoch) { _, _ in
                    guard state.tlCount > 0 else { return }
                    let target = state.ui.tlFollow ? Self.bottomAnchorID : Self.topAnchorID
                    let anchor: UnitPoint = state.ui.tlFollow ? .bottom : .top
                    DispatchQueue.main.async { proxy.scrollTo(target, anchor: anchor) }
                }
                .onChange(of: groups.count) { old, new in
                    if state.tlV2 { return }
                    Trace.log("groups \(old)->\(new) follow=\(state.ui.tlFollow) events=\(state.timeline.count)")
                    // 上下文压缩/历史裁剪会把一批行合并或删除：只有跟随态才重建并贴底，
                    // 上翻回看的用户不能被拽回底部
                    guard new < old, state.tlCount > 0, state.ui.tlFollow else { return }
                    state.ui.repaintEpoch &+= 1
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResizeNotification)) { _ in
                    // 窗口尺寸变化后 LazyVStack 偶发整片失配：跟随态下重新对齐底部锚点
                    guard state.ui.tlFollow, state.tlCount > 0 else { return }
                    DispatchQueue.main.async { proxy.scrollTo(Self.bottomAnchorID, anchor: .bottom) }
                }
                .task(id: state.selectedID) {
                    // 兜底自愈：滚动区偶发停在未实例化区域（整片空白）时，
                    // 周期性无动画对齐底部锚点把行拉回来；用户上翻会摘掉跟随，不会打架
                    while !Task.isCancelled {
                        try? await Task.sleep(nanoseconds: 1_500_000_000)
                        if Task.isCancelled { return }
                        guard state.ui.tlFollow, state.tlCount > 0 else { continue }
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
                    if state.ui.onlyImportant && state.tlCount > 0 {
                        Text("当前筛选下没有重要消息（共 \(state.tlCount) 条）")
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

struct TurnSummaryHKey: PreferenceKey {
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
                        if state.tlV2 {
                            let ids = Set(state.v2TurnBlocks.filter { $0.type == "tool" }.map(\.id))
                            if open { state.ui.blockOpen.formUnion(ids) }
                            else { state.ui.blockOpen.subtract(ids) }
                        } else {
                            let ids = Set(state.turnItems.filter { $0.event == "tool_call" }.map(\.id))
                            if open { state.ui.expanded.formUnion(ids) }
                            else { state.ui.expanded.subtract(ids) }
                        }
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
