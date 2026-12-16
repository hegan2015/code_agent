import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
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
    func historyFullSource(_ path: String, scope: Int? = nil) async {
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
