import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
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
            let gs = try await backend.globalSettings()
            let emb = gs["user"]["embedding"]
            ui.embModel = emb["model"].text
            ui.embBaseURL = emb["base_url"].text
            ui.embKeyEnv = emb["api_key_env"].text
            ui.embBatchSize = emb["batch_size"].int.map { String($0) } ?? ""
            let c = gs["merged"]["compact"]
            ui.compactEnabled = c["enabled"].bool ?? true
            ui.compactAdaptive = c["adaptive"].bool ?? true
            ui.compactEvict = c["evict_ratio"].double.map { String(format: "%g", $0) } ?? ""
            ui.compactSummary = c["summary_ratio"].double.map { String(format: "%g", $0) } ?? ""
        } catch { /* 用户级设置读取失败不阻塞管理页其他内容 */ }
    }

    // MARK: 压缩设置（全局 settings.compact）

    func saveCompactSettings() async {
        var c: [String: Any] = ["enabled": ui.compactEnabled, "adaptive": ui.compactAdaptive]
        let evText = ui.compactEvict.trimmingCharacters(in: .whitespaces)
        let suText = ui.compactSummary.trimmingCharacters(in: .whitespaces)
        if !evText.isEmpty {
            guard let ev = Double(evText) else { failure = "压缩设置保存失败：evict_ratio 不是数字"; return }
            c["evict_ratio"] = ev
        }
        if !suText.isEmpty {
            guard Double(suText) != nil else { failure = "压缩设置保存失败：summary_ratio 不是数字"; return }
        }
        if let ev = c["evict_ratio"] as? Double, let su = c["summary_ratio"] as? Double, ev >= su {
            failure = "压缩设置保存失败：evict_ratio 须小于 summary_ratio"
            return
        }
        do {
            _ = try await backend.updateGlobalSettings(["compact": c])
            notice = "压缩设置已保存（手动 /compact 不受开关影响）"
            await loadManagement()
        } catch { failure = error.localizedDescription }
    }

    // MARK: 记忆治理（/api/memory）

    func loadMemory() async {
        ui.memLoading = true
        defer { ui.memLoading = false }
        do {
            let j = try await backend.memoryList(sessionID: selectedID, scope: ui.memScope, q: ui.memQuery)
            ui.memEntries = j["entries"].array
            let userDir = j["user_dir"].text
            let projDir = j["project_dir"].text
            ui.memMeta = "共 \(ui.memEntries.count) 条 · 用户级 \(userDir.isEmpty ? "-" : userDir) · 项目级 \(projDir.isEmpty ? "-" : projDir)"
        } catch {
            ui.memEntries = []
            ui.memMeta = "读取失败：" + error.localizedDescription
        }
    }

    func openMemoryForm(_ e: J?) async {
        ui.memFormOpen = true
        ui.memEditingName = nil
        ui.memEditingScope = ""
        ui.memDraftScope = ui.memScope == "user" ? "user" : "project"
        ui.memDraftTitle = ""
        ui.memDraftType = ""
        ui.memDraftBody = ""
        guard let e else { return }
        let scope = e["scope"].text
        let name = e["name"].text
        ui.memEditingName = name
        ui.memEditingScope = scope
        ui.memDraftScope = scope.isEmpty ? "project" : scope
        ui.memDraftTitle = e["title"].text
        ui.memDraftType = e["type"].text
        do {
            let j = try await backend.memoryGet(sessionID: selectedID, scope: scope, name: name)
            guard ui.memEditingName == name, ui.memEditingScope == scope else { return }
            let t = j["title"].text
            if !t.isEmpty { ui.memDraftTitle = t }
            ui.memDraftType = j["type"].text
            ui.memDraftBody = j["body"].text
        } catch { failure = error.localizedDescription }
    }

    func saveMemoryDraft() async {
        let title = ui.memDraftTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        let type = ui.memDraftType.trimmingCharacters(in: .whitespaces)
        let body = ui.memDraftBody.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty, !body.isEmpty else {
            failure = "记忆保存失败：标题与正文均为必填"
            return
        }
        do {
            if let name = ui.memEditingName, !name.isEmpty {
                _ = try await backend.memoryUpdate(sessionID: selectedID, scope: ui.memEditingScope,
                                                   name: name, title: title, type: type, body: body)
            } else {
                _ = try await backend.memoryCreate(sessionID: selectedID, scope: ui.memDraftScope,
                                                   title: title, type: type, body: body)
            }
            ui.memFormOpen = false
            ui.memEditingName = nil
            ui.memEditingScope = ""
            notice = "已保存记忆：" + title
            await loadMemory()
        } catch { failure = error.localizedDescription }
    }

    func deleteMemory(_ e: J) async {
        let scope = e["scope"].text
        let name = e["name"].text
        guard !scope.isEmpty, !name.isEmpty else { return }
        do {
            _ = try await backend.memoryDelete(sessionID: selectedID, scope: scope, name: name)
            if ui.memEditingName == name, ui.memEditingScope == scope {
                ui.memFormOpen = false
                ui.memEditingName = nil
            }
            notice = "已删除记忆 " + name
            await loadMemory()
        } catch { failure = error.localizedDescription }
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
}
