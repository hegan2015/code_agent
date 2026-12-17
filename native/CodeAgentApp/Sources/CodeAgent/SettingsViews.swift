import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 新建会话

struct NewSessionSheet: View {
    let state: AppState

    var body: some View {
        VStack(alignment: .leading, spacing: DS.gapL) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "plus.square.on.square", color: DS.accent2, size: 26)
                Text("新建会话").font(.title3.weight(.semibold))
            }
            VStack(alignment: .leading, spacing: 6) {
                fieldLabel("工作区")
                HStack(spacing: DS.gapS) {
                    TextField("绝对路径，例如 /Users/you/project", text: state.binding(\.ui.newWorkspace))
                        .textFieldStyle(.roundedBorder)
                        .font(.system(size: 12, design: .monospaced))
                    Button {
                        pick()
                    } label: {
                        Label("选择…", systemImage: "folder")
                    }
                    .buttonStyle(.webGhost)
                }
            }
            HStack(alignment: .top, spacing: DS.gapL) {
                VStack(alignment: .leading, spacing: 6) {
                    fieldLabel("模式")
                    Picker("", selection: state.binding(\.ui.newMode)) {
                        Text("READ_ONLY · 只读").tag("READ_ONLY")
                        Text("PLAN · 规划").tag("PLAN")
                        Text("ASK · 逐次确认").tag("ASK")
                        Text("AUTO · 全自动").tag("AUTO")
                    }
                    .labelsHidden().frame(width: 200)
                }
                VStack(alignment: .leading, spacing: 6) {
                    fieldLabel("模型")
                    Picker("", selection: state.binding(\.ui.newModel)) {
                        Text("auto · 成本/窗口路由").tag("auto")
                        ForEach(state.models) { m in
                            Text("\(m.id) · \(m.contextWindow / 1000)k\(m.vision ? " · 视觉" : "")").tag(m.id)
                        }
                    }
                    .labelsHidden().frame(width: 250)
                }
            }
            Toggle(isOn: state.binding(\.ui.newIsolated)) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("隔离 worktree").font(.callout.weight(.medium))
                    Text("改动落在独立分支，不碰主工作区，可事后合并或丢弃")
                        .font(.system(size: 11)).foregroundStyle(DS.sub)
                }
            }
            .toggleStyle(.switch)
            if state.ui.newMode == "AUTO" {
                Label("AUTO 只受 deny 规则与高危识别约束。",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.system(size: 11)).foregroundStyle(DS.warn)
                    .padding(DS.gapS)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(DS.warn.opacity(0.1), in: RoundedRectangle(cornerRadius: 7))
            }
            HStack {
                Spacer()
                Button("取消") { state.ui.showNew = false }
                    .buttonStyle(.webGhost).keyboardShortcut(.cancelAction)
                Button {
                    Task {
                        await state.createSession(workspace: state.ui.newWorkspace,
                                                  mode: state.ui.newMode,
                                                  model: state.ui.newModel,
                                                  isolation: state.ui.newIsolated ? "worktree" : nil)
                        state.ui.showNew = false
                    }
                } label: {
                    Label("创建会话", systemImage: "arrow.right.circle.fill")
                }
                .buttonStyle(.webPrimary)
                .keyboardShortcut(.defaultAction)
                .disabled(state.ui.newWorkspace.isEmpty)
            }
        }
        .padding(20)
        .frame(width: 560)
        .onAppear {
            if state.ui.newWorkspace.isEmpty {
                state.ui.newWorkspace = state.live.first?.workspace
                    ?? state.persisted.first?.workspace ?? ""
            }
            if !state.models.contains(where: { $0.id == state.ui.newModel }) {
                state.ui.newModel = state.models.first?.id ?? "auto"
            }
        }
    }

    private func fieldLabel(_ s: String) -> some View {
        Text(s).font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.faint)
            .tracking(0.6)
    }

    private func pick() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.message = "选择工作区目录（授权后 App 才能读写这里的文件）"
        if panel.runModal() == .OK, let url = panel.url {
            state.ui.newWorkspace = url.path
            // 安全作用域书签：系统更新或权限重置后仍能访问同一目录
            if let data = try? url.bookmarkData(options: [.withSecurityScope],
                                                includingResourceValuesForKeys: nil,
                                                relativeTo: nil) {
                try? Keychain.save(data.base64EncodedString(), account: "bookmark." + url.lastPathComponent)
            }
        }
    }
}

