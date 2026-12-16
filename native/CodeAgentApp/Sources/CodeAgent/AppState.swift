import Foundation
import SwiftUI
import AppKit

@MainActor
@Observable
final class AppState {
    var backend = Backend()
    var live: [SessionInfo] = []
    var persisted: [SessionInfo] = []
    var archived: [SessionInfo] = []
    var selectedID: String?
    var snapshot: J?
    /// 最近一条 budget 事件（B/S paintBudget 同款）：轮次过程中即时刷头部上下文条与轮次，不等快照
    var liveBudget: J?
    /// budget 事件带来的实时累计轮次（服务端在下发后才自增，payload.rounds 是即将执行的轮次）
    var liveCumRounds: Int?
    var timeline: [TimelineItem] = []
    /// 统一对话块（服务端 timeline snapshot/patch）：v2 渲染以此为准
    var tlV2 = false
    var tlBlocks: [ConversationBlock] = []
    var tlBlockIndex: [String: Int] = [:]
    var tlSeq = 0
    var tlCount: Int { tlV2 ? tlBlocks.count : timeline.count }
    /// 待办步骤（B/S S.todos，events:todos）
    var turnSteps: [TurnStep] = []
    /// 任务台账（B/S S.tasks，全量、跨轮持久化；events:tasks/快照）
    var tasks: [TurnStep] = []
    /// 本轮起始轮次（B/S S.turnStartRound）：概览只展示 updated_round 大于它的台账条目
    var turnStartRound: Int? = nil
    /// 「本轮概览」用的任务子集（B/S turnScopedTasks）
    var turnTasks: [TurnStep] = []
    static let debugEvents = ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1"
    static let notifyNames: Set<String> = ["permission_ask", "permission_result", "question_ask",
                                                  "cost_notice", "error", "result"]
    var turnFiles: [TurnFile] = []
    var turnHistory: [TurnChangeSet] = []
    var approvals: [Approval] = []
    /// 后端快照/轮询确认仍在待审批的 request_id：回放的历史 permission_ask 只按此集合恢复
    var pendingApprovalIDs: Set<String> = []
    /// 后端确认仍在等待作答的 request_id：回放的历史 question_ask 只按此集合开放交互
    var pendingQuestionIDs: Set<String> = []
    /// 提问卡提交中/已提交：按钮立即置灰，避免重复 POST 与结果回显前的状态回退
    var askSubmitting: Set<String> = []
    var askSubmitted: Set<String> = []
    /// AskUserQuestion 的 tool_use_id：对应 tool_call/tool_result 不再重复成行
    var askToolIDs: Set<String> = []
    var commands: [CommandInfo] = []
    var models: [ModelInfo] = []
    var checkpoints: [J] = []
    var tree: J?
    var streamState: EventStream.State = .idle
    var notice: String?
    var failure: String?
    var input: String = ""
    var sending = false
    var notifyOnApproval = true
    var notifyOnCost = true
    var maxTimeline = 2000
    var ui = UIState()

    init() {
        let w = UserDefaults.standard.double(forKey: "caSidebarWidth")
        if w >= 340, w <= 520 { ui.sidebarWidth = CGFloat(w) }
    }

    var stream: EventStream?
    var pollTask: Task<Void, Never>?
    /// 窗口可见性由 AppDelegate 注入：不可见/被遮挡时事件先入队，恢复可见后一次性补齐，
    /// 避免后台期间每批都触发布局
    var uiVisibleProvider: () -> Bool = { true }
    var pendingBatches: [(sid: String, events: [(String, J)])] = []
    var pendingEventsCount = 0
    let pendingLimit = 30_000
    var keyMonitor: Any?
    var sugApplied = false
    let maxDetail = 4000
    var lastThinkingID: String?
    /// 子代理卡 id → 时间线下标：回放时 subagent_progress 高达十几万条，避免每条线性扫描
    var subIdx: [String: Int] = [:]
    /// 本轮压缩聚合行的下标（对应 B/S compactAgg）：跨过工具行继续合并，user_message/result 收口
    var compactAggIndex: Int?
    /// queue_changed/result 触发的快照刷新去抖：回放期间不逐条打后端
    var refreshDebounce: Task<Void, Never>?
    /// 后端重启后把已选会话拉回内存的去重标记，避免轮询并发重复 /reload
    var revivingSelected = false
    /// 启动自动选会话只做一次：用户没点之前不因为轮询把列表首项又拉起来
    var autoPickDone = false
    /// 整段回放时服务端 replay_notice 给出的总帧数；用于跳过注定被时间线截断的头部历史
    var replayTotal = 0
    var replaySeen = 0
    /// 时间线本地快照：select 时异步读取，读到即上屏；每次整段回放开始（replay_notice）作废
    var cacheToken = UUID()
    var cacheSaveTask: Task<Void, Never>?

