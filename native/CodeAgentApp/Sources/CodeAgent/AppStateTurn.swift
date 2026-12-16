import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
    // MARK: 本轮概览（对应 B/S turnSummary 的状态口径）

    /// 最后一条用户消息之后的事件 = 本轮
    var turnItems: [TimelineItem] {
        guard let i = timeline.lastIndex(where: { $0.event == "user_message" }) else { return timeline }
        return Array(timeline[(i + 1)...])
    }
    var v2TurnBlocks: [ConversationBlock] { tlV2 ? currentTurnBlocks : [] }
    var turnHasTools: Bool {
        tlV2 ? v2TurnBlocks.contains { $0.type == "tool" }
             : turnItems.contains { $0.event == "tool_call" }
    }
    var turnFinished: Bool {
        tlV2 ? v2TurnBlocks.contains { $0.type == "final" }
             : turnItems.contains { $0.event == "result" }
    }
    var turnFailureCount: Int {
        tlV2 ? v2TurnBlocks.filter { $0.type == "tool" && ($0.state == "failed" || $0.state == "error") }.count
             : turnItems.filter { $0.event == "tool_result" && $0.okFlag == false }.count
    }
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
}
