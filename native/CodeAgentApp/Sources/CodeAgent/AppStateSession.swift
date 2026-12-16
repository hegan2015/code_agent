import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
    // MARK: 选中会话

    func clearTimeline() {
        timeline = []
        subIdx = [:]
        compactAggIndex = nil
        tlV2 = false
        tlBlocks = []
        tlBlockIndex = [:]
        tlSeq = 0
    }

    /// 切换会话时清空右栏的会话级数据，避免旧会话的文件预览/改动/截图/监控残留。
    /// 新数据由右侧面板按 selectedID 重新加载。
    func resetSessionPanels() {
        tree = nil
        checkpoints = []
        ui.filePath = ""
        ui.fileContent = ""
        ui.fileQuery = ""
        ui.fileResults = []
        ui.treeScrollPath = ""
        ui.previewPath = ""
        ui.previewData = nil
        ui.previewNote = ""
        ui.previewOpenSeq = 0
        PreviewWindowManager.shared.close()
        DiffWindowManager.shared.close()
        ui.changes = []
        ui.changesMeta = nil
        ui.changesLoading = false
        ui.changePath = nil
        ui.changeBefore = nil
        ui.changeAfter = nil
        ui.chgScope = -1
        ui.cpDiffPath = nil
        ui.cpDiffBefore = nil
        ui.cpDiffAfter = nil
        ui.shots = []
        ui.shotName = nil
        ui.shotImage = nil
        ui.monitorTasks = []
        ui.monitorTeams = []
        ui.monitorNote = ""
    }

    func select(_ id: String?) {
        guard let id else {
            selectedID = nil
            stream?.stop()
            stream = nil
            clearPending()
            cacheSaveTask?.cancel()
            cacheToken = UUID()
            timeline = []
            subIdx = [:]
            compactAggIndex = nil
            tlV2 = false
            tlBlocks = []
            tlBlockIndex = [:]
            tlSeq = 0
            approvals = []
            pendingQuestionIDs = []
            askSubmitting = []
            askSubmitted = []
            askToolIDs = []
            ui.askPicks = [:]
            ui.askOther = [:]
            ui.tlWindowLimit = 160
            liveBudget = nil
            liveCumRounds = nil
            resetSessionPanels()
            return
        }
        guard id != selectedID else { return }
        selectedID = id
        clearPending()
        resetSessionPanels()
        ui.tlFollow = true
        ui.tlWindowLimit = 160
        timeline = []
        subIdx = [:]
        compactAggIndex = nil
        tlV2 = false
        tlBlocks = []
        tlBlockIndex = [:]
        tlSeq = 0
        ui.blockOpen = []
        ui.blockTurnDetailsOpen = []
        approvals = []
        pendingQuestionIDs = []
        askSubmitting = []
        askSubmitted = []
        askToolIDs = []
        ui.askPicks = [:]
        ui.askOther = [:]
        liveBudget = nil
        liveCumRounds = nil
        turnSteps = []
        turnTasks = []
        tasks = []
        turnStartRound = nil
        turnFiles = []
        turnHistory = []
        ui.turnSummaryOpen = false
        ui.allDetail = nil
        ui.editingQueueID = nil
        ui.sugIdx = 0
        ui.sugDismissed = false
        commands = []
        pendingApprovalIDs = []
        // 先读本地时间线快照（Qoder 同思路）：读到即上屏，再用快照里的数字事件 id 续传；
        // 服务端缓冲不覆盖时会回落整段回放，replay_notice 到达即作废缓存重建。
        cacheSaveTask?.cancel()
        let token = UUID()
        cacheToken = token
        let cacheT0 = ProcessInfo.processInfo.systemUptime
        TimelineCache.loadAsync(id) { [weak self] snap in
            Task { @MainActor in
                guard let self, self.cacheToken == token, self.selectedID == id else { return }
                if let snap {
                    if !snap.blocks.isEmpty {
                        self.tlV2 = true
                        self.tlBlocks = snap.blocks
                        self.rebuildBlockIndex()
                        self.tlSeq = snap.tlSeq
                        self.timeline = []
                    } else {
                        self.timeline = snap.items
                        self.rebuildTimelineIndexes(compact: snap.compactAggIndex)
                    }
                    if let b = snap.budget { self.liveBudget = b }
                    self.liveCumRounds = snap.cumRounds
                    if let tr = snap.turnStartRound { self.turnStartRound = tr }
                    // 本轮概览/结果卡不靠事件重放重建：任务、步骤、变更、轮次历史一并还原
                    self.turnFiles = snap.turnFiles
                    self.turnSteps = snap.turnSteps
                    self.turnTasks = snap.turnTasks
                    self.turnHistory = snap.turnHistory
                    let ms = Int((ProcessInfo.processInfo.systemUptime - cacheT0) * 1000)
                    Trace.log("cache_hit \(id) items=\(snap.items.count) last=\(snap.lastEventID ?? "-") load=\(ms)ms")
                    if Self.debugEvents {
                        print("[cache] load=\(ms)ms items=\(snap.items.count) last=\(snap.lastEventID ?? "-")")
                    }
                }
                self.startStream(id, resumeFrom: snap?.lastEventID)
            }
        }
        Task {
            await loadSnapshot(id)
            await refreshApprovals(id)
            await refreshQuestions(id)
            await loadCommands(id)
        }
        // 右栏页签保持不变时，也要让会话绑定的数据跟着切换。
        Task {
            await loadCheckpoints()
            await loadGitDiff()
            await loadScreenshots()
            await refreshMonitor()
        }
    }

    /// 缓存时间线恢复到内存后重建派生下标（子代理卡定位 / 压缩聚合行）
    func rebuildTimelineIndexes(compact: Int?) {
        subIdx = [:]
        for (i, it) in timeline.enumerated() {
            if let sid = it.subID { subIdx[sid] = i }
        }
        compactAggIndex = compact
    }

    /// 重建选中会话的 SSE 连接（select 与后端重启后的恢复共用）。
    /// 不带 resumeFrom 等价于 from=0：服务端从轨迹文件整段回放。
    func startStream(_ id: String, resumeFrom: String? = nil) {
        stream?.stop()
        replayTotal = 0
        replaySeen = 0
        let s = EventStream(backend: backend, sessionID: id, resumeFrom: resumeFrom)
        s.onState = { [weak self, weak s] st in
            Trace.log("sse_state \(st) \(id)")
            Task { @MainActor in
                // 只认当前流的状态：被替换/停掉的老流晚到的 connecting 不能盖住新流的 open，
                // 否则界面会卡在「连接中」而实际连接是好的
                guard let self, let s, self.stream === s else { return }
                self.streamState = st
            }
        }
        s.onEvents = { [weak self] batch in
            Task { @MainActor in
                guard let self, id == self.selectedID else { return }
                if !self.uiVisibleProvider() {
                    // 实时通知类事件不能延后：先一次性补齐积压再整体应用，保证时间线顺序。
                    // 回放的历史 result/permission 由 replayed 标记排除，否则首开回放会绕过门控
                    let urgent = batch.contains {
                        Self.notifyNames.contains($0.0) && !$0.1["replayed"].boolOr()
                    }
                    if urgent {
                        Trace.log("ui_flush_force \(batch.count)")
                        self.drainPending(force: true)
                        self.applyBatch(batch, sessionID: id)
                    } else {
                        self.enqueuePending(batch, sessionID: id)
                    }
                    return
                }
                self.drainPending()
                self.applyBatch(batch, sessionID: id)
            }
        }
        stream = s
        s.start()
    }

    /// AppDelegate 在激活/取消遮挡/还原窗口时调用：把后台积压的事件一次性补齐
    func flushPendingIfVisible() { drainPending() }

    /// 回放头部里仍需应用到状态的帧（其余纯展示帧在窗口外直接跳过）。
    /// result 固化轮次历史；tasks/todos/budget 是全量快照；permission 决定待办审批。
    static let replayStateNames: Set<String> = [
        "result", "permission_ask", "permission_result", "question_ask", "question_result",
        "tasks", "todos", "budget",
        "user_message", "queue_changed", "error", "cost_notice", "phase", "session_start",
        "model_switch", "plan_approved", "compressed", "compacting", "checkpoint_reverted",
        "worktree", "hello", "replay_notice",
    ]

    /// 保留窗口按帧数算：一条时间线行平均要吃掉 2~2.5 帧（budget/queue/tool_result 等），
    /// 取 3 倍 maxTimeline 才能填满裁剪后的 2000 行回滚空间。
    var replayCutoff: Int { replayTotal > 0 ? max(0, replayTotal - maxTimeline * 3) : 0 }

    func applyBatch(_ batch: [(String, J)], sessionID id: String) {
        let t0 = ProcessInfo.processInfo.systemUptime
        // 回放里 18 万条 subagent_progress 只有最后一条对渲染有意义：
        // 批内按 task_id 反向去重（subagent_start/done 必留），省掉逐条重建卡片文本
        var skip = [Bool](repeating: false, count: batch.count)
        var seenTid = Set<String>()
        for i in batch.indices.reversed() {
            let (name, payload) = batch[i]
            guard name.hasPrefix("subagent_") else { continue }
            let tid = payload["task_id"].text
            guard !tid.isEmpty else { continue }
            if seenTid.contains(tid) {
                if name == "subagent_progress" { skip[i] = true }
            } else {
                seenTid.insert(tid)
            }
        }
        // 整段回放的总帧数已知时，超出保留窗口的头部纯展示帧不再建模：
        // 它们追加后必被 maxTimeline 裁剪，白付解析后的时间线构建与布局。
        var headSkipped = 0
        for i in batch.indices where !skip[i] {
            let (name, payload) = batch[i]
            if name == "replay_notice" {
                if payload["tail"].boolOr() {
                    // 按本地快照续发的尾段：缓存仍然有效，直接在其上追加，不做头部跳过
                    replayTotal = 0
                    replaySeen = 0
                    continue
                }
                // 服务端走整段回放：本地快照已不可续（轨迹被重写/缓存过期），丢弃缓存重建。
                // v2 的块快照在 hello 之后已先到，完整覆盖历史，不能跟着 legacy 缓存一起清空
                cacheToken = UUID()
                if tlV2 { timeline = [] } else if !timeline.isEmpty { clearTimeline() }
                replayTotal = payload["total"].int ?? 0
                replaySeen = 0
                continue
            }
            guard payload["replayed"].boolOr() else { continue }
            replaySeen += 1
            if replaySeen <= replayCutoff, !Self.replayStateNames.contains(name) {
                skip[i] = true
                headSkipped += 1
            }
        }
        for (i, ev) in batch.enumerated() where !skip[i] {
            handle(event: ev.0, payload: ev.1, sessionID: id)
        }
        scheduleCacheSave(id)
        if Self.debugEvents {
            let now = ProcessInfo.processInfo.systemUptime
            let ms = Int(Date().timeIntervalSince1970 * 1000)
            print("[sse] epoch=\(ms) at=\(String(format: "%.2f", now)) n=\(batch.count) headSkip=\(headSkipped) apply=\(Int((now - t0) * 1000))ms")
        }
    }

    func enqueuePending(_ batch: [(String, J)], sessionID id: String) {
        pendingBatches.append((id, batch))
        pendingEventsCount += batch.count
        // 防御无界增长：丢最旧的批，保留最近状态（时间线本身也按 maxTimeline 截断）
        while pendingEventsCount > pendingLimit, pendingBatches.count > 1 {
            pendingEventsCount -= pendingBatches.removeFirst().events.count
        }
        Trace.log("ui_defer \(batch.count) pending=\(pendingEventsCount)")
    }

    func drainPending(force: Bool = false) {
        guard !pendingBatches.isEmpty, force || uiVisibleProvider() else { return }
        let queued = pendingBatches
        pendingBatches.removeAll()
        pendingEventsCount = 0
        let cur = selectedID
        Trace.log("ui_flush batches=\(queued.count) events=\(queued.reduce(0) { $0 + $1.events.count })")
        for item in queued where item.sid == cur {
            applyBatch(item.events, sessionID: item.sid)
        }
    }

    func clearPending() {
        pendingBatches.removeAll()
        pendingEventsCount = 0
    }

    /// queue_changed/result 触发的刷新去抖：回放期间上百条事件只打一次后端
    func scheduleRefresh(_ id: String) {
        refreshDebounce?.cancel()
        refreshDebounce = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled, let self, self.selectedID == id else { return }
            await self.loadSnapshot(id)
            await self.refreshSessions()
        }
    }

    func loadSnapshot(_ id: String, quiet: Bool = false) async {
        do {
            let s = try await backend.session(id)
            guard id == selectedID else { return }
            let sameSnapshot: Bool = {
                guard let old = snapshot?.raw as? NSDictionary,
                      let nw = s.raw as? NSDictionary else { return false }
                return old.isEqual(nw)
            }()
            if sameSnapshot { return }
            snapshot = s
            // B/S syncSnapshot：台账快照是跨轮全量，按 turn_start_round 过滤后再给本轮概览
            if let tr = s["turn_start_round"].int { turnStartRound = tr }
            // 本轮变更文件由后端按轨迹固化清单（path/kind，不含行数）：
            // 快照刷新不能把本轮已带的正文冲掉；正文与统计未变时复用旧对象，跳过 recount
            let tf = Self.fileList(s["turn_files"])
            if !tf.isEmpty {
                let prev = Dictionary(turnFiles.map { ($0.path, $0) }, uniquingKeysWith: { a, _ in a })
                var next: [TurnFile] = []
                next.reserveCapacity(tf.count)
                for f in tf {
                    var g = f
                    if let old = prev[f.path] {
                        g.before = old.before ?? g.before
                        g.after = old.after ?? g.after
                        if g.kind.isEmpty { g.kind = old.kind }
                        if g.before == old.before && g.after == old.after && g.kind == old.kind {
                            next.append(old)
                            continue
                        }
                    }
                    Self.recount(&g)
                    next.append(g)
                }
                let unchanged = next.count == turnFiles.count && zip(next, turnFiles).allSatisfy { a, b in
                    a.path == b.path && a.id == b.id && a.before == b.before && a.after == b.after
                        && a.kind == b.kind && a.add == b.add && a.del == b.del
                }
                if !unchanged { turnFiles = next }
            }
            let rows = s["tasks"].array
            if !rows.isEmpty {
                let fresh = rows.map { TurnStep(status: $0["status"].text, text: $0["content"].text,
                                               updatedRound: $0["updated_round"].intOr(0),
                                               createdRound: $0["created_round"].intOr(0)) }
                    .filter { !$0.text.isEmpty }
                let sameTasks = fresh.count == tasks.count && zip(fresh, tasks).allSatisfy { a, b in
                    a.status == b.status && a.text == b.text && a.updatedRound == b.updatedRound
                        && a.createdRound == b.createdRound
                }
                if !sameTasks { tasks = fresh }
                // 快照给不出本轮条目时不覆盖本地恢复值：后端重启后一轮也可能确实没有台账更新
                let scoped = scopedTasks
                if !scoped.isEmpty {
                    let sameScoped = scoped.count == turnTasks.count && zip(scoped, turnTasks).allSatisfy { a, b in
                        a.status == b.status && a.text == b.text && a.updatedRound == b.updatedRound
                            && a.createdRound == b.createdRound
                    }
                    if !sameScoped { turnTasks = scoped }
                }
            }
        } catch { if !quiet { failure = error.localizedDescription } }
    }

    func refreshApprovals(_ id: String, quiet: Bool = false) async {
        do {
            let rows = try await backend.approvals(id)
            let pending = rows.filter { $0["status"].text == "pending" }
            let ids = Set(pending.map { $0["request_id"].text })
            let list = pending.map(Approval.from)
            if ids != pendingApprovalIDs { pendingApprovalIDs = ids }
            if list != approvals { approvals = list }
        } catch {
            if !quiet { failure = error.localizedDescription }
        }
    }

    /// 拉取提问：pending 集合决定回放的历史提问卡能否作答；已结束的顺带回填结果
    func refreshQuestions(_ id: String, quiet: Bool = false) async {
        do {
            let rows = try await backend.questions(id)
            let pending = rows.filter { $0["status"].text == "pending" }
            pendingQuestionIDs = Set(pending.map { $0["request_id"].text }.filter { !$0.isEmpty })
            for r in pending {
                let qid = r["request_id"].text
                if tlV2 {
                    syncQuestionBlock(qid, payload: r, result: nil)
                } else if let i = timeline.lastIndex(where: {
                    $0.event == "question_ask" && $0.payload["request_id"].text == qid
                }) {
                    timeline[i].payload = r
                }
            }
            // 结果尾帧错过时（窗口隐藏/断线）用服务端状态收口，避免卡片一直停在「待作答」
            for r in rows where r["status"].text != "pending" {
                let qid = r["request_id"].text
                askSubmitting.remove(qid)
                askSubmitted.remove(qid)
                if tlV2 {
                    syncQuestionBlock(qid, payload: r, result: r)
                    continue
                }
                guard let i = timeline.lastIndex(where: {
                    $0.event == "question_ask" && $0.payload["request_id"].text == qid
                }), timeline[i].askResult == nil else { continue }
                timeline[i].askResult = r
                timeline[i].resulted = true
            }
        } catch {
            if !quiet { failure = error.localizedDescription }
        }
    }

    // MARK: 提问卡交互

    func isAskPending(_ id: String) -> Bool { pendingQuestionIDs.contains(id) }
    func isAskSubmitting(_ id: String) -> Bool { askSubmitting.contains(id) }
    func isAskSubmitted(_ id: String) -> Bool { askSubmitted.contains(id) }

    func askPicked(_ id: String, _ qi: Int, _ label: String) -> Bool {
        guard let picks = ui.askPicks[id], qi < picks.count else { return false }
        return picks[qi].contains(label)
    }

    func askOtherText(_ id: String, _ qi: Int) -> String {
        guard let others = ui.askOther[id], qi < others.count else { return "" }
        return others[qi]
    }

    func askToggle(_ id: String, index qi: Int, label: String, multi: Bool, count: Int) {
        var picks = ui.askPicks[id] ?? Array(repeating: Set<String>(), count: count)
        while picks.count <= qi { picks.append([]) }
        if multi {
            if picks[qi].contains(label) { picks[qi].remove(label) } else { picks[qi].insert(label) }
        } else {
            picks[qi] = [label]
            // 单选换选项时清掉同题自由文本（与 Web 同款）
            var others = ui.askOther[id] ?? Array(repeating: "", count: count)
            while others.count <= qi { others.append("") }
            others[qi] = ""
            ui.askOther[id] = others
        }
        ui.askPicks[id] = picks
    }

    func askSetOther(_ id: String, index qi: Int, text: String, count: Int) {
        var others = ui.askOther[id] ?? Array(repeating: "", count: count)
        while others.count <= qi { others.append("") }
        others[qi] = text
        ui.askOther[id] = others
    }

    /// 当前卡片的作答集合；任一题未作答返回 nil
    func askAnswers(_ id: String, payload: J) -> [[String: Any]]? {
        let qs = payload["questions"].array
        guard !qs.isEmpty else { return nil }
        var out: [[String: Any]] = []
        for (i, q) in qs.enumerated() {
            let sel = (ui.askPicks[id].flatMap { i < $0.count ? Array($0[i]) : nil } ?? [])
            let other = askOtherText(id, i).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !sel.isEmpty || !other.isEmpty else { return nil }
            var a: [String: Any] = ["question": q["question"].text, "selected": sel]
            if !other.isEmpty { a["other"] = other }
            out.append(a)
        }
        return out
    }

    func askMissing(_ id: String, payload: J) -> [Int] {
        let qs = payload["questions"].array
        return qs.indices.filter { i in
            let picked = !(ui.askPicks[id].flatMap { i < $0.count ? $0[i] : nil } ?? []).isEmpty
            return !picked && askOtherText(id, i).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }.map { $0 + 1 }
    }

    func askSubmit(_ id: String, payload: J) async {
        guard let sid = selectedID, pendingQuestionIDs.contains(id),
              !askSubmitting.contains(id), !askSubmitted.contains(id),
              let answers = askAnswers(id, payload: payload) else { return }
        askSubmitting.insert(id)
        do {
            _ = try await backend.answerQuestion(sid, requestID: id, answers: answers)
            askSubmitting.remove(id)
            pendingQuestionIDs.remove(id)
            askSubmitted.insert(id)
        } catch {
            askSubmitting.remove(id)
            failure = error.localizedDescription
        }
    }

    func loadCommands(_ id: String) async {
        do {
            commands = try await backend.commands(id).compactMap { row in
                let name = row["name"].text
                guard !name.isEmpty else { return nil }
                return CommandInfo(name: name,
                                   description: row["description"].text,
                                   hint: row["argument_hint"].text,
                                   kind: row["kind"].text)
            }
        } catch {
            commands = []
        }
    }

    /// B/S turnScopedTasks：本轮概览只展示本轮新建，或本轮有实质推进（非 pending）的任务。
    /// 「顺手改备注把历史条目降回 pending」不算本轮，历史沿用项不出现。
    /// 本轮起点未知时返回空——整本台账是历史，不能冒充本轮（起点由 budget/tasks/快照给出）
    var scopedTasks: [TurnStep] {
        guard let start = turnStartRound else { return [] }
        return tasks.filter { $0.createdRound > start || ($0.updatedRound > start && $0.status != "pending") }
    }

    // MARK: 斜杠命令补全（B/S triggerSuggest 同构）

    var slashQuery: String? {
        guard input.hasPrefix("/"), !input.contains(" ") else { return nil }
        return String(input.dropFirst())
    }

    var suggestItems: [CommandInfo] {
        guard let q = slashQuery else { return [] }
        return commands.filter { $0.name.hasPrefix(q) }
    }

    var suggestOpen: Bool { !suggestItems.isEmpty && !ui.sugDismissed }

    func applySuggest(at index: Int? = nil) {
        let items = suggestItems
        guard !items.isEmpty else { return }
        let i = min(max(0, index ?? ui.sugIdx), items.count - 1)
        let it = items[i]
        sugApplied = true
        ui.sugDismissed = true
        input = "/" + it.name + (it.hint.isEmpty ? "" : " ")
        ui.sugIdx = 0
    }

    /// 输入变化：程序写入（应用补全）不重开补全层，用户键入则复位选中并恢复弹层。
    /// 只在状态真的变化时写 ui：每次键入都写一遍会触发所有读 ui 的视图重算（大时间线会卡顿）。
    func inputChanged() {
        if sugApplied {
            sugApplied = false
        } else if ui.sugDismissed {
            ui.sugDismissed = false
        }
        if ui.sugIdx != 0 { ui.sugIdx = 0 }
    }

    /// 补全可见时的方向键/回车/Esc 接管；返回 true 表示已消费该按键
    func handleSuggestKey(_ ev: NSEvent) -> Bool {
        let items = suggestItems
        guard !items.isEmpty, !ev.modifierFlags.contains(.command) else { return false }
        // 拼音组合中（marked text）的方向键/回车属于输入法，不能抢
        if (NSApp.keyWindow?.firstResponder as? NSTextView)?.hasMarkedText() == true { return false }
        switch ev.keyCode {
        case 125:
            ui.sugIdx = (min(ui.sugIdx, items.count - 1) + 1) % items.count
            return true
        case 126:
            ui.sugIdx = (min(ui.sugIdx, items.count - 1) - 1 + items.count) % items.count
            return true
        case 48:
            applySuggest(); return true
        case 36:
            if ev.modifierFlags.contains(.shift) { return false }
            applySuggest(); return true
        case 53:
            ui.sugDismissed = true; return true
        default:
            return false
        }
    }
}