    /// 手写 Binding：@Observable 的属性直接读写即可触发视图更新。
    func binding<T>(_ kp: ReferenceWritableKeyPath<AppState, T>) -> Binding<T> {
        Binding(get: { self[keyPath: kp] }, set: { self[keyPath: kp] = $0 })
    }

    // MARK: 生命周期

    func bootstrap() {
        Notifier.shared.onApprovalAction = { [weak self] sid, rid, decision, scope in
            Task { @MainActor in
                guard let self else { return }
                await self.decide(sessionID: sid, requestID: rid, decision: decision, scope: scope)
            }
        }
        Notifier.shared.onOpenSession = { [weak self] sid in
            Task { @MainActor in self?.select(sid) }
        }
        // 输入区补全的键盘接管（↑↓ 选择 / Tab·↵ 应用 / Esc 关闭）；仅在补全层可见时吞键
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] ev in
            guard let self, self.suggestOpen, self.handleSuggestKey(ev) else { return ev }
            return nil
        }
        Task {
            await Notifier.shared.setup()
            await refreshModels()
            await refreshSessions()
            // 验收/调试：CA_OPEN=<sessionId> 启动即选中指定会话（历史会话走 /reload 拉回）
            if let open = ProcessInfo.processInfo.environment["CA_OPEN"], !open.isEmpty {
                await loadSession(open)
            }
            startPolling()
        }
    }

    func shutdown() {
        pollTask?.cancel()
        stream?.stop()
        cacheSaveTask?.cancel()
        // 退出前同步落盘最后一次时间线，下次启动直接上屏
        if let id = selectedID, !timeline.isEmpty || !tlBlocks.isEmpty {
            TimelineCache.saveNow(makeCacheSnapshot(), sessionID: id)
        }
        if let keyMonitor { NSEvent.removeMonitor(keyMonitor); self.keyMonitor = nil }
    }

    func makeCacheSnapshot() -> TimelineCache.Snapshot {
        TimelineCache.Snapshot(items: timeline, lastEventID: stream?.cacheResumeID,
                               budget: liveBudget, cumRounds: liveCumRounds,
                               turnStartRound: turnStartRound, compactAggIndex: compactAggIndex,
                               savedAt: Date(), turnFiles: turnFiles, turnSteps: turnSteps,
                               turnTasks: turnTasks, turnHistory: turnHistory,
                               blocks: tlV2 ? tlBlocks : [], tlSeq: tlV2 ? tlSeq : 0)
    }

    /// 时间线变化后延迟落盘：回放/流式期间不反复写大文件，静止 2.5s 再写一次
    func scheduleCacheSave(_ id: String) {
        guard !timeline.isEmpty || !tlBlocks.isEmpty else { return }
        cacheSaveTask?.cancel()
        let token = cacheToken
        cacheSaveTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            guard let self, !Task.isCancelled,
                  self.selectedID == id, self.cacheToken == token else { return }
            TimelineCache.saveAsync(self.makeCacheSnapshot(), sessionID: id)
        }
    }

    func startPolling() {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                // 非活跃时降频到 15s：后台不该持续烧 CPU 刷新看不见的界面
                let active = await MainActor.run { NSApp.isActive }
                try? await Task.sleep(nanoseconds: active ? 5_000_000_000 : 15_000_000_000)
                guard let self, !Task.isCancelled else { return }
                // 启动时后端可能还没就绪，首次 /api/models 失败后在这里补拉
                if self.models.isEmpty { await self.refreshModels(quiet: true) }
                await self.refreshSessions(quiet: true)
                let front = await MainActor.run { NSApp.isActive }
                if let id = self.selectedID, front {
                    await self.refreshApprovals(id, quiet: true)
                    await self.refreshQuestions(id, quiet: true)
                    // B/S 每 5s refresh：活跃时长/费用/上下文走快照，轮次进行中也要跟着走
                    await self.loadSnapshot(id, quiet: true)
                }
            }
        }
    }

    // MARK: 列表

    func refreshSessions(quiet: Bool = false) async {
        do {
            let j = try await backend.sessions()
            let newLive = pinnedFirst(j["live"].array.map(SessionInfo.from))
            let newPersisted = pinnedFirst(j["persisted"].array.map(SessionInfo.from))
            let newArchived = pinnedFirst(j["archived"].array.map(SessionInfo.from))
            if newLive != live { live = newLive }
            if newPersisted != persisted { persisted = newPersisted }
            if newArchived != archived { archived = newArchived }
            // 必须走 select()：直接赋值 selectedID 不会启动 SSE，时间线会一直是空的。
            // 对齐 Qoder：启动自动回到最近会话（RUNNING/待审批优先），只做一次。
            if !autoPickDone {
                autoPickDone = true
                // 探针实例跳过自动选会话：只打开 CA_OPEN 指定的会话，避免顺带回放用户正在看的长会话
                if ProcessInfo.processInfo.environment["CA_NO_AUTOPICK"] != "1",
                   selectedID == nil, let pick = defaultSessionPick() {
                    if pick.isLive {
                        select(pick.id)
                    } else {
                        // 历史会话不在内存里：先 POST /reload 拉回再选中（对应 B/S 端 openPersisted）
                        await openPersistedDefault(pick.id)
                    }
                }
            } else if let id = selectedID, !live.contains(where: { $0.id == id }),
                      persisted.contains(where: { $0.id == id }), !revivingSelected {
                // 后端重启后已选会话退回历史：静默 /reload 拉回内存，SSE 会自动重连。
                // 但重启后服务端事件缓冲已清空，旧 lastEventID 续传只会拿到空回放，
                // 所以拉回成功后要清空时间线并重建连接（from=0 整段回放），否则页面一直空白。
                revivingSelected = true
                defer { revivingSelected = false }
                if (try? await backend.reload(id)) != nil {
                    clearTimeline()
                    startStream(id)
                    await refreshSessions(quiet: true)
                }
            }
        } catch {
            if !quiet { failure = error.localizedDescription }
        }
    }

    /// 启动默认会话：对齐 Qoder——回到最近一次会话。
    /// 优先最近活动且仍在跑（RUNNING / 等待审批）的会话，其次最近活动的活会话，
    /// 最后退回最近活动的历史会话；只在启动后做一次，用户没点之前不被轮询反复拉起。
    func defaultSessionPick() -> (id: String, isLive: Bool)? {
        let activeStates: Set<String> = ["RUNNING", "AWAITING_APPROVAL"]
        let byActivity: (SessionInfo, SessionInfo) -> Bool = {
            if $0.updatedAt != $1.updatedAt { return $0.updatedAt > $1.updatedAt }
            return $0.createdAt > $1.createdAt
        }
        if let running = live.filter({ activeStates.contains($0.state) }).max(by: byActivity) {
            return (running.id, true)
        }
        // 活会话与历史会话按最近活动时间一起比：内存里可能残留早先的 IDLE 会话
        let recentLive = live.max(by: byActivity)
        let recentPersisted = persisted.max(by: byActivity)
        switch (recentLive, recentPersisted) {
        case let (l?, p?): return byActivity(l, p) ? (l.id, true) : (p.id, false)
        case let (l?, nil): return (l.id, true)
        case let (nil, p?): return (p.id, false)
        default: return nil
        }
    }

    func openPersistedDefault(_ id: String) async {
        do {
            _ = try await backend.reload(id)
            select(id)
            await refreshSessions()
        } catch {
            failure = error.localizedDescription
        }
    }

    func refreshModels(quiet: Bool = false) async {
        do {
            let j = try await backend.models()
            let rows = j["models"].array.isEmpty ? j.array : j["models"].array
            models = rows.map {
                ModelInfo(id: $0["name"].text,
                          contextWindow: $0["context_window"].intOr(128_000),
                          vision: $0["vision"].boolOr(),
                          keyConfigured: $0["key_configured"].boolOr(true))
            }
        } catch {
            if !quiet { failure = error.localizedDescription }
        }
    }
}
