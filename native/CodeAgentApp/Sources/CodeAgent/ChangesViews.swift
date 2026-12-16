import SwiftUI
import AppKit
import UniformTypeIdentifiers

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