// MARK: - 设置

struct SettingsSheet: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            TabView(selection: state.binding(\.ui.settingsTab)) {
                connectionTab.tag(0).tabItem { Label("连接", systemImage: "network") }
                securityTab.tag(1).tabItem { Label("安全", systemImage: "lock.shield") }
                modelsTab.tag(2).tabItem { Label("管理", systemImage: "slider.horizontal.3") }
                memoryTab.tag(4).tabItem { Label("记忆", systemImage: "memorychip") }
                aboutTab.tag(3).tabItem { Label("关于", systemImage: "info.circle") }
            }
            Rectangle().fill(DS.line).frame(height: 1)
            HStack {
                Spacer()
                Button("完成") { state.ui.showSettings = false }
                    .buttonStyle(.webPrimary).keyboardShortcut(.defaultAction)
            }.padding(DS.gapM)
        }
        .frame(width: 660, height: 520)
        .onAppear {
            state.ui.baseURLDraft = Keychain.load(account: Keychain.Account.baseURL) ?? Backend.defaultBase
            state.ui.tokenDraft = Keychain.load(account: Keychain.Account.token) ?? ""
            state.ui.keychainAccounts = Keychain.accounts()
        }
    }

    private var connectionTab: some View {
        Form {
            Section("后端") {
                LabeledContent("Base URL") {
                    TextField("http://127.0.0.1:8104", text: state.binding(\.ui.baseURLDraft))
                        .textFieldStyle(.roundedBorder)
                        .font(.system(size: 12, design: .monospaced))
                }
                LabeledContent("访问令牌") {
                    SecureField("后端启用鉴权后填", text: state.binding(\.ui.tokenDraft))
                        .textFieldStyle(.roundedBorder)
                }
                Button {
                    try? Keychain.save(state.ui.baseURLDraft, account: Keychain.Account.baseURL)
                    if state.ui.tokenDraft.isEmpty { Keychain.delete(account: Keychain.Account.token) }
                    else { try? Keychain.save(state.ui.tokenDraft, account: Keychain.Account.token) }
                    Task { await state.reconnectBase() }
                } label: {
                    Label("保存并重连", systemImage: "arrow.triangle.2.circlepath")
                }
                .buttonStyle(.webPrimary)
                Text("凭据只进 Keychain，不写配置文件、不打日志。")
                    .font(.system(size: 11)).foregroundStyle(DS.sub)
            }
            Section("通知") {
                Toggle("待审批推送系统通知（横幅可直接批准/拒绝）", isOn: state.binding(\.notifyOnApproval))
                Toggle("跨整元成本提醒推送", isOn: state.binding(\.notifyOnCost))
                LabeledContent("授权状态") {
                    Text(Notifier.shared.authorized ? "已授权" : "未授权")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(Notifier.shared.authorized ? DS.ok : DS.warn)
                }
                Button {
                    if let u = URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings") {
                        NSWorkspace.shared.open(u)
                    }
                } label: {
                    Label("打开系统通知设置", systemImage: "bell.badge")
                }
                .buttonStyle(.webGhost)
            }
        }
        .formStyle(.grouped)
    }

    private var securityTab: some View {
        Form {
            Section("Keychain 条目") {
                if state.ui.keychainAccounts.isEmpty {
                    Text("（空）").font(.system(size: 11)).foregroundStyle(DS.faint)
                }
                ForEach(state.ui.keychainAccounts, id: \.self) { a in
                    LabeledContent(a) {
                        Button {
                            Keychain.delete(account: a)
                            state.ui.keychainAccounts = Keychain.accounts()
                        } label: {
                            Label("删除", systemImage: "trash")
                        }
                        .buttonStyle(.webGhost).controlSize(.small)
                    }
                }
            }
        }
        .formStyle(.grouped)
    }

    private var modelsTab: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapL) {
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "模型配置（自定义 OpenAI 兼容模型）")
                    if state.ui.mgModels.isEmpty {
                        Text("尚未配置模型").font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgModels.enumerated()), id: \.offset) { _, mo in
                        HStack(spacing: 6) {
                            VStack(alignment: .leading, spacing: 1) {
                                Text(mo["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                                Text(modelBits(mo)).font(DS.mono(10)).foregroundStyle(DS.dim2)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            Button("编辑") { openModelForm(mo) }.buttonStyle(.webMini)
                            Button("删除") { confirmDeleteModel(mo["name"].text) }
                                .buttonStyle(.webMini).foregroundStyle(DS.err)
                        }
                        .padding(.vertical, 3)
                    }
                    if state.ui.modelFormOpen { modelForm }
                    Button("+ 添加模型") { openModelForm(nil) }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("密钥不入界面：写入 \(state.ui.mgKeyDir.isEmpty ? "~/.config/code-agent" : state.ui.mgKeyDir)/<名称>.key（chmod 600）或设置对应环境变量。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "上下文压缩（全局 settings.compact）")
                    Toggle("自动压缩（关闭后手动 /compact 仍执行）", isOn: state.binding(\.ui.compactEnabled))
                        .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
                    Toggle("阈值自适应（按缓存命中率/窗口压力/累计花费微调）", isOn: state.binding(\.ui.compactAdaptive))
                        .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
                    formRow("驱逐", TextField("evict_ratio 0.5~0.95（留空用默认）", text: state.binding(\.ui.compactEvict))
                        .textFieldStyle(.roundedBorder))
                    formRow("摘要", TextField("summary_ratio 0.5~0.95（留空用默认）", text: state.binding(\.ui.compactSummary))
                        .textFieldStyle(.roundedBorder))
                    Button("保存压缩设置") { Task { await state.saveCompactSettings() } }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("阈值留空用默认（evict 0.55 / summary 0.85），且 evict_ratio 须小于 summary_ratio；增量摘要自动合并上一轮摘要；自适应开启后暖缓存推迟驱逐、冷缓存提前驱逐。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "语义检索 embedding（OpenAI 兼容 /embeddings，可空）")
                    formRow("model", TextField("如 text-embedding-v4", text: state.binding(\.ui.embModel))
                        .textFieldStyle(.roundedBorder))
                    formRow("base_url", TextField("https://…/compatible-mode/v1", text: state.binding(\.ui.embBaseURL))
                        .textFieldStyle(.roundedBorder))
                    formRow("Key env", TextField("如 DASHSCOPE_API_KEY（默认 DASHSCOPE_API_KEY）",
                                                 text: state.binding(\.ui.embKeyEnv))
                        .textFieldStyle(.roundedBorder))
                    formRow("batch", TextField("默认 64；DashScope 上限 10", text: state.binding(\.ui.embBatchSize))
                        .textFieldStyle(.roundedBorder))
                    Button("保存 embedding") { Task { await state.saveEmbeddingDraft() } }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("不配则用本地 TF-IDF；批量被服务端拒绝会自动对半拆分。保存后到「诊断」面板重建索引生效；Key 同样只从环境变量或 ~/.config/code-agent/<model>.key 读取。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "MCP 服务器 \(state.ui.mgMCPMeta.isEmpty ? "" : "· " + state.ui.mgMCPMeta)")
                    if state.ui.mgMCP.isEmpty {
                        Text("尚未配置 MCP server").font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgMCP.enumerated()), id: \.offset) { _, sv in
                        let name = sv["name"].text.isEmpty ? sv["server"].text : sv["name"].text
                        HStack(spacing: 6) {
                            VStack(alignment: .leading, spacing: 1) {
                                Text(name).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                                Text(mcpBits(sv))
                                    .font(DS.mono(10)).foregroundStyle(DS.dim2)
                                    .lineLimit(1).truncationMode(.tail)
                            }
                            Spacer(minLength: 4)
                            Button("重连") { Task { await state.reconnectMCPRow(name) } }.buttonStyle(.webMini)
                            Button("编辑") { openMCPForm(name) }.buttonStyle(.webMini)
                            Button("删除") { confirmDeleteMCP(name) }
                                .buttonStyle(.webMini).foregroundStyle(DS.err)
                        }
                        .padding(.vertical, 3)
                    }
                    if state.ui.mcpFormOpen { mcpForm }
                    Button("+ 添加 server") { openMCPForm(nil) }
                        .buttonStyle(.webGhost).controlSize(.small)
                    Text("写入用户级 settings.json 的 mcpServers 段并热加载；stdio 用 command，远程用 url（streamable-http）。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "Skills 目录 \(state.ui.mgSkills.count) 项")
                    if state.ui.mgSkills.isEmpty {
                        Text(state.ui.mgResident.isEmpty ? "无技能（进入会话后可查看）" : state.ui.mgResident)
                            .font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.mgSkills.enumerated()), id: \.offset) { _, sk in
                        HStack(spacing: 6) {
                            Text(sk["name"].text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                            if sk["loaded"].boolOr() { badge("已加载", DS.ok) }
                            badge(sk["scope"].text.isEmpty ? "workspace" : sk["scope"].text, DS.sub)
                            Text(sk["description"].text).font(DS.mono(10)).foregroundStyle(DS.dim2)
                                .lineLimit(1).truncationMode(.tail)
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
            .padding(DS.gapL)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(DS.bg)
        .task { await state.loadManagement() }
    }

    private var memoryTab: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapL) {
                VStack(alignment: .leading, spacing: 6) {
                    SectionLabel(text: "记忆（跨会话，用户级 + 项目级）")
                    if !state.ui.memMeta.isEmpty {
                        Text(state.ui.memMeta).font(DS.mono(10)).foregroundStyle(DS.faint)
                            .lineLimit(2).truncationMode(.middle)
                    }
                    HStack(spacing: 6) {
                        Picker("", selection: state.binding(\.ui.memScope)) {
                            Text("全部").tag("")
                            Text("用户级").tag("user")
                            Text("项目级").tag("project")
                        }
                        .labelsHidden().frame(width: 100)
                        .onChange(of: state.ui.memScope) { _, _ in
                            Task { await state.loadMemory() }
                        }
                        TextField("搜索标题/正文", text: state.binding(\.ui.memQuery))
                            .textFieldStyle(.roundedBorder)
                            .onSubmit { Task { await state.loadMemory() } }
                        Button {
                            Task { await state.loadMemory() }
                        } label: {
                            Label("搜索", systemImage: "magnifyingglass")
                        }
                        .buttonStyle(.webGhost).controlSize(.small)
                        Button("+ 新建记忆") {
                            Task { await state.openMemoryForm(nil) }
                        }
                        .buttonStyle(.webGhost).controlSize(.small)
                    }
                    if state.ui.memLoading {
                        ProgressView().controlSize(.mini)
                    }
                    if state.ui.memEntries.isEmpty && !state.ui.memLoading {
                        Text("暂无记忆（模型可用 Remember 写入，或点「新建记忆」）")
                            .font(.system(size: 11)).foregroundStyle(DS.faint)
                    }
                    ForEach(Array(state.ui.memEntries.enumerated()), id: \.offset) { _, e in
                        HStack(spacing: 6) {
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 5) {
                                    badge(e["scope"].text == "user" ? "用户级" : "项目级",
                                          e["scope"].text == "user" ? DS.accent2 : DS.accent)
                                    Text(e["title"].text.isEmpty ? e["name"].text : e["title"].text)
                                        .font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                                        .lineLimit(1).truncationMode(.tail)
                                }
                                Text(memoryBits(e)).font(DS.mono(10)).foregroundStyle(DS.dim2)
                                    .lineLimit(1).truncationMode(.tail)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                            Spacer(minLength: 4)
                            Button("编辑") { Task { await state.openMemoryForm(e) } }
                                .buttonStyle(.webMini)
                            Button("删除") { confirmDeleteMemory(e) }
                                .buttonStyle(.webMini).foregroundStyle(DS.err)
                        }
                        .padding(.vertical, 3)
                    }
                    if state.ui.memFormOpen { memoryForm }
                    Text("记忆以 Markdown 存于项目 memory/ 或用户记忆目录，改动下一轮注入生效；写入/删除均即时落盘。")
                        .font(.system(size: 10)).foregroundStyle(DS.faint)
                }
            }
            .padding(DS.gapL)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(DS.bg)
        .task { await state.loadMemory() }
    }

    private func memoryBits(_ e: J) -> String {
        var bits: [String] = []
        if !e["type"].text.isEmpty { bits.append(e["type"].text) }
        if !e["written_at"].text.isEmpty { bits.append("更新 " + e["written_at"].text) }
        if !e["name"].text.isEmpty { bits.append(e["name"].text + ".md") }
        bits.append("\(e["size"].intOr(0))B")
        return bits.joined(separator: " · ")
    }

    private var memoryForm: some View {
        VStack(alignment: .leading, spacing: 6) {
            formRow("层级", Picker("", selection: state.binding(\.ui.memDraftScope)) {
                Text("项目级").tag("project")
                Text("用户级").tag("user")
            }.labelsHidden().disabled(state.ui.memEditingName != nil))
            formRow("标题", TextField("标题（如：构建命令约定）", text: state.binding(\.ui.memDraftTitle))
                .textFieldStyle(.roundedBorder))
            formRow("类型", TextField("type（如 经验 / 约束 / user / note）", text: state.binding(\.ui.memDraftType))
                .textFieldStyle(.roundedBorder))
            VStack(alignment: .leading, spacing: 4) {
                Text("正文（Markdown，改动下一轮注入生效）").font(.system(size: 11)).foregroundStyle(DS.dim)
                TextEditor(text: state.binding(\.ui.memDraftBody))
                    .font(DS.mono(11))
                    .scrollContentBackground(.hidden)
                    .frame(minHeight: 150)
                    .padding(4)
                    .background(DS.panel2, in: RoundedRectangle(cornerRadius: 5))
                    .overlay(RoundedRectangle(cornerRadius: 5).stroke(DS.line, lineWidth: 1))
            }
            HStack(spacing: 8) {
                Button("保存记忆") { Task { await state.saveMemoryDraft() } }.buttonStyle(.webPrimary)
                Button("取消") {
                    state.ui.memFormOpen = false
                    state.ui.memEditingName = nil
                    state.ui.memEditingScope = ""
                }.buttonStyle(.webGhost)
            }
        }
        .padding(10)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.accent, lineWidth: 1))
    }

    private func confirmDeleteMemory(_ e: J) {
        let name = e["name"].text
        let scopeText = e["scope"].text == "user" ? "用户级" : "项目级"
        let a = NSAlert()
        a.messageText = "删除记忆 \(name)（\(scopeText)）？"
        a.informativeText = "将永久删除该记忆的 Markdown 文件，下一轮起不再注入。"
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteMemory(e) }
        }
    }

    private func mcpBits(_ sv: J) -> String {
        let st = sv["state"].text.isEmpty ? "?" : sv["state"].text
        let tools = sv["tools"].intOr(-1) >= 0 ? "\(sv["tools"].intOr(0))" : "?"
        var s = "\(st) · 工具 \(tools)"
        if !sv["error"].text.isEmpty { s += " · \(sv["error"].text)" }
        return s
    }

    private func modelBits(_ mo: J) -> String {
        let sym = mo["price_currency"].text == "USD" ? "$" : "¥"
        let win = mo["context_window"].intOr(0)
        var s = win >= 1000 ? "\(win / 1000)k" : "\(win)"
        if mo["vision"].boolOr() { s += " · 视觉" }
        s += mo["input_price"].exists && !(mo["input_price"].raw is NSNull)
            ? " · \(sym)\(mo["input_price"].text)/\(sym)\(mo["output_price"].text) 每百万token"
            : " · 未定价"
        if mo["key_configured"].boolOr(true) == false { s += " · 未配Key" }
        return s
    }

    private func openModelForm(_ mo: J?) {
        state.ui.modelEditing = mo?["name"].text
        state.ui.mDraftName = mo?["name"].text ?? ""
        state.ui.mDraftURL = mo?["base_url"].text ?? ""
        state.ui.mDraftWin = mo == nil || mo!["context_window"].intOr(0) == 0 ? "" : "\(mo!["context_window"].intOr(128_000))"
        state.ui.mDraftEnv = mo?["api_key_env"].text ?? ""
        state.ui.mDraftVis = mo?["vision"].boolOr() ?? false
        state.ui.modelFormOpen = true
    }

    private var modelForm: some View {
        VStack(alignment: .leading, spacing: 6) {
            formRow("名称", TextField("字母数字 _-", text: state.binding(\.ui.mDraftName))
                .textFieldStyle(.roundedBorder).disabled(state.ui.modelEditing != nil))
            formRow("地址", TextField("https://…/v1", text: state.binding(\.ui.mDraftURL))
                .textFieldStyle(.roundedBorder))
            formRow("窗口", TextField("context_window（默认 128000）", text: state.binding(\.ui.mDraftWin))
                .textFieldStyle(.roundedBorder))
            formRow("Key env", TextField("默认 CODEAGENT_API_KEY", text: state.binding(\.ui.mDraftEnv))
                .textFieldStyle(.roundedBorder))
            Toggle("视觉", isOn: state.binding(\.ui.mDraftVis))
                .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
            HStack(spacing: 8) {
                Button("保存") { Task { await state.saveModelDraft() } }.buttonStyle(.webPrimary)
                Button("取消") { state.ui.modelFormOpen = false }.buttonStyle(.webGhost)
            }
        }
        .padding(10)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.accent, lineWidth: 1))
    }

    private func openMCPForm(_ name: String?) {
        state.ui.mcpEditing = name
        state.ui.pDraftName = name ?? ""
        state.ui.pDraftCmd = ""
        state.ui.pDraftArgs = ""
        state.ui.pDraftURL = ""
        state.ui.pDraftEnv = ""
        state.ui.pDraftDis = false
        state.ui.mcpFormOpen = true
    }

    private var mcpForm: some View {
        VStack(alignment: .leading, spacing: 6) {
            formRow("名称", TextField("字母数字 _-", text: state.binding(\.ui.pDraftName))
                .textFieldStyle(.roundedBorder).disabled(state.ui.mcpEditing != nil))
            formRow("command", TextField("stdio 必填，与 url 二选一", text: state.binding(\.ui.pDraftCmd))
                .textFieldStyle(.roundedBorder))
            formRow("args", TextField("每行一个", text: state.binding(\.ui.pDraftArgs))
                .textFieldStyle(.roundedBorder))
            formRow("url", TextField("streamable-http 必填", text: state.binding(\.ui.pDraftURL))
                .textFieldStyle(.roundedBorder))
            formRow("env", TextField("JSON 对象，可空", text: state.binding(\.ui.pDraftEnv))
                .textFieldStyle(.roundedBorder))
            Toggle("禁用", isOn: state.binding(\.ui.pDraftDis))
                .toggleStyle(.switch).controlSize(.mini).font(.system(size: 11))
            HStack(spacing: 8) {
                Button("保存并连接") { Task { await state.saveMCPCDraft() } }.buttonStyle(.webPrimary)
                Button("取消") { state.ui.mcpFormOpen = false }.buttonStyle(.webGhost)
            }
        }
        .padding(10)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.accent, lineWidth: 1))
    }

    private func formRow(_ label: String, _ field: some View) -> some View {
        HStack(spacing: 8) {
            Text(label).font(.system(size: 11)).foregroundStyle(DS.dim).frame(width: 64, alignment: .leading)
            field
        }
    }

    private func confirmDeleteModel(_ name: String) {
        let a = NSAlert()
        a.messageText = "删除模型 \(name)？"
        a.informativeText = "仅删除连接配置；Key 文件不会被改动。"
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteModelRow(name) }
        }
    }

    private func confirmDeleteMCP(_ name: String) {
        let a = NSAlert()
        a.messageText = "删除 MCP server \(name)？"
        a.informativeText = "将从用户级 settings.json 移除并断开连接。"
        a.addButton(withTitle: "删除")
        a.addButton(withTitle: "取消")
        if a.runModal() == .alertFirstButtonReturn {
            Task { await state.deleteMCPRow(name) }
        }
    }

    private func badge(_ text: String, _ color: Color) -> some View {
        Text(text).font(.system(size: 10, weight: .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 6).padding(.vertical, 2)
            .background(color.opacity(0.12), in: Capsule())
    }

    private var aboutTab: some View {
        VStack(alignment: .leading, spacing: DS.gapS) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "terminal", color: DS.accent2, size: 30)
                VStack(alignment: .leading, spacing: 1) {
                    Text("code-agent 原生客户端").font(.headline)
                    Text(state.backend.base.absoluteString)
                        .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                }
            }
            Divider().padding(.vertical, 4)
            aboutRow("antenna.radiowaves.left.and.right", "事件流：SSE + Last-Event-ID 断线补发")
            aboutRow("hand.raised", "审批：横幅/卡片按钮点击即生效，不验指纹")
            aboutRow("keyboard", "快捷键：⌥⌘A 唤出窗口 · ⌘↵ 发送 · ⌘. 中断")
            aboutRow("key", "凭据：Keychain（service com.codeagent.native）")
            Spacer()
        }
        .padding(DS.gapL)
    }

    private func aboutRow(_ symbol: String, _ text: String) -> some View {
        HStack(spacing: DS.gapS) {
            Image(systemName: symbol).font(.system(size: 12)).foregroundStyle(DS.sub)
                .frame(width: 20)
            Text(text).font(.system(size: 12)).foregroundStyle(DS.sub)
        }
    }
}

