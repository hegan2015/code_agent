import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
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
}
