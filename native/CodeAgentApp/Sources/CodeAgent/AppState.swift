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
    var createdAt: Int64

    static func == (lhs: SessionInfo, rhs: SessionInfo) -> Bool {
        lhs.id == rhs.id && lhs.state == rhs.state && lhs.rounds == rhs.rounds
            && lhs.pending == rhs.pending && lhs.queued == rhs.queued && lhs.title == rhs.title
            && lhs.mode == rhs.mode && lhs.model == rhs.model && lhs.cost == rhs.cost
    }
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

    var isBash: Bool { tool == "Bash" }
    var command: String { args["command"] ?? "" }
    /// 高危形态、deny 命中、越界这类必须留意的审批。
    var isDangerous: Bool {
        reason.contains("高危") || reason.contains("deny") || reason.contains("越界")
            || reason.contains("敏感") || detail.contains("40")
    }
}

struct ModelInfo: Identifiable, Equatable {
    let id: String
    var contextWindow: Int
    var vision: Bool
    var keyConfigured: Bool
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
            cost: j["cost"]["total"].doubleOr(j["cost"].doubleOr()),
            currency: j["cost"]["display_currency"].text.isEmpty ? "CNY" : j["cost"]["display_currency"].text,
            pending: j["pending_approvals"].array.count,
            queued: j["queued"].intOr(),
            isolated: j["isolated"].boolOr(),
            createdAt: Int64(j["created_at"].doubleOr(0))
        )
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
    var onlyImportant = false
    var tab = 0
    var expanded = Set<UUID>()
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
    var baseURLDraft = ""
    var tokenDraft = ""
    var keychainAccounts: [String] = []
    var diffMode: DiffMode = .unified
    var previewPath = ""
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
    var timeline: [TimelineItem] = []
    var approvals: [Approval] = []
    var models: [ModelInfo] = []
    var checkpoints: [J] = []
    var tree: J?
    var streamState: EventStream.State = .idle
    var notice: String?
    var failure: String?
    var input: String = ""
    var sending = false
    var touchIDEnabled = true
    var notifyOnApproval = true
    var notifyOnCost = true
    var maxTimeline = 3000
    var ui = UIState()

    private var stream: EventStream?
    private var pollTask: Task<Void, Never>?
    private let maxDetail = 4000
    private var lastThinkingID: String?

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
        Task {
            await Notifier.shared.setup()
            await refreshModels()
            await refreshSessions()
            startPolling()
        }
    }

    func shutdown() {
        pollTask?.cancel()
        stream?.stop()
    }

    private func startPolling() {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                guard let self, !Task.isCancelled else { return }
                await self.refreshSessions()
                if let id = self.selectedID { await self.refreshApprovals(id) }
            }
        }
    }

    // MARK: 列表

    func refreshSessions() async {
        do {
            let j = try await backend.sessions()
            live = j["live"].array.map(SessionInfo.from)
            persisted = j["persisted"].array.map(SessionInfo.from)
            archived = j["archived"].array.map(SessionInfo.from)
            // 必须走 select()：直接赋值 selectedID 不会启动 SSE，时间线会一直是空的
            if selectedID == nil, let first = live.first?.id { select(first) }
        } catch {
            failure = error.localizedDescription
        }
    }

    func refreshModels() async {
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
            failure = error.localizedDescription
        }
    }

    // MARK: 选中会话

    func select(_ id: String?) {
        guard let id else {
            selectedID = nil
            stream?.stop()
            stream = nil
            timeline = []
            approvals = []
            return
        }
        guard id != selectedID else { return }
        selectedID = id
        timeline = []
        approvals = []
        checkpoints = []
        tree = nil
        stream?.stop()
        let s = EventStream(backend: backend, sessionID: id)
        s.onState = { [weak self] st in
            Task { @MainActor in self?.streamState = st }
        }
        s.onEvent = { [weak self] name, payload in
            Task { @MainActor in self?.handle(event: name, payload: payload, sessionID: id) }
        }
        stream = s
        s.start()
        Task {
            await loadSnapshot(id)
            await refreshApprovals(id)
        }
    }

    func loadSnapshot(_ id: String) async {
        do { snapshot = try await backend.session(id) } catch { failure = error.localizedDescription }
    }

    func refreshApprovals(_ id: String) async {
        do {
            let rows = try await backend.approvals(id)
            approvals = rows.filter { $0["status"].text == "pending" }.map(Approval.from)
        } catch {
            failure = error.localizedDescription
        }
    }

    // MARK: 事件流

    private func handle(event name: String, payload p: J, sessionID id: String) {
        guard id == selectedID else { return }
        appendTimeline(name, p)
        switch name {
        case "permission_ask":
            let a = Approval.from(p)
            if !approvals.contains(where: { $0.id == a.id }) { approvals.append(a) }
            if notifyOnApproval {
                Notifier.shared.approval(
                    sessionID: id, requestID: a.id,
                    title: "待审批 · \(a.tool)",
                    body: a.reason.isEmpty ? a.command : "\(a.reason)\n\(a.command)")
            }
        case "permission_result":
            let rid = p["request_id"].text
            approvals.removeAll { $0.id == rid }
            Notifier.shared.clearApproval(sessionID: id, requestID: rid)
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
            Task { await loadSnapshot(id); await refreshSessions() }
        case "compressed", "compacting", "checkpoint_reverted", "worktree", "tasks", "todos":
            break
        default:
            break
        }
    }

    private func appendTimeline(_ name: String, _ p: J) {
        guard var item = TimelineItem.from(event: name, payload: p, maxDetail: maxDetail) else { return }
        // 思考是逐字推的：同一条消息的 delta 合并成一行，否则时间线全是碎片
        if name == "thinking", let mid = p["message_id"].string, lastThinkingID == mid, var last = timeline.last {
            last.detail = TimelineItem.clip(last.detail + item.detail, maxDetail)
            timeline[timeline.count - 1] = last
            return
        }
        lastThinkingID = name == "thinking" ? p["message_id"].string : nil
        item.detail = TimelineItem.clip(item.detail, maxDetail)
        timeline.append(item)
        if timeline.count > maxTimeline {
            timeline.removeFirst(timeline.count - maxTimeline)
        }
    }

    // MARK: 交互

    func send() async {
        guard let id = selectedID else { failure = "先选一个会话"; return }
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        input = ""
        sending = true
        defer { sending = false }
        do {
            if text.hasPrefix("/") {
                _ = try await backend.slash(id, input: text)
            } else {
                _ = try await backend.message(id, text: text)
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

    func decide(requestID: String, decision: String, scope: String) async {
        guard let id = selectedID else { return }
        await decide(sessionID: id, requestID: requestID, decision: decision, scope: scope)
    }

    func decide(sessionID id: String, requestID: String, decision: String, scope: String) async {
        let a = approvals.first { $0.id == requestID }
        // 宽授权（整会话/本目录/永久）与危险命令走 Touch ID，防止误点横幅按钮
        let wide = scope != "once"
        if touchIDEnabled && BiometricGate.biometricsAvailable && (wide || (a?.isDangerous ?? false)) {
            let ok = await BiometricGate.request(reason: "允许 \(a?.tool ?? "工具") · \(scope)")
            if !ok {
                failure = "Touch ID 未通过，已取消授权"
                return
            }
        }
        do {
            _ = try await backend.decide(id, requestID: requestID, decision: decision, scope: scope)
            approvals.removeAll { $0.id == requestID }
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
        do { checkpoints = (try await backend.checkpoints(id))["checkpoints"].array }
        catch { failure = error.localizedDescription }
    }

    func revert(round: Int) async {
        guard let id = selectedID else { return }
        if touchIDEnabled && BiometricGate.biometricsAvailable {
            guard await BiometricGate.request(reason: "回退到第 \(round) 轮之前") else {
                failure = "Touch ID 未通过，已取消回退"
                return
            }
        }
        do {
            _ = try await backend.revert(id, round: round)
            await loadCheckpoints()
        } catch { failure = error.localizedDescription }
    }

    /// 全量改动：工作区 vs HEAD
    func loadGitDiff(path: String? = nil) async {
        guard let id = selectedID else { return }
        ui.changesLoading = true
        defer { ui.changesLoading = false }
        do {
            let j = try await backend.gitDiff(id, path: path)
            ui.changesMeta = j
            ui.changes = j["files"].array
            if ui.changePath == nil, let first = ui.changes.first { selectChange(first) }
        } catch { failure = error.localizedDescription }
    }

    func selectChange(_ f: J) {
        ui.changePath = f["path"].text
        ui.changeBefore = f["before"].string ?? ""
        ui.changeAfter = f["after"].string ?? ""
    }

    /// 检查点里某个文件：写前快照 vs 当前磁盘内容
    func loadCheckpointDiff(round: Int, path: String) async {
        guard let id = selectedID else { return }
        do {
            let snap = try await backend.checkpointContent(id, round: round, path: path)
            var current = ""
            if let data = try? await backend.rawFile(id, path: path),
               let text = String(data: data, encoding: .utf8) { current = text }
            ui.cpDiffPath = "第 \(round) 轮之前 → 现在 · \(path)"
            ui.cpDiffBefore = snap["content"].string ?? ""
            ui.cpDiffAfter = current
        } catch { failure = error.localizedDescription }
    }

    /// 打开文件预览：按扩展名分流到 图片 / PDF / Markdown / 高亮代码
    func openFile(path: String) async {
        guard let id = selectedID else { return }
        ui.previewPath = path
        ui.previewData = nil
        do { ui.previewData = try await backend.rawFile(id, path: path) }
        catch { failure = error.localizedDescription }
    }

    func loadScreenshots() async {
        guard let id = selectedID else { return }
        do {
            ui.shots = (try await backend.screenshots(id))["screenshots"].array
            if ui.shotName == nil, let first = ui.shots.first { await openShot(first["name"].text) }
        } catch { failure = error.localizedDescription }
    }

    func openShot(_ name: String) async {
        guard let id = selectedID, !name.isEmpty else { return }
        ui.shotName = name
        if let data = try? await backend.screenshot(id, name: name) {
            ui.shotImage = NSImage(data: data)
        } else {
            ui.shotImage = nil
        }
    }

    func loadTree(path: String = "", refresh: Bool = false) async {
        guard let id = selectedID else { return }
        do { tree = try await backend.fileTree(id, path: path, refresh: refresh) }
        catch { failure = error.localizedDescription }
    }

    /// 切模式到 AUTO 前必须验身份：AUTO 只受 deny 与高危识别约束。
    func switchMode(_ mode: String) async {
        guard let id = selectedID else { return }
        if mode == "AUTO" && touchIDEnabled && BiometricGate.biometricsAvailable {
            guard await BiometricGate.request(reason: "切到 AUTO 模式（命令免逐条审批）") else {
                failure = "Touch ID 未通过，保持原模式"
                return
            }
        }
        do {
            _ = try await backend.updateSettings(id, body: ["mode": mode])
            await loadSnapshot(id)
            await refreshSessions()
        } catch { failure = error.localizedDescription }
    }

    func switchModel(_ model: String) async {
        guard let id = selectedID else { return }
        do {
            _ = try await backend.slash(id, input: "/model \(model)")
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

    var pendingCount: Int { live.reduce(0) { $0 + $1.pending } }
    var todayCost: Double { live.reduce(0.0) { $0 + $1.cost } + persisted.reduce(0.0) { $0 + $1.cost } }
}
