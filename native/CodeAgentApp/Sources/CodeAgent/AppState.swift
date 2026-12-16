import Foundation
import SwiftUI
import AppKit

// MARK: - 视图模型

struct SessionInfo: Identifiable, Equatable {
    let id: String
    var title: String
    var state: String
    var mode: String
    var model: String
    var workspace: String
    var rounds: Int
    var cost: Double
    var currency: String
    var pending: Int
    var queued: Int
    var isolated: Bool
    var pinned: Bool
    var unread: Bool
    var group: String
    var createdAt: Int64
    /// 最近活动时间（毫秒）：运行中取轨迹 mtime，历史取 modified；旧服务端未下发时退回 createdAt
    var updatedAt: Int64

    static func == (lhs: SessionInfo, rhs: SessionInfo) -> Bool {
        lhs.id == rhs.id && lhs.state == rhs.state && lhs.rounds == rhs.rounds
            && lhs.pending == rhs.pending && lhs.queued == rhs.queued && lhs.title == rhs.title
            && lhs.mode == rhs.mode && lhs.model == rhs.model && lhs.cost == rhs.cost
            && lhs.pinned == rhs.pinned && lhs.unread == rhs.unread && lhs.group == rhs.group
    }
}

struct TurnStep: Identifiable, Equatable {
    let id = UUID()
    var status: String
    var text: String
    /// 台账条目最后被更新的轮次：「本轮概览」按 turn_start_round 用它过滤跨轮台账
    var updatedRound: Int = 0
    /// 台账条目创建轮次：历史 pending 条目被「顺手改备注」不算本轮，只有本轮新建才认
    var createdRound: Int = 0
}

struct TurnFile: Identifiable, Equatable {
    let id = UUID()
    var path: String
    var add: Int
    var del: Int
    var before: String?
    var after: String?
    /// 后端 change.kind（created/modified）：没有 before 快照时也能区分新增与修改
    var kind: String = ""

    /// 行数是否可由正文现算：没有 before/after 的还原清单不显示 ±（比 0 行更诚实）
    var hasStat: Bool { before != nil && after != nil }

    var created: Bool {
        if !kind.isEmpty { return kind == "created" }
        return (before ?? "").isEmpty
    }
}

/// 一轮结束时的变更快照：改动面板按轮次切换 diff 范围（对应 B/S 端 turnChanges）
struct TurnChangeSet: Identifiable {
    let id = UUID()
    var time: String
    var rounds: Int
    var endRound: Int = 0   // 本轮结束时的会话绝对轮次（checkpoint 按绝对轮次索引）
    var files: [TurnFile]
}

struct Approval: Identifiable, Equatable {
    let id: String           // request_id
    var tool: String
    var args: [String: String]
    var reason: String
    var detail: String
    var scope: String
    var status: String
    var expiresAt: Int64

    var command: String { args["command"] ?? "" }
}

/// 提问卡（AskUserQuestion）的单题与选项：由 question_ask 载荷渲染
struct AskQuestion: Equatable {
    var question: String
    var header: String
    var multi: Bool
    var options: [AskOption]
}

struct AskOption: Equatable {
    var label: String
    var description: String
}

/// question_result 回显的一行：题面 → 已选标签 + 自定义答案
struct AskAnswerLine: Equatable {
    var question: String
    var selected: [String]
    var other: String

    var text: String {
        var parts = selected
        if !other.isEmpty { parts.append("其他：" + other) }
        return parts.isEmpty ? "（未选择）" : parts.joined(separator: "、")
    }
}

struct ModelInfo: Identifiable, Equatable {
    let id: String
    var contextWindow: Int
    var vision: Bool
    var keyConfigured: Bool
}

/// 待发图片附件：UUID 身份保证增删时 SwiftUI 不会按下标取到越界元素
struct PendingImage: Identifiable, Equatable {
    let id = UUID()
    let name: String
    let dataURL: String
}

/// 斜杠命令目录（GET /api/commands?session_id=），用于输入区补全
struct CommandInfo: Identifiable, Equatable {
    var id: String { name }
    var name: String
    var description: String
    var hint: String
    var kind: String
}

struct TimelineItem: Identifiable {
    let id: UUID
    var ts: Date
    var event: String
    var level: Level
    var icon: String
    var title: String
    var detail: String
    var payload: J
    var before: String?
    var after: String?
    var collapsed: Bool
    var resulted: Bool = false
    var subID: String? = nil
    var turnFilesSnap: [TurnFile] = []
    // web 同款事件流行需要的结构化字段
    var toolName: String? = nil
    var toolUseID: String? = nil
    var roundNo: Int = 0
    var okFlag: Bool? = nil
    var durationMs: Int? = nil
    /// 工具结果到达时刻（回放取事件 ts）：步卡时长按首末事件时间还原
    var resultAt: Date? = nil
    var resultText: String? = nil
    var truncatedFlag = false
    var addLines = 0
    var delLines = 0
    // tool_result.change.path（工作区相对路径），变更行按 B/S 显示相对路径
    var changePath: String? = nil
    // 助手/思考正文的不截断副本（detail 会被 clip，卡片要展示全文）
    var fullText: String = ""
    /// 旧轨迹回显：user_message 事件没带 images，图片只存在 message(user) 记录里（dataURL）
    var fallbackImages: [J] = []
    // 思考行结束时刻：算「已思考 · N秒」
    var endedAt: Date? = nil
    // 连续同签名错误合并计数（对应 B/S errAgg ×N）
    var mergeCount: Int = 1
    // 连续 compressed 合并：累计节省与压缩类型集合（对应 B/S compactAgg）
    var aggSaved: Int = 0
    var aggKinds: [String] = []
    /// 提问卡的 question_result 载荷：原地回写到对应 question_ask 行
    var askResult: J? = nil

    enum Level { case info, ok, warn, error, tool, think }
}

extension SessionInfo {
    static func from(_ j: J) -> SessionInfo {
        SessionInfo(
            id: j["session_id"].text,
            title: j["title"].text.isEmpty ? j["session_id"].text : j["title"].text,
            state: j["state"].text,
            mode: j["mode"].text,
            model: j["effective_model"].text.isEmpty ? j["model"].text : j["effective_model"].text,
            workspace: j["workspace"].text,
            rounds: j["rounds"].intOr(),
            cost: j["cost"].doubleOr(j["cost"]["total"].doubleOr()),
            currency: j["cost_currency"].text.isEmpty
                ? (j["cost"]["display_currency"].text.isEmpty ? "CNY" : j["cost"]["display_currency"].text)
                : j["cost_currency"].text,
            pending: pendingCount(j["pending_approvals"]),
            queued: j["queued"].intOr(),
            isolated: j["isolated"].boolOr(),
            pinned: j["meta"]["pinned"].boolOr(),
            unread: j["meta"]["unread"].boolOr(),
            group: j["meta"]["group"].text,
            createdAt: Int64(j["created_at"].doubleOr(0)),
            updatedAt: Int64(j["updated_at"].doubleOr(j["created_at"].doubleOr(0)))
        )
    }

    /// /api/sessions 给的是数字（条数），SSE hello/快照给的是 request_id 数组，两种都要认。
    private static func pendingCount(_ v: J) -> Int {
        let ids = v.array
        return ids.isEmpty ? v.intOr() : ids.count
    }
}

extension Approval {
    static func from(_ j: J) -> Approval {
        var args: [String: String] = [:]
        for (k, v) in j["args"].dict {
            args[k] = J(v).string ?? String(describing: v)
        }
        return Approval(
            id: j["request_id"].text,
            tool: j["tool"].text,
            args: args,
            reason: j["reason"].text,
            detail: j["detail"].text,
            scope: j["scope"].text,
            status: j["status"].text,
            expiresAt: Int64(j["expires_at"].doubleOr(0))
        )
    }
}

// MARK: - 全局状态

