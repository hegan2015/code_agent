import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 监控（会话 / 后台进程 / SubAgent / 团队，3s 轮询）

struct MonitorPane: View {
    let state: AppState

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapM) {
                section("会话 · \(state.live.count) 在册") {
                    if state.live.isEmpty { empty("无在册会话") }
                    ForEach(state.live) { s in sessionRow(s) }
                }
                section("后台进程" + (state.selectedID == nil ? "" : " · 当前会话")) {
                    let bash = state.ui.monitorTasks.filter { $0["kind"].text != "subagent" }
                    if bash.isEmpty {
                        empty(state.selectedID == nil ? "进入会话后展示其后台进程" : "无后台进程")
                    }
                    ForEach(Array(bash.enumerated()), id: \.offset) { _, t in procRow(t) }
                }
                section("SubAgent 任务" + (state.selectedID == nil ? "" : " · 当前会话")) {
                    let agents = state.ui.monitorTasks.filter { $0["kind"].text == "subagent" }
                    if agents.isEmpty {
                        empty(state.selectedID == nil ? "进入会话后展示其 SubAgent 任务" : "无 SubAgent 任务")
                    }
                    ForEach(Array(agents.enumerated()), id: \.offset) { _, t in agentRow(t) }
                }
                if !state.ui.monitorTeams.isEmpty {
                    section("团队 · \(state.ui.monitorTeams.count)") {
                        ForEach(Array(state.ui.monitorTeams.enumerated()), id: \.offset) { _, t in teamRow(t) }
                    }
                }
                if !state.ui.monitorNote.isEmpty {
                    Text("加载失败：\(state.ui.monitorNote)")
                        .font(.system(size: 11)).foregroundStyle(DS.err)
                }
            }
            .padding(DS.gapL)
        }
        .background(DS.bg)
        .task(id: state.selectedID) {
            await state.refreshMonitor()
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if Task.isCancelled { break }
                await state.refreshMonitor()
            }
        }
    }

    private func section<C: View>(_ label: String, @ViewBuilder _ content: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            SectionLabel(text: label)
            VStack(alignment: .leading, spacing: 6) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
                    .stroke(DS.line, lineWidth: 1))
        }
    }

    private func empty(_ text: String) -> some View {
        Text(text).font(.system(size: 11)).foregroundStyle(DS.faint)
    }

    private func sessionRow(_ s: SessionInfo) -> some View {
        let running = s.state == "RUNNING" || s.state == "AWAITING_APPROVAL"
        let current = s.id == state.selectedID
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                Circle().fill(DS.stateColor(s.state)).frame(width: 6, height: 6)
                Text(s.title).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Badge(text: s.state, color: running ? DS.warn : DS.ok)
                Spacer(minLength: 4)
                Button(current ? "当前" : "查看") {
                    if !current { state.select(s.id); state.ui.tab = 0 }
                }
                .buttonStyle(.webMini).disabled(current)
                if running {
                    Button("中断") { Task { await state.interruptSession(s.id) } }
                        .buttonStyle(.webMini)
                        .foregroundStyle(DS.err)
                }
            }
            Text("轮 \(s.rounds) · \(s.currency == "USD" ? "$" : "¥")\(String(format: "%.4f", s.cost))"
                 + (s.pending > 0 ? " · 待审批 \(s.pending)" : "")
                 + (s.queued > 0 ? " · 排队 \(s.queued)" : ""))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }

    private func procRow(_ t: J) -> some View {
        let running = t["status"].text == "running"
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                if running { ProgressView().controlSize(.mini).frame(width: 12, height: 12) }
                Text(t["command"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
                Text(t["status"].text + (t["exit_code"].int.map { " · exit \($0)" } ?? ""))
                    .font(DS.mono(10)).foregroundStyle(running ? DS.warn : DS.dim2)
            }
            Text("已运行 \(Int(t["elapsed_ms"].doubleOr(0) / 1000))s"
                 + (t["lost"].boolOr() ? " · 进程句柄丢失" : ""))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }

    private func agentRow(_ t: J) -> some View {
        let active = ["queued", "running"].contains(t["status"].text)
        return VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                if active { ProgressView().controlSize(.mini).frame(width: 12, height: 12) }
                Text(t["description"].text.isEmpty ? "SubAgent 任务" : t["description"].text)
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
                Text(TimelineItem.subLabel(t["status"].text))
                    .font(DS.mono(10)).foregroundStyle(active ? DS.warn : DS.dim2)
            }
            Text("\(t["task_id"].text) · \(t["type"].text)"
                 + " · 轮 \(t["round"].intOr(0))/\(t["max_rounds"].intOr(30))"
                 + " · 工具 \(t["completed_tools"].intOr(0))"
                 + (t["failed_tools"].intOr(0) > 0 ? "/\(t["failed_tools"].intOr(0)) 失败" : "")
                 + " · Token \(t["prompt_tokens"].intOr(0) + t["completion_tokens"].intOr(0))"
                 + " · \(String(format: "%.1f", t["elapsed_ms"].doubleOr(0) / 1000))s"
                 + (t["current_tool"].text.isEmpty ? "" : " · 当前 \(t["current_tool"].text)"))
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
            let note = t["error"].text.isEmpty ? (t["conclusion"].text.isEmpty ? t["activity"].text : t["conclusion"].text) : t["error"].text
            if !note.isEmpty {
                Text(note).font(DS.mono(10)).foregroundStyle(DS.sub)
                    .lineLimit(2).truncationMode(.tail)
            }
        }
        .padding(.vertical, 2)
    }

    private func teamRow(_ t: J) -> some View {
        let alive = !t["terminated"].boolOr()
        return HStack(spacing: 6) {
            Text(t["name"].text.isEmpty ? t["team_id"].text : t["name"].text)
                .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
            Badge(text: alive ? "运行中" : "已终止", color: alive ? DS.ok : DS.dim2)
            Spacer(minLength: 4)
            Text("lead \(t["lead"].text.isEmpty ? "?" : t["lead"].text) · 成员 \(t["members"].array.count)")
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
        }
        .padding(.vertical, 2)
    }
}
