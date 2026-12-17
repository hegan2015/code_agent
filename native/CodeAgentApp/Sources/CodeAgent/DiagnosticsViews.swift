import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 诊断（用量 / auto 路由 / 索引 / 百科 / LSP）

/// 对应 Web 设置面板里的新入口：跨会话用量、auto 路由透明化、embedding 索引状态与重建、百科新鲜度、LSP 生效服务。
struct DiagnosticsPane: View {
    let state: AppState

    private var usage: J { state.ui.diagUsage }
    private var totals: J { usage["totals"] }
    private var idx: J { state.ui.diagIndex }
    private var wiki: J { state.ui.diagWiki }
    private var lsp: J { state.ui.diagLsp }
    private var auto: J { state.ui.diagAuto }
    private var metrics: J { state.ui.diagMetrics }
    private var msum: J { metrics["summary"] }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "stethoscope", color: DS.accent2, size: 20)
                Text("用量 · 运行指标 · 路由 · 索引 · 百科 · LSP")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
                Spacer()
                if state.ui.diagRebuilding { ProgressView().controlSize(.mini) }
                Button {
                    Task { await state.loadDiagnostics() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.webGhost)
                .disabled(state.ui.diagLoading)
            }
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: DS.gapM) {
                    usageSection
                    metricsSection
                    autoSection
                    indexSection
                    wikiSection
                    lspSection
                    if !state.ui.diagNote.isEmpty {
                        Text(state.ui.diagNote).font(.system(size: 11)).foregroundStyle(DS.err)
                    }
                }
                .padding(DS.gapL)
            }
            .background(DS.bg)
        }
        .task(id: state.selectedID) { await state.loadDiagnostics() }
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

    private var usageSection: some View {
        section("用量 · 近 \(usage["days"].int ?? 30) 天"
                + (totals.exists ? " · \(totals["sessions"].intOr(0)) 个会话" : "")) {
            if !totals.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无用量数据")
            } else {
                usageRow("轮次 / 对话", "\(totals["rounds"].intOr(0)) 轮 · \(totals["turns"].intOr(0)) 次提交")
                usageRow("输入 / 输出", fmtM(totals["prompt_tokens"].intOr(0)) + " / " + fmtM(totals["completion_tokens"].intOr(0))
                    + (totals["in_out_ratio"].double.map { " · 比 \(ratioText($0)):1" } ?? ""))
                usageRow("缓存命中", pctText(totals["cache_hit_rate"].double))
                usageRow("金额", "¥" + String(format: "%.4f", totals["cost"].doubleOr(0))
                    + "（各会话累计值之和"
                    + (totals["fx_usd_cny"].double.map { "，USD 按 \(ratioText($0)) 折算" } ?? "")
                    + "）")
                if totals["cost_unconverted"].doubleOr(0) > 0 {
                    usageRow("未折算金额", String(format: "%.4f", totals["cost_unconverted"].doubleOr(0))
                        + "（缺分币种明细，未计入上方总额）")
                }
                usageRow("工具调用 / 结果字符", "\(totals["tool_calls"].intOr(0)) 次 · \(fmtM(totals["tool_result_chars"].intOr(0))) 字符")
                let basis = totals["cost_basis"].text
                if !basis.isEmpty {
                    Text(basis).font(.system(size: 10)).foregroundStyle(DS.faint)
                }

                let tools = usage["top_tools"].array
                if !tools.isEmpty {
                    usageSubhead("工具用量 TOP")
                    ForEach(Array(tools.enumerated()), id: \.offset) { _, x in
                        usageRow(x["name"].text, "\(x["calls"].intOr(0)) 次")
                    }
                }
                let reads = usage["top_read_files"].array
                if !reads.isEmpty {
                    usageSubhead("重复读取 TOP（读得越多越值得做摘要/台账）")
                    ForEach(Array(reads.enumerated()), id: \.offset) { _, x in
                        usageRow(x["path"].text, "\(x["reads"].intOr(0)) 次", truncateMiddle: true)
                    }
                }
                let sessions = usage["sessions"].array
                if !sessions.isEmpty {
                    usageSubhead("会话明细（按金额降序）")
                    ForEach(Array(sessions.enumerated()), id: \.offset) { _, s in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(spacing: 8) {
                                Text(s["id"].text).font(DS.mono(10, .semibold)).foregroundStyle(DS.sub)
                                    .lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 4)
                                Text("¥" + String(format: "%.4f", s["cost"].doubleOr(0)))
                                    .font(DS.mono(10, .semibold)).foregroundStyle(DS.fg)
                            }
                            Text(sessionBits(s)).font(DS.mono(9)).foregroundStyle(DS.faint)
                                .lineLimit(2).truncationMode(.tail)
                            if !s["last_active"].text.isEmpty {
                                Text(s["last_active"].text).font(DS.mono(9)).foregroundStyle(DS.faint)
                                    .lineLimit(1)
                            }
                        }
                    }
                }
            }
        }
    }

    private func usageRow(_ label: String, _ value: String, truncateMiddle: Bool = false) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(label).font(DS.mono(10)).foregroundStyle(DS.dim)
                .lineLimit(1).truncationMode(.middle)
            Spacer(minLength: 8)
            Text(value).font(DS.mono(10, .semibold)).foregroundStyle(DS.fg)
                .lineLimit(1).truncationMode(truncateMiddle ? .middle : .tail)
        }
    }

    private func usageSubhead(_ text: String) -> some View {
        Text(text).font(DS.mono(10, .semibold)).foregroundStyle(DS.dim)
            .padding(.top, 2)
    }

    private func sessionBits(_ s: J) -> String {
        var bits = [
            "\(s["rounds"].intOr(0)) 轮", "\(s["turns"].intOr(0)) 提交",
            "in " + fmtM(s["prompt_tokens"].intOr(0)), "out " + fmtM(s["completion_tokens"].intOr(0))
        ]
        if let hit = s["cache_hit_rate"].double { bits.append("缓存 " + pctText(hit)) }
        bits.append("\(s["tool_calls"].intOr(0)) 工具")
        bits.append("\(s["compressions"].intOr(0)) 压缩")
        if s["subagents"].intOr(0) > 0 { bits.append("\(s["subagents"].intOr(0)) 子代理") }
        return bits.joined(separator: " · ")
    }

    private var autoSection: some View {
        section("模型路由 auto" + (state.selectedID == nil ? " · 进入会话看实际选择" : " · 当前会话")) {
            if !auto.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无路由信息")
            } else {
                Text("强模型 \(auto["strong"].text.isEmpty ? "-" : auto["strong"].text)"
                     + " · 默认 \(auto["default"].text.isEmpty ? "-" : auto["default"].text)")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                ForEach(Array(routeRows.enumerated()), id: \.offset) { _, r in
                    HStack(spacing: 6) {
                        Text(r.0).font(DS.mono(10)).foregroundStyle(DS.dim)
                            .frame(width: 44, alignment: .leading)
                        Text(r.1).font(DS.mono(10, .semibold)).foregroundStyle(DS.accent2)
                        Text(r.2).font(DS.mono(10)).foregroundStyle(DS.dim2)
                            .lineLimit(1).truncationMode(.tail)
                    }
                }
                let note = auto["note"].text
                if !note.isEmpty {
                    Text(note).font(.system(size: 10)).foregroundStyle(DS.faint)
                }
            }
        }
    }

    /// 工作/计划/轻量三档的实际选择（后端按当前会话实测成本算出，无会话时为空）
    private var routeRows: [(String, String, String)] {
        [("工作", "work"), ("计划", "plan"), ("轻量", "light")].compactMap { label, key in
            let d = auto[key]
            guard d["model"].exists else { return nil }
            return (label, d["model"].text, d["reason"].text)
        }
    }

    private var indexSection: some View {
        section("向量索引 / 语义检索") {
            if !idx.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无索引状态")
            } else {
                Text((idx["enabled"].boolOr(true) ? "启用" : "关闭")
                     + " · embedder \(idx["embedder"].text.isEmpty ? "未建" : idx["embedder"].text)"
                     + " · \(idx["files"].intOr(0)) 文件 / \(idx["chunks"].intOr(0)) chunks")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                if !idx["built_at"].text.isEmpty {
                    Text("构建 \(idx["built_at"].text)").font(DS.mono(10)).foregroundStyle(DS.dim2)
                }
                if !idx["note"].text.isEmpty {
                    Text(idx["note"].text).font(.system(size: 10)).foregroundStyle(DS.warn)
                }
                HStack(spacing: 8) {
                    Button(state.ui.diagRebuilding ? "重建中…" : "重建索引") {
                        Task { await state.rebuildIndex() }
                    }
                    .buttonStyle(.webGhost).controlSize(.small)
                    .disabled(state.ui.diagRebuilding)
                    if !idx["dir"].text.isEmpty {
                        Text(idx["dir"].text).font(DS.mono(9)).foregroundStyle(DS.faint)
                            .lineLimit(1).truncationMode(.middle)
                    }
                }
            }
        }
    }

    private var wikiSection: some View {
        section("代码库百科") {
            if !wiki.exists {
                empty(state.ui.diagLoading ? "读取中…" : "尚未读取百科状态")
            } else if wiki["exists"].boolOr() {
                Text("\(fmtBytes(wiki["bytes"].intOr(0))) · 更新于 \(wiki["modified_at"].text)")
                    .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                    .lineLimit(1).truncationMode(.tail)
                if wiki["plan_exists"].boolOr() {
                    Badge(text: "wiki-plan 已配置", color: DS.ok)
                }
                if !wiki["hint"].text.isEmpty {
                    Text(wiki["hint"].text).font(.system(size: 10)).foregroundStyle(DS.dim2)
                }
            } else {
                Text(wiki["hint"].text.isEmpty ? "尚未生成" : wiki["hint"].text)
                    .font(.system(size: 10)).foregroundStyle(DS.dim2)
            }
        }
    }

    private var lspSection: some View {
        section("LSP 生效服务" + (lsp["servers"].array.isEmpty ? "" : " · \(lsp["servers"].array.count)")) {
            if !lsp.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无 LSP 状态")
            } else if lsp["servers"].array.isEmpty {
                empty(lsp["hint"].text.isEmpty ? "未配置且 PATH 未发现语言服务" : lsp["hint"].text)
            } else {
                ForEach(Array(lsp["servers"].array.enumerated()), id: \.offset) { _, sv in
                    HStack(spacing: 6) {
                        Circle().fill(sv["running"].boolOr() ? DS.ok : DS.dim2).frame(width: 6, height: 6)
                        Text(sv["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                        Text(sv["extensions"].array.map { $0.text }.joined(separator: ","))
                            .font(DS.mono(10)).foregroundStyle(DS.dim2)
                            .lineLimit(1).truncationMode(.tail)
                        Spacer(minLength: 4)
                        Badge(text: sv["source"].text == "detected" ? "PATH 发现" : "配置", color: DS.sub)
                    }
                }
            }
        }
    }

    private var metricsSection: some View {
        section("运行指标（本进程，/api/metrics）") {
            if !metrics.exists || !msum.exists {
                empty(state.ui.diagLoading ? "读取中…" : "暂无运行指标")
            } else {
                usageRow("运行时长 / 轮次",
                         fmtUptime(metrics["uptime_s"].doubleOr(0)) + " · \(msum["rounds"].intOr(0)) 轮")
                usageRow("模型调用",
                         "\(msum["llm_calls"].intOr(0)) 次 · 均值 \(fmtMs(msum["llm_latency"]["avg_ms"])) · p95 \(fmtMs(msum["llm_latency"]["p95_ms"]))")
                usageRow("首字延迟 TTFT",
                         "均值 \(fmtMs(msum["ttft"]["avg_ms"])) · p50 \(fmtMs(msum["ttft"]["p50_ms"])) · p95 \(fmtMs(msum["ttft"]["p95_ms"])) · p99 \(fmtMs(msum["ttft"]["p99_ms"]))")
                usageRow("Token",
                         "输入 \(fmtM(msum["prompt_tokens"].intOr(0))) · 输出 \(fmtM(msum["completion_tokens"].intOr(0))) · 缓存 \(fmtM(msum["cached_tokens"].intOr(0)))")
                usageRow("缓存命中", pctText(msum["cache_hit_ratio"].double))
                usageRow("工具调用",
                         "\(msum["tool_calls"].intOr(0)) 次 · 均值 \(fmtMs(msum["tool_latency"]["avg_ms"])) · p95 \(fmtMs(msum["tool_latency"]["p95_ms"]))")
                usageRow("压缩 / 无进展",
                         "\(msum["compactions"].intOr(0)) 次压缩 · 警告 \(msum["no_progress_warns"].intOr(0)) · 熔断 \(msum["no_progress_blocks"].intOr(0))")
            }
        }
    }

    private func fmtMs(_ v: J) -> String {
        guard let d = v.double else { return "-" }
        if d >= 1000 { return String(format: "%.2fs", d / 1000) }
        return String(format: "%.0fms", d)
    }

    private func fmtUptime(_ s: Double) -> String {
        if s >= 3600 { return String(format: "%.1fh", s / 3600) }
        if s >= 60 { return String(format: "%.1fm", s / 60) }
        return String(format: "%.0fs", s)
    }

    /// 与 Web 用量面板同口径：token/字符一律按百万两位小数展示
    private func fmtM(_ n: Int) -> String {
        String(format: "%.2fM", Double(n) / 1_000_000)
    }

    private func pctText(_ hit: Double?) -> String {
        guard let hit else { return "-" }
        return String(format: "%.1f%%", hit * 100)
    }

    private func ratioText(_ v: Double) -> String {
        String(format: "%g", v)
    }

    private func fmtBytes(_ n: Int) -> String {
        if n >= 1_048_576 { return String(format: "%.1f MB", Double(n) / 1_048_576) }
        if n >= 1024 { return String(format: "%.1f KB", Double(n) / 1024) }
        return "\(n) B"
    }
}
