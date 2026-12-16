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
}