// MARK: - 菜单栏弹出视图

struct MenuBarView: View {
    let state: AppState
    let onOpen: () -> Void
    let onQuit: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: DS.gapS) {
            HStack(spacing: DS.gapS) {
                IconChip(symbol: "terminal", color: DS.accent2, size: 22)
                Text("code-agent").font(.callout.weight(.semibold))
                Spacer()
                Button {
                    onQuit()
                } label: {
                    Image(systemName: "power").font(.system(size: 11))
                }
                .buttonStyle(.borderless).foregroundStyle(DS.sub).help("退出")
            }
            HStack(spacing: DS.gapM) {
                Stat(label: "今日成本", value: String(format: "¥%.2f", state.todayCost))
                Stat(label: "运行中", value: "\(state.live.count)")
                Stat(label: "待审批", value: "\(state.pendingCount)",
                     color: state.pendingCount > 0 ? DS.warn : DS.fg)
                Spacer()
            }
            .frame(maxWidth: .infinity)
            Rectangle().fill(DS.line).frame(height: 1)
            if state.live.isEmpty {
                Text("没有运行中的会话").font(.caption).foregroundStyle(DS.faint).padding(.vertical, 4)
            }
            ForEach(state.live) { s in
                Button {
                    state.select(s.id)
                    onOpen()
                } label: {
                    HStack(spacing: 6) {
                        Circle().fill(DS.stateColor(s.state)).frame(width: 6, height: 6)
                        Text(s.title).font(.system(size: 12)).lineLimit(1)
                        Spacer()
                        if s.pending > 0 {
                            Text("\(s.pending)").font(.system(size: 10, weight: .bold))
                                .foregroundStyle(hex(0x1A1200)).padding(.horizontal, 5).padding(.vertical, 1)
                                .background(DS.warn, in: Capsule())
                        }
                        Text(s.mode).font(.system(size: 10)).foregroundStyle(DS.faint)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            Rectangle().fill(DS.line).frame(height: 1)
            HStack(spacing: DS.gapS) {
                Button {
                    onOpen()
                } label: {
                    Label("主窗口", systemImage: "macwindow").frame(maxWidth: .infinity)
                }
                .buttonStyle(.webGhost)
                Button {
                    Task { await state.refreshSessions() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise").frame(maxWidth: .infinity)
                }
                .buttonStyle(.webGhost)
            }
            .controlSize(.small)
        }
        .padding(DS.gapM)
        .frame(width: 320)
        .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rLG, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rLG, style: .continuous).stroke(DS.line2, lineWidth: 1))
    }
}
