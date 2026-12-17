import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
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

    func pinnedFirst(_ xs: [SessionInfo]) -> [SessionInfo] {
        xs.filter(\.pinned) + xs.filter { !$0.pinned }
    }

    /// 按 meta.order 升序（未排序的保持原相对顺序垫底）
    func orderedByMeta(_ xs: [SessionInfo]) -> [SessionInfo] {
        xs.enumerated().sorted { a, b in
            let oa = a.element.order ?? .greatestFiniteMagnitude
            let ob = b.element.order ?? .greatestFiniteMagnitude
            if oa != ob { return oa < ob }
            return a.offset < b.offset
        }.map(\.element)
    }

    /// 侧栏会话显示顺序：先按 meta.order，再置顶优先（与 Web renderSessionList 一致）
    func displayOrder(_ xs: [SessionInfo]) -> [SessionInfo] {
        let s = orderedByMeta(xs)
        return s.filter(\.pinned) + s.filter { !$0.pinned }
    }

    /// 同一日期桶内拖拽排序：重排后按显示顺序写回每项 meta.order（1..n）
    func moveSession(bucket: String, draggedID: String, targetID: String, after: Bool) async {
        guard draggedID != targetID else { return }
        var rows = displayOrder(persisted.filter { $0.dateBucket == bucket })
        guard let from = rows.firstIndex(where: { $0.id == draggedID }),
              rows.contains(where: { $0.id == targetID }) else { return }
        let item = rows.remove(at: from)
        guard let ti = rows.firstIndex(where: { $0.id == targetID }) else { return }
        rows.insert(item, at: after ? min(ti + 1, rows.count) : ti)
        for (i, row) in rows.enumerated() {
            let newOrder = Double(i + 1)
            if row.order == newOrder { continue }
            do { _ = try await backend.meta(row.id, body: ["order": newOrder]) }
            catch { failure = error.localizedDescription }
        }
        await refreshSessions()
    }

    /// 从当前/归档会话派生 Side task（沿用工作区/模式/模型，meta 记 side_of）
    func sideTask(_ id: String) async {
        do {
            let j = try await backend.sideTask(id)
            let nid = j["session_id"].text
            await refreshSessions()
            if !nid.isEmpty { select(nid) }
            let t = j["title"].text
            notice = "已派生 Side task：" + (t.isEmpty ? nid : t)
        } catch {
            failure = error.localizedDescription
        }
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
}