/// 纯 UI 局部状态。因为本机 SDK 没有 SwiftUI 宏插件（@State 展不开），
/// 视图里的临时状态统一挂到这里，通过手写 Binding 读写。
struct UIState {
    var sidebarFilter = ""
    var sidebarCollapsed = false
    // 会话栏宽度与分隔条拖拽态（自绘分隔条，340–520）
    var sidebarWidth: CGFloat = 400
    var splitterHover = false
    var splitterDragStart: CGFloat?
    var onlyImportant = false
    var tab = 0
    var expanded = Set<UUID>()
    // 事件流「执行完成」卡 / 「轮次 N 文件变更」步卡的折叠覆盖（默认：运行中展开、结束后收起）
    var turnOverride: [UUID: Bool] = [:]
    var stepOverride: [UUID: Bool] = [:]
    // 复制按钮 1.2 秒「已复制」态
    var copiedPills = Set<Int>()
    var showNew = false
    var showSettings = false
    var settingsTab = 0
    var newWorkspace = ""
    var newMode = "ASK"
    var newModel = "auto"
    var newIsolated = false
    var filePath = ""
    var fileContent = ""
    var denyTarget: String?
    var denyReason = ""
    // 审批托盘内容高度：超过上限时托盘自己滚动，保证允许/拒绝按钮和输入区都在窗口内
    var approvalTrayH: CGFloat = 0
    var baseURLDraft = ""
    var tokenDraft = ""
    var keychainAccounts: [String] = []
    var diffMode: DiffMode = .unified
    var previewPath = ""
    var previewNote = ""
    var mdRender = true
    var diffScopeAll = true
    var treeCollapsed = false
    // 目录树定位：treeScrollTick 递增触发滚动，treeScrollPath 是要滚动到并高亮的行
    var treeScrollPath = ""
    var treeScrollTick = 0
    // 每次成功打开预览 +1，目录树据此跟到该文件（自检样本直接赋值 previewPath 不触发）
    var previewOpenSeq = 0
    var pendingImages: [PendingImage] = []
    // 附图放大面板：path 可为附件 URL 或旧轨迹的 dataURL；端内查看，不跳系统浏览器
    var viewerPath = ""
    var viewerName = ""
    var viewerOpen = false
    var planText = ""
    var fileQuery = ""
    var fileResults: [J] = []
    var previewData: Data?
    var changes: [J] = []
    var changesMeta: J?
    var changesLoading = false
    var changePath: String?
    var changeBefore: String?
    var changeAfter: String?
    var cpDiffPath: String?
    var cpDiffBefore: String?
    var cpDiffAfter: String?
    var shots: [J] = []
    var shotName: String?
    var shotImage: NSImage?
    // 改动范围：-1=本轮（工作区 vs HEAD），>=0 指向 turnHistory 下标
    var chgScope = -1
    /// 每次从外部指定要看的文件都递增：同一路径重复点击也要重新滚动定位
    var chgScrollTick = 0
    // 本轮概览浮层开关；allDetail 全局覆盖步骤卡展开态（展开/收起全部明细）
    var turnSummaryOpen = false
    var allDetail: Bool?
    /// 概览浮层实测高度（向上弹出时偏移用）
    var turnSummaryPopH: CGFloat = 0
    var trayScopes: [String: String] = [:]
    // 提问卡草稿：request_id → 每题已选标签 / 其他自由文本
    var askPicks: [String: [Set<String>]] = [:]
    var askOther: [String: [String]] = [:]
    var editingQueueID: String?
    var queueDraft = ""
    // composer 勾选（与 Web 同款「隔离/插话」）：插话→priority=HIGH；隔离→新会话用 worktree
    var steer = false
    var iso = false
    // 斜杠命令补全：选中项与 Esc 关闭标记（输入变化时复位）
    var sugIdx = 0
    var sugDismissed = false
    // 事件流贴底跟随：上翻解除，发送/切换会话重新吸底（由 NSScrollView 真实滚动驱动）
    var tlFollow = true
    // 手动重绘代次：递增即整段重建时间线（空白时兜底恢复）
    var repaintEpoch = 0
    var monitorTasks: [J] = []
    var monitorTeams: [J] = []
    var monitorNote = ""
    // 设置管理
    var mgModels: [J] = []
    var mgKeyDir = ""
    var mgMCP: [J] = []
    var mgMCPMeta = ""
    var mgSkills: [J] = []
    var mgResident = ""
    var modelFormOpen = false
    var modelEditing: String?
    var mDraftName = ""
    var mDraftURL = ""
    var mDraftWin = ""
    var mDraftEnv = ""
    var mDraftVis = false
    var mcpFormOpen = false
    var mcpEditing: String?
    var pDraftName = ""
    var pDraftCmd = ""
    var pDraftArgs = ""
    var pDraftURL = ""
    var pDraftEnv = ""
    var pDraftDis = false
    // 诊断面板（用量 / 索引 / 百科 / LSP / auto 路由）
    var diagUsage = J(nil)
    var diagIndex = J(nil)
    var diagWiki = J(nil)
    var diagLsp = J(nil)
    var diagAuto = J(nil)
    var diagNote = ""
    var diagLoading = false
    var diagRebuilding = false
    // embedding 配置草稿（设置 → 管理）
    var embModel = ""
    var embBaseURL = ""
    var embKeyEnv = ""
    var embBatchSize = ""
}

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
    /// 待办步骤（B/S S.todos，events:todos）
    var turnSteps: [TurnStep] = []
    /// 任务台账（B/S S.tasks，全量、跨轮持久化；events:tasks/快照）
    var tasks: [TurnStep] = []
    /// 本轮起始轮次（B/S S.turnStartRound）：概览只展示 updated_round 大于它的台账条目
    var turnStartRound: Int? = nil
    /// 「本轮概览」用的任务子集（B/S turnScopedTasks）
    var turnTasks: [TurnStep] = []
    static let debugEvents = ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1"
    private static let notifyNames: Set<String> = ["permission_ask", "permission_result", "question_ask",
                                                  "cost_notice", "error", "result"]
    var turnFiles: [TurnFile] = []
    var turnHistory: [TurnChangeSet] = []
    var approvals: [Approval] = []
    /// 后端快照/轮询确认仍在待审批的 request_id：回放的历史 permission_ask 只按此集合恢复
    private var pendingApprovalIDs: Set<String> = []
    /// 后端确认仍在等待作答的 request_id：回放的历史 question_ask 只按此集合开放交互
    private var pendingQuestionIDs: Set<String> = []
    /// 提问卡提交中/已提交：按钮立即置灰，避免重复 POST 与结果回显前的状态回退
    private var askSubmitting: Set<String> = []
    private var askSubmitted: Set<String> = []
    /// AskUserQuestion 的 tool_use_id：对应 tool_call/tool_result 不再重复成行
    private var askToolIDs: Set<String> = []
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

    private var stream: EventStream?
    private var pollTask: Task<Void, Never>?
    /// 窗口可见性由 AppDelegate 注入：不可见/被遮挡时事件先入队，恢复可见后一次性补齐，
    /// 避免后台期间每批都触发布局
    var uiVisibleProvider: () -> Bool = { true }
    private var pendingBatches: [(sid: String, events: [(String, J)])] = []
    private var pendingEventsCount = 0
    private let pendingLimit = 30_000
    private var keyMonitor: Any?
    private var sugApplied = false
    private let maxDetail = 4000
    private var lastThinkingID: String?
    /// 子代理卡 id → 时间线下标：回放时 subagent_progress 高达十几万条，避免每条线性扫描
    private var subIdx: [String: Int] = [:]
    /// 本轮压缩聚合行的下标（对应 B/S compactAgg）：跨过工具行继续合并，user_message/result 收口
    private var compactAggIndex: Int?
    /// queue_changed/result 触发的快照刷新去抖：回放期间不逐条打后端
    private var refreshDebounce: Task<Void, Never>?
    /// 后端重启后把已选会话拉回内存的去重标记，避免轮询并发重复 /reload
    private var revivingSelected = false
    /// 启动自动选会话只做一次：用户没点之前不因为轮询把列表首项又拉起来
    private var autoPickDone = false
    /// 整段回放时服务端 replay_notice 给出的总帧数；用于跳过注定被时间线截断的头部历史
    private var replayTotal = 0
    private var replaySeen = 0
    /// 时间线本地快照：select 时异步读取，读到即上屏；每次整段回放开始（replay_notice）作废
    private var cacheToken = UUID()
    private var cacheSaveTask: Task<Void, Never>?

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
        if let id = selectedID, !timeline.isEmpty {
            TimelineCache.saveNow(makeCacheSnapshot(), sessionID: id)
        }
        if let keyMonitor { NSEvent.removeMonitor(keyMonitor); self.keyMonitor = nil }
    }

    private func makeCacheSnapshot() -> TimelineCache.Snapshot {
        TimelineCache.Snapshot(items: timeline, lastEventID: stream?.cacheResumeID,
                               budget: liveBudget, cumRounds: liveCumRounds,
                               turnStartRound: turnStartRound, compactAggIndex: compactAggIndex,
                               savedAt: Date(), turnFiles: turnFiles, turnSteps: turnSteps,
                               turnTasks: turnTasks, turnHistory: turnHistory)
    }

    /// 时间线变化后延迟落盘：回放/流式期间不反复写大文件，静止 1.5s 再写一次
    private func scheduleCacheSave(_ id: String) {
        guard !timeline.isEmpty else { return }
        cacheSaveTask?.cancel()
        let token = cacheToken
        cacheSaveTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let self, !Task.isCancelled,
                  self.selectedID == id, self.cacheToken == token else { return }
            TimelineCache.saveAsync(self.makeCacheSnapshot(), sessionID: id)
        }
    }

    private func startPolling() {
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
            live = pinnedFirst(j["live"].array.map(SessionInfo.from))
            persisted = pinnedFirst(j["persisted"].array.map(SessionInfo.from))
            archived = pinnedFirst(j["archived"].array.map(SessionInfo.from))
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
    private func defaultSessionPick() -> (id: String, isLive: Bool)? {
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

    private func openPersistedDefault(_ id: String) async {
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

    // MARK: 选中会话

    func clearTimeline() {
        timeline = []
        subIdx = [:]
        compactAggIndex = nil
    }

    /// 切换会话时清空右栏的会话级数据，避免旧会话的文件预览/改动/截图/监控残留。
    /// 新数据由右侧面板按 selectedID 重新加载。
    private func resetSessionPanels() {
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
            approvals = []
            pendingQuestionIDs = []
            askSubmitting = []
            askSubmitted = []
            askToolIDs = []
            ui.askPicks = [:]
            ui.askOther = [:]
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
        timeline = []
        subIdx = [:]
        compactAggIndex = nil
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
                    self.timeline = snap.items
                    self.rebuildTimelineIndexes(compact: snap.compactAggIndex)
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
    private func rebuildTimelineIndexes(compact: Int?) {
        subIdx = [:]
        for (i, it) in timeline.enumerated() {
            if let sid = it.subID { subIdx[sid] = i }
        }
        compactAggIndex = compact
    }

    /// 重建选中会话的 SSE 连接（select 与后端重启后的恢复共用）。
    /// 不带 resumeFrom 等价于 from=0：服务端从轨迹文件整段回放。
    private func startStream(_ id: String, resumeFrom: String? = nil) {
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
    private static let replayStateNames: Set<String> = [
        "result", "permission_ask", "permission_result", "question_ask", "question_result",
        "tasks", "todos", "budget",
        "user_message", "queue_changed", "error", "cost_notice", "phase", "session_start",
        "model_switch", "plan_approved", "compressed", "compacting", "checkpoint_reverted",
        "worktree", "hello", "replay_notice",
    ]

    /// 保留窗口按帧数算：一条时间线行平均要吃掉 2~2.5 帧（budget/queue/tool_result 等），
    /// 取 3 倍 maxTimeline 才能填满裁剪后的 2000 行回滚空间。
    private var replayCutoff: Int { replayTotal > 0 ? max(0, replayTotal - maxTimeline * 3) : 0 }

    private func applyBatch(_ batch: [(String, J)], sessionID id: String) {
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
                // 服务端走整段回放：本地快照已不可续（轨迹被重写/缓存过期），丢弃缓存重建
                cacheToken = UUID()
                if !timeline.isEmpty { clearTimeline() }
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

    private func enqueuePending(_ batch: [(String, J)], sessionID id: String) {
        pendingBatches.append((id, batch))
        pendingEventsCount += batch.count
        // 防御无界增长：丢最旧的批，保留最近状态（时间线本身也按 maxTimeline 截断）
        while pendingEventsCount > pendingLimit, pendingBatches.count > 1 {
            pendingEventsCount -= pendingBatches.removeFirst().events.count
        }
        Trace.log("ui_defer \(batch.count) pending=\(pendingEventsCount)")
    }

    private func drainPending(force: Bool = false) {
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

    private func clearPending() {
        pendingBatches.removeAll()
        pendingEventsCount = 0
    }

    /// queue_changed/result 触发的刷新去抖：回放期间上百条事件只打一次后端
    private func scheduleRefresh(_ id: String) {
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
            snapshot = s
            // B/S syncSnapshot：台账快照是跨轮全量，按 turn_start_round 过滤后再给本轮概览
            if let tr = s["turn_start_round"].int { turnStartRound = tr }
            // 本轮变更文件由后端按轨迹固化清单（path/kind，不含行数）：
            // 快照刷新不能把本轮已带的正文冲掉，行数由正文现算
            let tf = Self.fileList(s["turn_files"])
            if !tf.isEmpty {
                let prev = Dictionary(turnFiles.map { ($0.path, $0) }, uniquingKeysWith: { a, _ in a })
                turnFiles = tf.map { f in
                    var g = f
                    if let old = prev[f.path] {
                        g.before = old.before ?? g.before
                        g.after = old.after ?? g.after
                        if g.kind.isEmpty { g.kind = old.kind }
                    }
                    Self.recount(&g)
                    return g
                }
            }
            let rows = s["tasks"].array
            if !rows.isEmpty {
                tasks = rows.map { TurnStep(status: $0["status"].text, text: $0["content"].text,
                                            updatedRound: $0["updated_round"].intOr(0),
                                            createdRound: $0["created_round"].intOr(0)) }
                    .filter { !$0.text.isEmpty }
                // 快照给不出本轮条目时不覆盖本地恢复值：后端重启后一轮也可能确实没有台账更新
                let scoped = scopedTasks
                if !scoped.isEmpty { turnTasks = scoped }
            }
        } catch { if !quiet { failure = error.localizedDescription } }
    }

    func refreshApprovals(_ id: String, quiet: Bool = false) async {
        do {
            let rows = try await backend.approvals(id)
            let pending = rows.filter { $0["status"].text == "pending" }
            pendingApprovalIDs = Set(pending.map { $0["request_id"].text })
            approvals = pending.map(Approval.from)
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
                if let i = timeline.lastIndex(where: {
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
    private func handleSuggestKey(_ ev: NSEvent) -> Bool {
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

    // MARK: 事件流

    private func handle(event name: String, payload p: J, sessionID id: String) {
        guard id == selectedID else { return }
        // 尾段续发的通知不渲染（缓存已经在屏，插入提示行反而打断）
        if name == "replay_notice", p["tail"].boolOr() { return }
        // queue_changed 只是队列状态通知：与 B/S 一致，不进时间线，避免刷屏
        // hello 每次连接都会下发且不落盘：进时间线会随缓存逐次启动累积「事件流已连接」行
        if name != "queue_changed" && name != "hello" && name != "session_gone" {
            appendTimeline(name, p)
        }
        switch name {
        case "permission_ask":
            let a = Approval.from(p)
            // 回放的历史 permission_ask 不代表仍在待审批：只认快照/轮询给出的 pending 集合（B/S 同款）
            let replayed = p["replayed"].boolOr()
            if replayed, !pendingApprovalIDs.contains(a.id) { break }
            pendingApprovalIDs.insert(a.id)
            if !approvals.contains(where: { $0.id == a.id }) { approvals.append(a) }
            if !replayed, notifyOnApproval {
                Notifier.shared.approval(
                    sessionID: id, requestID: a.id,
                    title: "待审批 · \(a.tool)",
                    body: a.reason.isEmpty ? a.command : "\(a.reason)\n\(a.command)")
            }
        case "permission_result":
            let rid = p["request_id"].text
            approvals.removeAll { $0.id == rid }
            pendingApprovalIDs.remove(rid)
            Notifier.shared.clearApproval(sessionID: id, requestID: rid)
        case "question_ask":
            let qid = p["request_id"].text
            guard !qid.isEmpty else { break }
            // 历史回放的提问不代表仍在等待：只认 GET/实时结果给出的 pending 集合（与审批同款）
            let replayedQ = p["replayed"].boolOr()
            if replayedQ {
                if pendingQuestionIDs.contains(qid) { askSubmitted.remove(qid) }
                break
            }
            pendingQuestionIDs.insert(qid)
            askSubmitting.remove(qid)
            askSubmitted.remove(qid)
            if notifyOnApproval {
                let first = p["questions"].array.first?["question"].text ?? ""
                Notifier.shared.info(title: "需要你拍板", body: first)
            }
        case "question_result":
            let qid = p["request_id"].text
            pendingQuestionIDs.remove(qid)
            askSubmitting.remove(qid)
            askSubmitted.remove(qid)
        case "cost_notice":
            if notifyOnCost {
                Notifier.shared.info(title: "成本提醒", body: p["message"].text.isEmpty ? p["note"].text : p["message"].text)
            }
        case "model_switch":
            break
        case "error":
            let msg = p["message"].text.isEmpty ? p["error"].text : p["message"].text
            Notifier.shared.failure(sessionID: id, title: "会话出错", body: msg)
        case "result":
            let status = p["status"].text
            if status != "success" {
                Notifier.shared.failure(sessionID: id, title: "本轮未完成（\(status)）",
                                        body: p["stop_reason"].text)
            }
            if snapshot?["mode"].text == "PLAN", status != "failed",
               !p["final_text"].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                ui.planText = p["final_text"].text
            }
            // 轮末把本轮变更固化成历史范围，供改动面板切换（对应 B/S turnChanges）
            // result 事件的 rounds=会话绝对轮次、turn_rounds=本轮轮数，回放与直播同源
            // changed_files 是服务端按轮固化的清单成员（path/kind），不含行数；
            // 合并时保留本轮工具结果已带的 before/after，行数由正文现算，列表与详情同源
            if let auth = Self.turnFiles(from: p) {
                let prev = Dictionary(turnFiles.map { ($0.path, $0) }, uniquingKeysWith: { a, _ in a })
                turnFiles = auth.map { f in
                    var g = f
                    if let old = prev[f.path] {
                        g.before = old.before ?? g.before
                        g.after = old.after ?? g.after
                    }
                    Self.recount(&g)
                    return g
                }
                if let idx = timeline.lastIndex(where: { $0.event == "result" }) {
                    timeline[idx].turnFilesSnap = turnFiles
                }
            }
            if !turnFiles.isEmpty {
                let df = DateFormatter()
                df.dateFormat = "HH:mm"
                turnHistory.insert(TurnChangeSet(time: df.string(from: Date()),
                                                 rounds: p["turn_rounds"].intOr(0),
                                                 endRound: p["rounds"].intOr(snapshot?["rounds"].intOr(0) ?? 0),
                                                 files: turnFiles), at: 0)
                if turnHistory.count > 30 { turnHistory.removeLast() }
            }
            if !(ui.chgScope == -2 && ui.changesMeta?["is_repo"].boolOr() == false) { ui.chgScope = -1 }
            scheduleRefresh(id)
        case "queue_changed":
            scheduleRefresh(id)
        case "budget":
            // 每轮开始下发：头部上下文条/轮次/累计即时更新，和 B/S paintBudget 一致
            liveBudget = p
            if let r = p["rounds"].int { liveCumRounds = r }
            // 每轮都校准「本轮任务」窗口：本轮若没有 TaskUpdate，只能靠 budget 把起点翻到新轮
            if let tr = p["turn_start_round"].int, tr != turnStartRound {
                turnStartRound = tr
                turnTasks = scopedTasks
            }
            if Self.debugEvents {
                print("[hdr] budget turn=\(p["turn_rounds"].intOr(0))/\(p["max_rounds"].intOr(0)) rounds=\(p["rounds"].int ?? -1)")
            }
        case "plan_approved":
            ui.planText = ""
        case "compressed", "compacting", "checkpoint_reverted", "worktree":
            break
        case "todos":
            let arr = p["todos"].array.isEmpty ? p.array : p["todos"].array
            if Self.debugEvents, let f = arr.first {
                print("[dbg] todos rows=\(arr.count) pkeys=\(p.keys.joined(separator: ",")) firstKeys=\(f.keys.joined(separator: ",")) c0=[\(f["content"].text.prefix(24))]")
            }
            turnSteps = Self.steps(from: arr)
        case "tasks":
            // 台账字段是 content/status；dropped 保留在清单里（⊘ 划线），计数时排除
            let all = p["tasks"].array
            if Self.debugEvents, let f = all.first {
                print("[dbg] tasks rows=\(all.count) empties=\(all.filter { $0["content"].text.isEmpty }.count) pkeys=\(p.keys.joined(separator: ",")) firstKeys=\(f.keys.joined(separator: ",")) c0=[\(f["content"].text.prefix(24))]")
            }
            if let tr = p["turn_start_round"].int { turnStartRound = tr }
            tasks = all.map { TurnStep(status: $0["status"].text, text: $0["content"].text,
                                       updatedRound: $0["updated_round"].intOr(0),
                                       createdRound: $0["created_round"].intOr(0)) }
                .filter { !$0.text.isEmpty }
            turnTasks = scopedTasks
        case "tool_result":
            // change（before/after）挂在 tool_result 上，不在 tool_call
            let ch = p["change"]
            if ch.exists, !ch["path"].text.isEmpty {
                let path = ch["path"].text
                let kind = ch["kind"].text
                if let i = turnFiles.firstIndex(where: { $0.path == path }) {
                    // 累计本轮首写前 → 末写后；行数每次按这对正文现算，与详情同一份 diff
                    if turnFiles[i].before == nil { turnFiles[i].before = ch["before"].string }
                    turnFiles[i].after = ch["after"].string ?? turnFiles[i].after
                    if !kind.isEmpty { turnFiles[i].kind = kind }
                    Self.recount(&turnFiles[i])
                } else {
                    var f = TurnFile(path: path, add: 0, del: 0,
                                     before: ch["before"].string, after: ch["after"].string,
                                     kind: kind)
                    Self.recount(&f)
                    turnFiles.append(f)
                }
            }
        case "user_message":
            // B/S：queued 只进队列；steered 是同一轮内的插话，都不开启新轮
            guard !p["queued"].boolOr(), !p["steered"].boolOr() else { break }
            turnSteps = []
            turnTasks = []
            turnStartRound = nil
            turnFiles = []
            ui.turnSummaryOpen = false
            ui.allDetail = nil
        default:
            break
        }
    }

    private static func steps(from rows: [J]) -> [TurnStep] {
        rows.map { TurnStep(status: $0["status"].text,
                            text: $0["content"].text.isEmpty ? $0["title"].text : $0["content"].text) }
    }

    /// result / 快照里的文件清单（path/kind）：行数已不随清单下发，由正文现算
    private static func turnFiles(from p: J) -> [TurnFile]? {
        guard p["changed_files"].exists else { return nil }
        return fileList(p["changed_files"])
    }

    private static func fileList(_ j: J) -> [TurnFile] {
        j.array.compactMap { f in
            let path = f["path"].text
            guard !path.isEmpty else { return nil }
            let kind = f["kind"].text
            return TurnFile(path: path, add: 0, del: 0,
                            before: kind == "created" ? "" : nil, after: nil, kind: kind)
        }
    }

    /// 清单行数 = 详情头部同一份 diff 的结果：有正文就现算，两处不可能不一致。
    /// 没有正文（重启后仅剩服务端清单）时保持 add/del 不变，由视图按 hasStat 隐藏
    private static func recount(_ f: inout TurnFile) {
        guard let b = f.before, let a = f.after else { return }
        let c = DiffViewer.counts(b, a)
        f.add = c.add
        f.del = c.del
    }

    private func appendTimeline(_ name: String, _ p: J) {
        // 历史回放：服务端把整段思考随 assistant message 落盘（thinking/thinking_ms），
        // 先补一条已结束的「已思考」行，顺序与实时流一致（思考在工具调用之前）
        if name == "message", p["role"].text == "assistant",
           let t = TimelineItem.replayThinking(fromMessage: p, maxDetail: maxDetail) {
            timeline.append(t)
        }
        // AskUserQuestion 已由提问卡呈现：对应工具调用/结果不再重复成行
        if name == "tool_call",
           (p["name"].text.isEmpty ? p["tool"].text : p["name"].text) == "AskUserQuestion" {
            if let tuid = p["tool_use_id"].string, !tuid.isEmpty { askToolIDs.insert(tuid) }
            return
        }
        if name == "tool_result", let tuid = p["tool_use_id"].string, !tuid.isEmpty,
           askToolIDs.remove(tuid) != nil { return }
        if name == "question_ask" {
            let qid = p["request_id"].text
            // 重连/续传可能重复下发同一提问：只建一张卡
            if qid.isEmpty || timeline.contains(where: {
                $0.event == "question_ask" && $0.payload["request_id"].text == qid
            }) { return }
        }
        if name == "question_result" {
            let qid = p["request_id"].text
            // 结果原地回写到提问卡；卡已被缓存裁掉时不再补行
            if let i = timeline.lastIndex(where: {
                $0.event == "question_ask" && $0.payload["request_id"].text == qid
            }) {
                timeline[i].askResult = p
                timeline[i].resulted = true
            }
            return
        }
        // 旧轨迹的「你」行没有 images（当时未落附件）：message(user) 记录里的 dataURL 补到该行。
        // 按正文对齐：steered 消息的 message 记录先于 user_message 落盘，错配会挂到上一轮。
        if name == "message", p["role"].text == "user", !p["images"].array.isEmpty,
           let i = timeline.lastIndex(where: {
               $0.event == "user_message" && $0.payload["images"].array.isEmpty
                   && $0.fallbackImages.isEmpty && $0.payload["text"].text == p["content"].text
           }) {
            timeline[i].fallbackImages = p["images"].array
        }
        guard var item = TimelineItem.from(event: name, payload: p, maxDetail: maxDetail) else { return }
        if name == "result" { item.turnFilesSnap = turnFiles }
        // 思考是逐字推的：同一条消息的 delta 合并成一行，否则时间线全是碎片
        if name == "thinking", let mid = p["message_id"].text.isEmpty ? nil : p["message_id"].string,
           lastThinkingID == mid, var last = timeline.last {
            last.detail = TimelineItem.clip(last.detail + item.detail, 600)
            last.fullText += item.payload["delta"].text.isEmpty ? item.payload["content"].text : item.payload["delta"].text
            // 流式期间不置 endedAt：下一个非思考事件到达时才收口（对应 B/S closeThinking），
            // 否则思考刚开始就被标成「已思考」，永远看不到「思考中…」
            timeline[timeline.count - 1] = last
            return
        }
        // 与 B/S errAgg 同款：同签名错误连续到达合并进最后一张错误卡并累计 ×N，避免刷屏
        if name == "error", var last = timeline.last, last.event == "error",
           last.endedAt == nil, TimelineItem.errorSig(last.payload) == TimelineItem.errorSig(item.payload) {
            last.mergeCount += 1
            last.payload = item.payload
            last.detail = item.detail
            last.fullText = item.fullText
            last.level = item.level
            last.ts = Date()
            timeline[timeline.count - 1] = last
            return
        }
        lastThinkingID = name == "thinking" ? p["message_id"].string : nil
        if let last = timeline.last, last.endedAt == nil,
           last.event == "thinking" || last.event == "error" {
            timeline[timeline.count - 1].endedAt = Date()
        }
        // 新一轮/一轮收口：压缩聚合断点
        if (name == "user_message" && !p["queued"].boolOr()) || name == "result" {
            compactAggIndex = nil
        }
        // 与 B/S compactAgg 同款：同一轮内的 compressed 合并成一行 ×N。
        // B/S 把压缩行挂在轮次容器外，工具卡/助手消息进不了 stream 末位，所以整轮都能合并；
        // 原生时间线是平铺的，按聚合行下标合并，跨过中间的工具行，到 user_message/result 才收口。
        let isCompact = name == "compressed"
        if isCompact {
            let cb = item.payload["before_tokens"].intOr(0)
            let ca = item.payload["after_tokens"].intOr(0)
            let k = TimelineItem.kindLabel(item.payload["kind"].text)
            if let idx = compactAggIndex, idx < timeline.count, timeline[idx].event == "compressed" {
                var last = timeline[idx]
                last.mergeCount += 1
                last.aggSaved += max(0, cb - ca)
                if !k.isEmpty && !last.aggKinds.contains(k) { last.aggKinds.append(k) }
                last.payload = item.payload
                last.title = TimelineItem.compactOutcomeText(count: last.mergeCount, saved: last.aggSaved,
                                                             kinds: last.aggKinds, p: item.payload)
                // 摘要只保留最新一条；告警一旦出现就维持告警色（B/S a.warn 同样只升不降）
                if !item.detail.isEmpty {
                    last.detail = item.detail
                    last.fullText = item.fullText
                }
                if item.level == .warn { last.level = .warn }
                last.ts = Date()
                timeline[idx] = last
                return
            }
            item.aggSaved = max(0, cb - ca)
            item.aggKinds = k.isEmpty ? [] : [k]
        }
        // 与 B/S 一致：tool_result 不单独成卡，回写进对应的 tool_call 卡（按 tool_use_id 配对）
        if name == "tool_result" {
            let tuid = p["tool_use_id"].text
            let idx = timeline.lastIndex(where: { $0.event == "tool_call" && !$0.resulted
                && (tuid.isEmpty || $0.toolUseID == nil || $0.toolUseID == tuid) })
                ?? timeline.lastIndex(where: { $0.event == "tool_call" && !$0.resulted })
            if let i = idx {
                var it = timeline[i]
                TimelineItem.applyResult(&it, p)
                timeline[i] = it
                return
            }
        }
        // 子代理心跳按 task_id 聚合成一张可更新卡（对应 B/S paintSubAgent）
        if name.hasPrefix("subagent_"), !p["task_id"].text.isEmpty {
            let tid = p["task_id"].text
            var idx = subIdx[tid].flatMap { i in
                i < timeline.count && timeline[i].subID == tid ? i : nil
            }
            if idx == nil { idx = timeline.lastIndex(where: { $0.subID == tid }) }
            if let i = idx {
                subIdx[tid] = i
                var it = timeline[i]
                it.level = item.level
                it.icon = item.icon
                it.title = item.title
                it.detail = item.detail
                it.payload = item.payload
                it.resulted = name == "subagent_done"
                timeline[i] = it
                return
            }
        }
        item.detail = TimelineItem.clip(item.detail, maxDetail)
        timeline.append(item)
        if isCompact { compactAggIndex = timeline.count - 1 }
        if let sid = item.subID { subIdx[sid] = timeline.count - 1 }
        // 超限按批裁剪：逐条 removeFirst 会把回放拖成 O(n²)
        if timeline.count > maxTimeline + 300 {
            let drop = timeline.count - maxTimeline
            timeline.removeFirst(drop)
            subIdx = subIdx.compactMapValues { $0 >= drop ? $0 - drop : nil }
            if let ci = compactAggIndex { compactAggIndex = ci >= drop ? ci - drop : nil }
        }
    }

    // MARK: 交互

    func send() async {
        let raw = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let images = ui.pendingImages.map(\.dataURL)
        guard !raw.isEmpty || !images.isEmpty else { return }
        let text = raw.isEmpty ? "（见附图）" : raw
        // 与 Web 同款：无会话时直接发送即新建会话，「隔离」勾选决定是否用独立 worktree
        if selectedID == nil {
            var ws = ui.newWorkspace
            if ws.isEmpty { ws = live.first?.workspace ?? "" }
            guard !ws.isEmpty else { failure = "先选一个工作区"; return }
            await createSession(workspace: ws, mode: ui.newMode, model: ui.newModel,
                                isolation: ui.iso ? "worktree" : nil)
        }
        guard let id = selectedID else { return }
        input = ""
        ui.pendingImages = []
        ui.tlFollow = true
        sending = true
        defer { sending = false }
        do {
            if text.hasPrefix("/") {
                _ = try await backend.slash(id, input: text)
            } else {
                _ = try await backend.message(id, text: text,
                                              priority: ui.steer ? "HIGH" : "NORMAL", images: images)
            }
            await loadSnapshot(id)
        } catch {
            failure = error.localizedDescription
        }
    }

    func interrupt() async {
        guard let id = selectedID else { return }
        do { _ = try await backend.interrupt(id) } catch { failure = error.localizedDescription }
    }

    func renameSession(_ id: String, _ title: String) async {
        do { _ = try await backend.setTitle(id, title: title); await refreshSessions() }
        catch { failure = error.localizedDescription }
    }

    func setMeta(_ id: String, _ body: [String: Any]) async {
        do { _ = try await backend.meta(id, body: body); await refreshSessions() }
        catch { failure = error.localizedDescription }
    }

    func promote(queueID: String) async {
        guard let id = selectedID else { return }
        do { _ = try await backend.promoteQueued(id, queueID: queueID); await loadSnapshot(id) }
        catch { failure = error.localizedDescription }
    }

    func dropQueue(queueID: String) async {
        guard let id = selectedID else { return }
        do { _ = try await backend.dropQueued(id, queueID: queueID); await loadSnapshot(id) }
        catch { failure = error.localizedDescription }
    }

    func approvePlan() async {
        guard let id = selectedID else { return }
        do {
            _ = try await backend.planApprove(id, body: [:])
            ui.planText = ""
            await loadSnapshot(id)
            await refreshSessions()
        } catch { failure = error.localizedDescription }
    }

    func commit(message: String, push: Bool) async {
        guard let id = selectedID else { return }
        let files = ui.changes.compactMap { $0["path"].string }
        do {
            _ = try await backend.gitCommit(id, body: ["files": files, "message": message, "push": push])
            await loadGitDiff()
        } catch { failure = error.localizedDescription }
    }

    func mergeWorktree() async {
        guard let id = selectedID else { return }
        do { _ = try await backend.worktreeMerge(id); await loadGitDiff(); await loadSnapshot(id) }
        catch { failure = error.localizedDescription }
    }

    func discardWorktree() async {
        guard let id = selectedID else { return }
        do {
            _ = try await backend.worktreeDiscard(id, body: ["force": true])
            await loadGitDiff(); await loadSnapshot(id)
        } catch { failure = error.localizedDescription }
    }

    func searchFiles(_ q: String) async {
        guard let id = selectedID, !q.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        do {
            let j = try await backend.fileSearch(id, q: q)
            ui.fileResults = j["results"].array.isEmpty ? j.array : j["results"].array
        } catch { failure = error.localizedDescription }
    }

    func exportTrajectoryData(_ id: String) async throws -> Data {
        let j = try await backend.exportTrajectory(id)
        return try JSONSerialization.data(withJSONObject: j.raw ?? NSNull(),
                                          options: [.prettyPrinted, .sortedKeys])
    }

    private func pinnedFirst(_ xs: [SessionInfo]) -> [SessionInfo] {
        xs.filter(\.pinned) + xs.filter { !$0.pinned }
    }

    func decide(requestID: String, decision: String, scope: String, reason: String? = nil) async {
        guard let id = selectedID else { return }
        await decide(sessionID: id, requestID: requestID, decision: decision, scope: scope, reason: reason)
    }

    func decide(sessionID id: String, requestID: String, decision: String, scope: String, reason: String? = nil) async {
        do {
            _ = try await backend.decide(id, requestID: requestID, decision: decision, scope: scope)
            approvals.removeAll { $0.id == requestID }
            pendingApprovalIDs.remove(requestID)
            Notifier.shared.clearApproval(sessionID: id, requestID: requestID)
            await loadSnapshot(id)
            await refreshSessions()
        } catch {
            failure = error.localizedDescription
        }
    }

    func createSession(workspace: String, mode: String, model: String, isolation: String?) async {
        do {
            let j = try await backend.createSession(workspace: workspace, mode: mode, model: model, isolation: isolation)
            let id = j["session_id"].text
            await refreshSessions()
            if !id.isEmpty { select(id) }
        } catch {
            failure = error.localizedDescription
        }
    }

    func archiveCurrent() async {
        guard let id = selectedID else { return }
        do { _ = try await backend.archive(id) } catch { failure = error.localizedDescription }
        select(nil)
        await refreshSessions()
    }

    func deleteSession(_ id: String) async {
        do { _ = try await backend.deleteSession(id) } catch { failure = error.localizedDescription }
        if selectedID == id { select(nil) }
        await refreshSessions()
    }

    /// 加载历史会话：POST /reload 让原 id 重新变 live，再选中续看时间线
    func loadSession(_ id: String) async {
        do {
            _ = try await backend.reload(id)
            await refreshSessions()
            if selectedID == id { await loadSnapshot(id) } else { select(id) }
        } catch {
            failure = error.localizedDescription
        }
    }

    func archiveSession(_ id: String) async {
        do { _ = try await backend.archive(id) } catch { failure = error.localizedDescription }
        if selectedID == id { select(nil) }
        await refreshSessions()
    }

    /// 永久删除归档，不可恢复
    func deleteArchived(_ id: String) async {
        do { _ = try await backend.deleteArchive(id) } catch { failure = error.localizedDescription }
        if selectedID == id { select(nil) }
        await refreshSessions()
    }

    func resumeSession(_ id: String) async {
        do {
            let j = try await backend.resume(sourceID: id, body: [:])
            let nid = j["session_id"].text
            await refreshSessions()
            if !nid.isEmpty { select(nid) }
        } catch {
            failure = error.localizedDescription
        }
    }

    func loadCheckpoints() async {
        guard let id = selectedID else { return }
        do {
            let rows = (try await backend.checkpoints(id))["checkpoints"].array
            guard selectedID == id else { return }
            checkpoints = rows
        } catch {
            guard selectedID == id else { return }
            failure = error.localizedDescription
        }
    }

    func revert(round: Int) async {
        guard let id = selectedID else { return }
        do {
            _ = try await backend.revert(id, round: round)
            await loadCheckpoints()
        } catch { failure = error.localizedDescription }
    }

    /// 全量改动：工作区 vs HEAD
    func loadGitDiff(path: String? = nil) async {
        guard let id = selectedID else { return }
        ui.changesLoading = true
        defer { if selectedID == id { ui.changesLoading = false } }
        do {
            let j = try await backend.gitDiff(id, path: path)
            guard selectedID == id else { return }
            ui.changesMeta = j
            ui.changes = j["files"].array
            // 非 git 工作区：vs HEAD 永远无结果，默认展示全部历史变更（事件快照）
            if j["is_repo"].boolOr() == false, !turnHistory.isEmpty {
                if ui.chgScope == -1 || ui.chgScope == -2 {
                    ui.chgScope = -2
                    if ui.changePath == nil, let first = allHistoryFiles.first {
                        selectAllHistoryChange(first.file, setIndex: first.set)
                    }
                }
            } else if ui.changePath == nil, let first = ui.changes.first {
                selectChange(first)
            }
        } catch {
            guard selectedID == id else { return }
            failure = error.localizedDescription
        }
    }

    func selectChange(_ f: J) {
        ui.changePath = f["path"].text
        ui.changeBefore = f["before"].string ?? ""
        ui.changeAfter = f["after"].string ?? ""
    }

    /// 本轮概览点文件：切到改动面板（本轮范围）并选中该文件的完整 diff
    /// 事件流「对比」：直接把该工具调用的写前/写后快照投喂改动面板（对应 B/S openFileDiff）
    func showItemDiff(_ it: TimelineItem) {
        let ch = it.payload["change"]
        let path = it.changePath ?? (ch.exists ? ch["path"].text : (it.filePath ?? ""))
        // 非 git 工作区（或已经在事件快照范围）里 -1 没有 diff 视图：
        // 继续留在快照范围，内容用刚投喂的本次事件写前/写后，别被空态吞掉
        let snapshotMode = ui.chgScope == -2 || ui.changesMeta?["is_repo"].boolOr() == false
        ui.chgScope = snapshotMode ? -2 : -1
        ui.tab = 3
        ui.changePath = path
        var before = it.before ?? ""
        var after = it.after ?? ""
        // B/S openFileDiff 同款 record || S.changes[path]：tool_call 配对丢失或 change 缺失时，
        // 按路径回退到本轮快照 / 历史 result 卡里的完整写前写后内容
        if before.isEmpty && after.isEmpty, !path.isEmpty {
            let rec = turnFiles.first(where: { $0.path == path })
                ?? timeline.reversed().compactMap { $0.turnFilesSnap.first(where: { $0.path == path }) }.first
            before = rec?.before ?? ""
            after = rec?.after ?? ""
        }
        ui.changeBefore = before
        ui.changeAfter = after
    }

    func openTurnFile(_ f: TurnFile) {
        ui.tab = 3
        ui.changePath = f.path
        ui.changeBefore = f.before ?? ""
        ui.changeAfter = f.after ?? ""
        Task {
            await loadGitDiff()
            if let hit = ui.changes.first(where: { $0["path"].text == f.path }) {
                // 仍在未提交改动里：留在 vs HEAD 范围并选中
                ui.chgScope = -1
                selectChange(hit)
            } else if let idx = turnHistory.firstIndex(where: { $0.files.contains { $0.path == f.path } }),
                      let hf = turnHistory[idx].files.first(where: { $0.path == f.path }) {
                // 已提交/工作区无此改动：切到包含它的那一轮事件快照，保证左侧清单里有此行可定位
                ui.chgScope = idx
                selectHistoryChange(hf)
            } else {
                // 只在结果卡清单里（无历史快照）：留在当前范围，内容用本轮快照兜底
                ui.chgScope = -1
                if (ui.changeBefore ?? "").isEmpty && (ui.changeAfter ?? "").isEmpty,
                   let it = timeline.last(where: { $0.changePath == f.path }) {
                    ui.changeBefore = it.before ?? ""
                    ui.changeAfter = it.after ?? ""
                }
            }
            ui.chgScrollTick += 1
        }
    }

    // MARK: 本轮概览（对应 B/S turnSummary 的状态口径）

    /// 最后一条用户消息之后的事件 = 本轮
    var turnItems: [TimelineItem] {
        guard let i = timeline.lastIndex(where: { $0.event == "user_message" }) else { return timeline }
        return Array(timeline[(i + 1)...])
    }
    var turnHasTools: Bool { turnItems.contains { $0.event == "tool_call" } }
    var turnFinished: Bool { turnItems.contains { $0.event == "result" } }
    var turnFailureCount: Int { turnItems.filter { $0.event == "tool_result" && $0.okFlag == false }.count }
    /// B/S：!hasTools && !tasks.length 时整条隐藏
    var turnSummaryVisible: Bool { turnHasTools || !turnTasks.isEmpty }

    /// 检查点里某个文件：写前快照 vs 当前磁盘内容
    func loadCheckpointDiff(round: Int, path: String) async {
        guard let id = selectedID else { return }
        do {
            let snap = try await backend.checkpointContent(id, round: round, path: path)
            var current = ""
            if let data = try? await backend.rawFile(id, path: path),
               let text = String(data: data, encoding: .utf8) { current = text }
            guard selectedID == id else { return }
            ui.cpDiffPath = "第 \(round) 轮之前 → 现在 · \(path)"
            ui.cpDiffBefore = snap["content"].string ?? ""
            ui.cpDiffAfter = current
        } catch {
            guard selectedID == id else { return }
            failure = error.localizedDescription
        }
    }

    /// 打开文件预览：按扩展名分流到 图片 / PDF / Markdown / 高亮代码。
    /// 失败不弹模态（与 B/S 一致）：路径可能已被重命名，按文件名检索兜底定位。
    func openFile(path: String) async {
        guard let id = selectedID else { return }
        ui.previewPath = path
        ui.previewData = nil
        ui.previewNote = ""
        let ext = (path as NSString).pathExtension.lowercased()
        do {
            if ["png", "jpg", "jpeg", "gif", "heic", "webp", "tiff", "bmp", "pdf"].contains(ext) {
                let data = try await backend.rawFile(id, path: path)
                guard selectedID == id, ui.previewPath == path else { return }
                ui.previewData = data
            } else {
                let j = try await backend.fileContent(id, path: path)
                guard selectedID == id, ui.previewPath == path else { return }
                ui.previewData = j["content"].text.data(using: .utf8)
                if j["truncated"].boolOr() {
                    ui.previewNote = "已截断：仅前 1MB（共 \(j["bytes"].text) 字节）"
                }
            }
            guard selectedID == id else { return }
            ui.previewOpenSeq += 1
        } catch {
            guard selectedID == id, ui.previewPath == path else { return }
            let msg = error.localizedDescription
            let name = (path as NSString).lastPathComponent
            if msg.contains("不存在"), name.count > 3,
               let hit = try? await backend.fileSearch(id, q: name),
               hit["entries"].array.filter({ !$0["dir"].boolOr() && $0["path"].text.hasSuffix(name) })
                   .count == 1,
               let found = hit["entries"].array.first(where: {
                   !$0["dir"].boolOr() && $0["path"].text.hasSuffix(name)
               }) {
                let rel = found["path"].text
                if rel != path {
                    await openFile(path: rel)
                    if selectedID == id, ui.previewPath == rel {
                        ui.previewNote = "原路径 \(path) 已不存在，按文件名定位到 \(rel)"
                    }
                    return
                }
            }
            ui.previewNote = "预览失败：" + msg
        }
    }

    func loadScreenshots() async {
        guard let id = selectedID else { return }
        do {
            let rows = (try await backend.screenshots(id))["screenshots"].array
            guard selectedID == id else { return }
            ui.shots = rows
            if ui.shotName == nil, let first = ui.shots.first { await openShot(first["name"].text) }
        } catch {
            guard selectedID == id else { return }
            failure = error.localizedDescription
        }
    }

    func openShot(_ name: String) async {
        guard let id = selectedID, !name.isEmpty else { return }
        ui.shotName = name
        let data = try? await backend.screenshot(id, name: name)
        guard selectedID == id, ui.shotName == name else { return }
        ui.shotImage = data.flatMap { NSImage(data: $0) }
    }

    func loadTree(path: String = "", refresh: Bool = false) async {
        guard let id = selectedID else { return }
        do {
            let next = try await backend.fileTree(id, path: path, refresh: refresh)
            guard selectedID == id else { return }
            tree = next
            ui.filePath = path
        }
        catch {
            guard selectedID == id else { return }
            failure = error.localizedDescription
        }
    }

    /// 切模式不验指纹，走 /mode 命令：settings 接口不处理 mode，升权由服务端审批链决定。
    func switchMode(_ mode: String) async {
        guard let id = selectedID else { return }
        guard ["READ_ONLY", "PLAN", "ASK", "AUTO"].contains(mode) else {
            failure = "无效模式：\(mode)"
            return
        }
        do {
            let r = try await backend.slash(id, input: "/mode \(mode)")
            if !r["ok"].boolOr(true) {
                failure = r["text"].text.isEmpty ? "切换模式失败" : r["text"].text
            }
            await loadSnapshot(id)
            await refreshSessions()
        } catch { failure = error.localizedDescription }
    }

    func switchModel(_ model: String) async {
        guard let id = selectedID else { return }
        do {
            let r = try await backend.slash(id, input: "/model \(model)")
            if !r["ok"].boolOr(true) {
                failure = r["text"].text.isEmpty ? "切换模型失败" : r["text"].text
            }
            await loadSnapshot(id)
        } catch { failure = error.localizedDescription }
    }

    func reconnectBase() async {
        let old = selectedID
        backend.reloadBase()
        select(nil)
        await refreshModels()
        await refreshSessions()
        select(old)
    }

    // MARK: 监控面板

    func refreshMonitor() async {
        let id = selectedID
        do {
            var tasks: [J] = []
            if let id { tasks = try await backend.tasks(id).array }
            let teams = try await backend.teams().array
            guard selectedID == id else { return }
            ui.monitorTasks = tasks
            ui.monitorTeams = teams
            ui.monitorNote = ""
        } catch {
            guard selectedID == id else { return }
            ui.monitorNote = error.localizedDescription
        }
    }

    func interruptSession(_ id: String) async {
        do {
            _ = try await backend.interrupt(id)
            await refreshMonitor()
            await refreshSessions()
        } catch { failure = error.localizedDescription }
    }

    // MARK: 排队消息编辑

    func saveQueueEdit(queueID: String, text: String) async {
        guard let id = selectedID else { return }
        do {
            let j = try await backend.queuedMessages(id, queueID: queueID, text: text)
            ui.editingQueueID = nil
            ui.queueDraft = ""
            if !j["updated"].boolOr(true) { notice = "该消息已开始执行或已被移除，编辑未生效" }
            await loadSnapshot(id)
        } catch { failure = error.localizedDescription }
    }

    // MARK: 设置管理（模型 / MCP / Skills）

    func loadManagement() async {
        do {
            let j = try await backend.models()
            ui.mgModels = j["models"].array
            ui.mgKeyDir = j["key_dir"].text
        } catch { failure = error.localizedDescription }
        do {
            let j = try await backend.mcp()
            ui.mgMCP = j["servers"].array
            ui.mgMCPMeta = "工具 \(j["tool_count"].text) · 懒加载 \(j["lazy"].boolOr() ? "开" : "关")"
        } catch { ui.mgMCP = []; ui.mgMCPMeta = error.localizedDescription }
        if let id = selectedID {
            do {
                let j = try await backend.skills(id)
                ui.mgSkills = j["skills"].array
                ui.mgResident = j["resident"].text
            } catch { ui.mgSkills = []; ui.mgResident = error.localizedDescription }
        } else {
            ui.mgSkills = []
            ui.mgResident = "进入会话后可查看 Skills 目录"
        }
        do {
            let emb = try await backend.globalSettings()["user"]["embedding"]
            ui.embModel = emb["model"].text
            ui.embBaseURL = emb["base_url"].text
            ui.embKeyEnv = emb["api_key_env"].text
            ui.embBatchSize = emb["batch_size"].int.map { String($0) } ?? ""
        } catch { /* 用户级设置读取失败不阻塞管理页其他内容 */ }
    }

    func saveModelDraft() async {
        let body: [String: Any] = [
            "name": ui.mDraftName.trimmingCharacters(in: .whitespaces),
            "base_url": ui.mDraftURL.trimmingCharacters(in: .whitespaces),
            "context_window": Int(ui.mDraftWin) ?? 128_000,
            "api_key_env": ui.mDraftEnv.trimmingCharacters(in: .whitespaces).isEmpty
                ? "CODEAGENT_API_KEY" : ui.mDraftEnv.trimmingCharacters(in: .whitespaces),
            "vision": ui.mDraftVis,
        ]
        do {
            let j = try await backend.upsertModel(body)
            ui.mgModels = j["models"].array
            ui.modelFormOpen = false
            ui.modelEditing = nil
            await refreshModels()
        } catch { failure = error.localizedDescription }
    }

    func deleteModelRow(_ name: String) async {
        do {
            let j = try await backend.deleteModel(name)
            ui.mgModels = j["models"].array
            await refreshModels()
        } catch { failure = error.localizedDescription }
    }

    func saveMCPCDraft() async {
        let name = ui.pDraftName.trimmingCharacters(in: .whitespaces)
        var config: [String: Any] = [:]
        let cmd = ui.pDraftCmd.trimmingCharacters(in: .whitespaces)
        if !cmd.isEmpty {
            config["command"] = cmd
            config["args"] = ui.pDraftArgs.split(separator: "\n").map { String($0).trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        } else if !ui.pDraftURL.trimmingCharacters(in: .whitespaces).isEmpty {
            config["url"] = ui.pDraftURL.trimmingCharacters(in: .whitespaces)
            config["transport"] = "streamable-http"
        } else {
            failure = "MCP 保存失败：command 与 url 必填其一"
            return
        }
        let envText = ui.pDraftEnv.trimmingCharacters(in: .whitespaces)
        if !envText.isEmpty {
            guard let d = envText.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else {
                failure = "MCP 保存失败：env 不是合法 JSON"
                return
            }
            config["env"] = obj
        }
        if ui.pDraftDis { config["disabled"] = true }
        do {
            _ = try await backend.upsertMCP(name: name, config: config)
            let j = try await backend.mcp()
            ui.mgMCP = j["servers"].array
            ui.mcpFormOpen = false
            ui.mcpEditing = nil
        } catch { failure = error.localizedDescription }
    }

    func deleteMCPRow(_ name: String) async {
        do {
            _ = try await backend.deleteMCP(name)
            let j = try await backend.mcp()
            ui.mgMCP = j["servers"].array
        } catch { failure = error.localizedDescription }
    }

    func reconnectMCPRow(_ name: String) async {
        do {
            _ = try await backend.reconnectMCP(name)
            let j = try await backend.mcp()
            ui.mgMCP = j["servers"].array
        } catch { failure = error.localizedDescription }
    }

    // MARK: 诊断（用量 / 索引 / 百科 / LSP / auto 路由）

    func loadDiagnostics() async {
        let id = selectedID
        ui.diagLoading = true
        defer { ui.diagLoading = false }
        var errors: [String] = []
        do { ui.diagUsage = try await backend.usage() } catch { errors.append("用量：\(error.localizedDescription)") }
        do { ui.diagIndex = try await backend.indexStatus(id) } catch { errors.append("索引：\(error.localizedDescription)") }
        do { ui.diagWiki = try await backend.wikiStatus(id) } catch { errors.append("百科：\(error.localizedDescription)") }
        do { ui.diagLsp = try await backend.lspStatus(id) } catch { errors.append("LSP：\(error.localizedDescription)") }
        do { ui.diagAuto = try await backend.models(id)["auto"] } catch { errors.append("路由：\(error.localizedDescription)") }
        ui.diagNote = errors.joined(separator: "；")
    }

    func rebuildIndex() async {
        guard !ui.diagRebuilding else { return }
        ui.diagRebuilding = true
        ui.diagNote = "索引重建中：远端 embedding 逐批请求，可能需要较长时间，可继续使用其他面板"
        defer { ui.diagRebuilding = false }
        do {
            let j = try await backend.indexRefresh(selectedID)
            ui.diagIndex = j
            let note = j["note"].text
            ui.diagNote = note.isEmpty ? "索引重建完成" : "索引重建完成 · \(note)"
        } catch {
            ui.diagNote = "索引重建失败：\(error.localizedDescription)"
        }
    }

    /// 保存 embedding 段（整段替换：四个字段一次写全，避免丢 batch_size）
    func saveEmbeddingDraft() async {
        let model = ui.embModel.trimmingCharacters(in: .whitespaces)
        let base = ui.embBaseURL.trimmingCharacters(in: .whitespaces)
        guard !model.isEmpty, !base.isEmpty else {
            failure = "embedding 保存失败：model 与 base_url 必填"
            return
        }
        var sec: [String: Any] = ["model": model, "base_url": base]
        let env = ui.embKeyEnv.trimmingCharacters(in: .whitespaces)
        sec["api_key_env"] = env.isEmpty ? "DASHSCOPE_API_KEY" : env
        if let n = Int(ui.embBatchSize.trimmingCharacters(in: .whitespaces)) {
            sec["batch_size"] = max(1, min(256, n))
        }
        do {
            _ = try await backend.updateGlobalSettings(["embedding": sec])
            notice = "embedding 设置已保存（重建索引后生效）"
        } catch { failure = error.localizedDescription }
    }

    // MARK: 改动范围

    /// 历史轮次的文件：先展示事件里的变更片段，再异步用写前快照拼出整份源文件对比
    func selectHistoryChange(_ f: TurnFile) {
        ui.changePath = f.path
        ui.changeBefore = f.before ?? ""
        ui.changeAfter = f.after ?? ""
        Task { await historyFullSource(f.path) }
    }

    /// 全部历史变更（事件快照）：按最近轮次优先去重合并，供非 git 工作区展示
    var allHistoryFiles: [(file: TurnFile, set: Int)] {
        var seen = Set<String>()
        var out: [(TurnFile, Int)] = []
        for (i, t) in turnHistory.enumerated() {
            for f in t.files where !seen.contains(f.path) {
                seen.insert(f.path)
                out.append((f, i))
            }
        }
        return out
    }

    /// 聚合视图里选中文件：默认留在「全部变更」范围，快照补全用所属轮次
    func selectAllHistoryChange(_ f: TurnFile, setIndex: Int) {
        ui.changePath = f.path
        ui.changeBefore = f.before ?? ""
        ui.changeAfter = f.after ?? ""
        Task { await historyFullSource(f.path, scope: setIndex) }
    }

    /// 事件快照只存变更 hunk，不含整份原文；这里按轮次区间取写前快照补全源文件
    private func historyFullSource(_ path: String, scope: Int? = nil) async {
        let idx = scope ?? ui.chgScope
        guard let id = selectedID, idx >= 0, idx < turnHistory.count else { return }
        // 本轮工具结果自带完整写前/写后正文时直接用：与清单行数同一来源，
        // 不再拿快照重构（快照会夹带 Bash 直改/后续轮次的状态，数字对不上）
        if let f = turnHistory[idx].files.first(where: { $0.path == path }),
           let b = f.before, let a = f.after, b != a {
            guard ui.changePath == path else { return }
            ui.changeBefore = b
            ui.changeAfter = a
            notice = "整份源文件对比（本轮首次写入前 → 最后一次写入后，与清单行数同源）"
            return
        }
        let endRound = turnHistory[idx].endRound
        let startRound = idx + 1 < turnHistory.count ? turnHistory[idx + 1].endRound : 0
        guard endRound > 0 else { return }
        let cps = ((try? await backend.checkpoints(id))?["checkpoints"].array ?? checkpoints)
            .filter { cp in cp["files"].array.contains { $0["path"].text == path } }
            .map { $0["round"].intOr(0) }
            .sorted()
        guard !cps.isEmpty else { return }
        // 快照正文可能是占位（写入正文被移出上下文）或缺失（新建文件写前不存在），占位视为不可用
        func realContent(_ round: Int) async -> String? {
            guard let snap = try? await backend.checkpointContent(id, round: round, path: path),
                  let c = snap["content"].string, !c.isEmpty,
                  !c.contains("已省略：写入正文不在上下文") else { return nil }
            return c
        }
        let inTurn = cps.filter { $0 > startRound && $0 <= endRound }
        guard let firstWrite = inTurn.first, let lastWrite = inTurn.last else { return }
        // before = 本轮首次写入的写前快照；新建文件写前不存在，空即正确值
        var before: String? = await realContent(firstWrite)
        if before == nil {
            if let snap = try? await backend.checkpointContent(id, round: firstWrite, path: path),
               snap["existed"].boolOr() == false {
                before = ""
            } else if let prev = cps.last(where: { $0 < firstWrite }) {
                before = await realContent(prev)
            }
        }
        // after = 本轮最后一次写入后的落盘状态：
        //   1) 本轮内后续写入的写前快照（精确，等于该次写入刚落盘的内容）；
        //   2) 本轮之后第一份快照（可能夹带两轮之间的工具外改动）；
        //   3) 只有最近一轮才用当前文件内容兜底。
        var after: String?
        if let nxt = cps.first(where: { $0 > lastWrite && $0 <= endRound }) {
            after = await realContent(nxt)
        }
        if after == nil, let later = cps.first(where: { $0 > endRound }) {
            after = await realContent(later)
        }
        if after == nil && idx == 0 {
            after = (try? await backend.fileContent(id, path: path))?["content"].string
        }
        guard ui.changePath == path else { return }
        if let b = before, let a = after, b != a {
            ui.changeBefore = b
            ui.changeAfter = a
            // 正文补全后回写行：行数随正文现算，列表与详情保持同一口径
            if let i = turnHistory[idx].files.firstIndex(where: { $0.path == path }) {
                turnHistory[idx].files[i].before = b
                turnHistory[idx].files[i].after = a
                Self.recount(&turnHistory[idx].files[i])
            }
            notice = "整份源文件对比（第 \(firstWrite) 轮写前快照 → 第 \(lastWrite) 轮写后；工具外改动也会计入）"
        } else {
            notice = "该文件写前快照正文已被省略或文件已删除，保留事件级差异"
        }
    }

    func closePreview() {
        ui.previewPath = ""
        ui.previewData = nil
        ui.previewNote = ""
        PreviewWindowManager.shared.close()
    }

    /// 智能对比：HEAD 里有基线就用 git；未入库/无基线回退最近一次写前快照
    func diffFileSmart(path: String) async {
        guard let id = selectedID else { return }
        do {
            let j = try await backend.gitDiff(id, path: path)
            let files = j["files"].array
            if let first = files.first, first["before"].exists, first["before"].raw is String {
                ui.changesMeta = j
                ui.changes = files
                ui.chgScope = -1
                selectChange(first)
                ui.tab = 3
                return
            }
            let cps = (try? await backend.checkpoints(id))?["checkpoints"].array ?? checkpoints
            for cp in cps.reversed() {
                let round = cp["round"].intOr(0)
                guard round >= 1 else { continue }
                if let snap = try? await backend.checkpointContent(id, round: round, path: path),
                   snap["content"].exists {
                    var current = ""
                    if let j = try? await backend.fileContent(id, path: path) { current = j["content"].string ?? "" }
                    ui.changePath = path
                    ui.changeBefore = snap["content"].string ?? ""
                    ui.changeAfter = current
                    ui.changesMeta = nil
                    ui.changes = []
                    ui.tab = 3
                    notice = "该文件未入库，已用第 \(round) 轮写前快照对比"
                    return
                }
            }
            if let first = files.first {
                ui.changesMeta = j
                ui.changes = files
                ui.chgScope = -1
                selectChange(first)
            } else {
                notice = "该文件相对 HEAD 无差异，也没有写前快照"
            }
            ui.tab = 3
        } catch { failure = error.localizedDescription }
    }

    var pendingCount: Int { live.reduce(0) { $0 + $1.pending } }
    var todayCost: Double { live.reduce(0.0) { $0 + $1.cost } + persisted.reduce(0.0) { $0 + $1.cost } }
}
