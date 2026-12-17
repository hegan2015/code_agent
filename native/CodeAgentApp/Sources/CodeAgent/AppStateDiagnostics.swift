import Foundation
import SwiftUI
import AppKit

@MainActor
extension AppState {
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
        do { ui.diagMetrics = try await backend.metrics() } catch { errors.append("指标：\(error.localizedDescription)") }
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
}
