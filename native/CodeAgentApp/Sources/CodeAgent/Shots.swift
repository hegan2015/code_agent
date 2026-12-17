import SwiftUI
import AppKit

// MARK: - 离屏渲染自检
//
// 这台机器没给终端「屏幕录制」权限，screencapture 拿不到画面。
// 用 SwiftUI 的 ImageRenderer 把视图离屏渲染成 PNG，才能对着真实布局改样式。
// 用法：CodeAgent --shot <timeline|key|approvals|files|checkpoints|changes|changes-split|shots|sidebar|full|new|settings|menubar>
//
// 注意：NavigationSplitView / .toolbar 依赖真实窗口，离屏渲染会 fatal，
// 所以「整窗」用 HStack 拼侧栏 + 详情来近似。

nonisolated(unsafe) var shotState: AppState?

@MainActor
func runShot() {
    let args = CommandLine.arguments
    let target = args.firstIndex(of: "--shot")
        .flatMap { args.indices.contains($0 + 1) ? args[$0 + 1] : nil } ?? "timeline"
    let app = NSApplication.shared
    app.setActivationPolicy(.prohibited)
    let s = AppState()
    shotState = s
    Task { @MainActor in
        await s.refreshModels()
        await s.refreshSessions()
        // 多个 live 会话时指定要截的那一个，避免默认选中列表首位
        if let sid = ProcessInfo.processInfo.environment["CA_SHOT_SESSION"], !sid.isEmpty {
            s.select(sid)
        }
        if let id = s.selectedID {
            await s.loadSnapshot(id)
            await s.refreshApprovals(id)
            await s.loadCheckpoints()
            await s.loadTree(path: "")
        }
        if target == "management-compact" { await s.loadManagement() }
        if target == "memory" || target == "memory-open" { await s.loadMemory() }
        if target == "memory-open", let e = s.ui.memEntries.first {
            await s.openMemoryForm(e)
            print("[shot] memory-open name=\(e["name"].text) title=\(s.ui.memDraftTitle) body=\(s.ui.memDraftBody.count) err=\(s.failure ?? "-")")
        }
        if target.hasPrefix("live") {
            // 不注入样本：等 SSE 连上，看真实事件驱动出来的状态
            // 服务端回放已合并 subagent_progress（21 万条 → 2.6 万条，2s 内发完），等 5s 足够
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            print("[shot] live timeline=\(s.timeline.count) turnSteps=\(s.turnSteps.count) "
                  + "turnTasks=\(s.turnTasks.count) tasks=\(s.tasks.count) startRound=\(String(describing: s.turnStartRound)) "
                  + "turnFiles=\(s.turnFiles.count) \(s.turnFiles.map(\.path).prefix(6)) "
                  + s.turnTasks.prefix(3).map { "[\($0.status)|\($0.text.prefix(18))]" }.joined())
            let cards = s.timeline.filter { $0.event == "result" }
            print("[shot] result cards=\(cards.count) last=\(cards.last.map { "\($0.turnFilesSnap.count) files" } ?? "-") "
                  + "history=\(s.turnHistory.count)")
            // 改动面板要等异步补全整份源码，必须在 await 上下文里预选；RunLoop 里等不到 MainActor 任务
            if target == "live-agg", let want = ProcessInfo.processInfo.environment["CA_FILE"],
               !want.isEmpty, let hit = s.allHistoryFiles.first(where: { $0.file.path == want }) {
                s.ui.tab = 3
                s.ui.changesMeta = J(["is_repo": false])
                s.ui.changes = []
                s.ui.chgScope = -2
                if ProcessInfo.processInfo.environment["CA_ONLY"] == "1" { s.ui.diffScopeAll = false }
                s.selectAllHistoryChange(hit.file, setIndex: hit.set)
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
            // 事件流「对比」：非 git 工作区里点某个文件的对比，必须停在点中的文件上，
            // 不能被 loadGitDiff 的 -2 回退改选聚合列表第一个文件
            if target == "live-item-diff" {
                s.ui.tab = 3
                s.ui.changesMeta = J(["is_repo": false])
                s.ui.changes = []
                s.ui.chgScope = -2
                let want = ProcessInfo.processInfo.environment["CA_FILE"] ?? ""
                if let item = s.timeline.last(where: {
                    let cp = $0.changePath ?? ""
                    return !cp.isEmpty && (want.isEmpty || cp.contains(want))
                }) {
                    s.showItemDiff(item)
                    await s.loadGitDiff()
                    print("[shot] item-diff want=[\(want)] path=\(s.ui.changePath ?? "-") "
                          + "scope=\(s.ui.chgScope) before=\(s.ui.changeBefore?.count ?? -1) "
                          + "after=\(s.ui.changeAfter?.count ?? -1)")
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                }
            }
        } else {
            ShotData.fill(s)
            try? await Task.sleep(nanoseconds: 500_000_000)
            ShotData.fill(s)
        }
        ShotData.render(target: target, state: s)
        print("[shot] DONE target=\(target)")
        exit(0)
    }
    app.run()
}

@MainActor
func shot<V: View>(_ view: V, _ name: String, _ w: CGFloat, _ h: CGFloat) {
    // ImageRenderer 渲不了 AppKit 背书的容器（List / TabView / TextEditor 会塌成占位符），
    // 改成真实离屏窗口 + CALayer.render：视图树是真的，截图才是真的。
    let host = NSHostingView(rootView: view)
    host.frame = NSRect(x: 0, y: 0, width: w, height: h)
    host.wantsLayer = true
    // 超出窗高的滚动内容会越界涂抹进 layer.render 的位图，必须按宿主边界裁切
    host.layer?.masksToBounds = true
    let win = NSWindow(contentRect: NSRect(origin: .zero, size: NSSize(width: w, height: h)),
                       styleMask: [.borderless], backing: .buffered, defer: false)
    // 离屏窗口没有用户偏好可继承，AppKit 背书控件（TextEditor/TabView）会按浅色画
    win.appearance = NSAppearance(named: .darkAqua)
    win.contentView = host
    win.layoutIfNeeded()
    host.layoutSubtreeIfNeeded()
    win.display()
    // onAppear 里的 scrollTo / 异步布局要过一轮主线程才落位，截图前给 0.2s 并重排
    RunLoop.main.run(until: Date().addingTimeInterval(0.2))
    win.layoutIfNeeded()
    host.layoutSubtreeIfNeeded()
    win.display()
    guard let layer = host.layer else {
        print("[shot] 无 layer \(name)")
        return
    }
    let scale: CGFloat = 2
    let pw = Int(w * scale), ph = Int(h * scale)
    guard let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: pw, pixelsHigh: ph,
                                     bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                                     colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 32),
          let ctx = NSGraphicsContext(bitmapImageRep: rep) else {
        print("[shot] 位图分配失败 \(name)")
        return
    }
    rep.size = NSSize(width: w, height: h)
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = ctx
    // 位图上下文 y 轴向下，layer 坐标 y 轴向上：先翻回来再缩放，否则截图上下颠倒
    ctx.cgContext.translateBy(x: 0, y: h * scale)
    ctx.cgContext.scaleBy(x: scale, y: -scale)
    layer.render(in: ctx.cgContext)
    NSGraphicsContext.restoreGraphicsState()
    guard let tiff = rep.tiffRepresentation, let out = NSBitmapImageRep(data: tiff),
          let png = out.representation(using: .png, properties: [:]) else {
        print("[shot] 编码失败 \(name)")
        return
    }
    let path = "/tmp/\(name).png"
    try? png.write(to: URL(fileURLWithPath: path))
    print("[shot] \(path) \(pw)x\(ph)")
    win.close()
}

/// 样本数据 + 渲染分派
@MainActor
enum ShotData {

    static func fill(_ s: AppState) {
        s.timeline = timeline()
        if let md = s.timeline.firstIndex(where: { $0.event == "message" && $0.detail.hasPrefix("## ") }) {
            s.ui.expanded.insert(s.timeline[md].id)
        }
        s.turnSteps = [
            TurnStep(status: "done", text: "读 PermissionChain 第 40 层展开点"),
            TurnStep(status: "running", text: "把 $()、子壳、for 循环拆成原子命令"),
            TurnStep(status: "pending", text: "跑权限测试套件回归"),
        ]
        s.turnTasks = [
            TurnStep(status: "in_progress", text: "提取 asm:14400 节字表 → model/PlayerSprite.java"),
            TurnStep(status: "pending", text: "Renderer 改用 gfxOffset 画 CHR（含 BG 表基址 +256）"),
            TurnStep(status: "completed", text: "编译校验上轮未完成的选帧改动"),
            TurnStep(status: "dropped", text: "废弃旧调色板映射方案"),
        ]
        s.turnFiles = [
            TurnFile(path: "src/main/java/com/codeagent/permission/PermissionChain.java", add: 38, del: 12,
                     before: "// scaffold", after: "// expanded"),
            TurnFile(path: "src/main/java/com/codeagent/permission/BashTokenizer.java", add: 96, del: 4,
                     before: "// scaffold", after: "// expanded"),
            TurnFile(path: "mario/src/ui/MarioGame.java", add: 2, del: 2,
                     before: "int x = 1;", after: "int x = 2;"),
        ]
        s.approvals = [approval(), dangerousApproval()]
        s.ui.onlyImportant = false
        s.ui.previewPath = "snake/docs/01-requirements.md"
        // 目录树样本与预览对齐：文件面板截图里能看到「定位到当前文件」的高亮行
        s.ui.filePath = "snake/docs"
        let docTree: [[String: Any]] = [
            ["name": "01-requirements.md", "path": "snake/docs/01-requirements.md", "dir": false, "size": 2310],
            ["name": "02-design.md", "path": "snake/docs/02-design.md", "dir": false, "size": 5120],
            ["name": "diagrams", "path": "snake/docs/diagrams", "dir": true, "children": [] as [Any]],
        ]
        s.tree = J(["path": "snake/docs/", "depth": 1, "children": docTree])
        s.ui.previewData = """
        # 贪吃蛇 · 需求文档

        ## 1. 项目定位

        一个**零依赖、可离线运行**的桌面贪吃蛇游戏。

        | 用户 | 场景 | 关心什么 |
        | --- | --- | --- |
        | 自己/同事 | 编译完随手玩两局 | 启动快、不报错 |
        """ .data(using: .utf8)
        s.ui.changesMeta = J(["is_repo": true, "branch": "main", "base": "HEAD", "count": 4])
        s.ui.changes = [
            J(["path": "src/main/java/com/codeagent/permission/BashTokenizer.java", "status": "modified",
               "before": before, "after": after]),
            J(["path": "src/test/java/com/codeagent/permission/PermissionChainTest.java", "status": "modified",
               "before": "    // 25 个用例\n", "after": "    // 32 个用例\n    @Test\n    void loopsAreExpanded() {}\n"]),
            J(["path": "docs/详细设计.md", "status": "added", "before": "", "after": "## 3.4 结构展开\n"]),
            J(["path": "target/code-agent-1.0.0.jar", "status": "modified", "binary": true,
               "skipped": "二进制文件，不比对内容"]),
        ]
        s.ui.changePath = "src/main/java/com/codeagent/permission/BashTokenizer.java"
        s.ui.changeBefore = before
        s.ui.changeAfter = after
        s.ui.cpDiffPath = "第 118 轮之前 → 现在 · PermissionChain.java"
        s.ui.cpDiffBefore = before
        s.ui.cpDiffAfter = after
        s.ui.shots = [
            J(["name": "shot-001.png", "bytes": 184_320, "modified": 1_764_000_000_000]),
            J(["name": "shot-002.png", "bytes": 92_416, "modified": 1_764_000_900_000]),
        ]
        s.ui.shotName = "shot-001.png"
        s.ui.shotImage = image()
        s.ui.newWorkspace = "/Users/hegan/codeagent-workspace"
        s.ui.newMode = "AUTO"
        s.ui.newModel = s.models.first?.id ?? "auto"
        s.ui.baseURLDraft = Backend.defaultBase
        s.ui.tokenDraft = ""
        s.ui.keychainAccounts = Keychain.accounts()
        s.turnHistory = [TurnChangeSet(time: "21:37", rounds: 9, endRound: 2746, files: [
            TurnFile(path: "src/main/java/com/codeagent/permission/Expander.java", add: 214, del: 0,
                     before: "", after: "public final class Expander { /* 新文件 */ }"),
            TurnFile(path: "docs/详细设计.md", add: 12, del: 3, before: "## 3.4\n", after: "## 3.4 结构展开\n"),
        ])]
        s.ui.monitorTasks = [
            J(["kind": "bash", "id": "b-01", "command": "./mvnw -o -q test -Dtest=PermissionChainTest",
               "status": "running", "elapsed_ms": 42_300.0]),
            J(["kind": "bash", "id": "b-02", "command": "git push origin main",
               "status": "exited", "exit_code": 0, "elapsed_ms": 3_100.0]),
            J(["kind": "subagent", "task_id": "t-8f13", "description": "考古 PermissionChain",
               "status": "running", "type": "Explore", "round": 6, "max_rounds": 30,
               "completed_tools": 14, "elapsed_ms": 8_200.0, "current_tool": "grep"]),
            J(["kind": "subagent", "task_id": "t-2a90", "description": "整理测试矩阵",
               "status": "completed", "type": "general-purpose", "round": 4, "max_rounds": 30,
               "completed_tools": 9, "failed_tools": 0, "elapsed_ms": 15_400.0]),
        ]
        s.ui.monitorTeams = [
            J(["name": "权限加固小组", "team_id": "tm-1", "terminated": false,
               "lead": "钟帷幄", "members": [["name": "石磐安"], ["name": "查无漏"]]]),
        ]
        s.ui.mgModels = [
            J(["name": "deepseek-v4-pro", "base_url": "https://api.deepseek.com",
               "context_window": 128_000, "vision": false, "key_configured": true,
               "input_price": 9.0, "output_price": 27.0, "price_currency": "CNY",
               "api_key_env": "DEEPSEEK_API_KEY"]),
            J(["name": "qwen3.8-flash", "base_url": "https://dashscope.aliyuncs.com/compatible-mode/v1",
               "context_window": 256_000, "vision": true, "key_configured": false,
               "input_price": 0.8, "output_price": 2.7, "price_currency": "CNY",
               "api_key_env": "DASHSCOPE_API_KEY"]),
        ]
        s.ui.mgKeyDir = "~/.config/code-agent"
        s.ui.mgMCP = [
            J(["name": "builtin", "state": "connected", "tools": 17]),
            J(["name": "node-repl", "state": "connected", "tools": 5]),
            J(["name": "legacy-db", "state": "error", "error": "spawn psql ENOENT"]),
        ]
        s.ui.mgMCPMeta = "工具 22 · 懒加载 开"
        s.ui.mgSkills = [
            J(["name": "security-scan", "description": "仓库安全扫描（L2/L3/L4）",
               "scope": "user", "loaded": true, "allowed_tools": "Read,Grep,Bash"]),
            J(["name": "qoder-canvas:canvas", "description": "交互式可视化",
               "scope": "plugin", "loaded": false]),
        ]
        s.ui.mgResident = "常驻 4 个 · 会话可再加载"
        s.ui.compactEnabled = true
        s.ui.compactAdaptive = true
        s.ui.compactEvict = "0.55"
        s.ui.compactSummary = "0.85"
        s.ui.diagMetrics = J([
            "uptime_s": 7_420.5,
            "summary": [
                "rounds": 5_402, "llm_calls": 6_118,
                "prompt_tokens": 372_100_000, "completion_tokens": 4_610_000, "cached_tokens": 331_900_000,
                "cache_hit_ratio": 0.892,
                "ttft": ["avg_ms": 820.0, "p50_ms": 690.0, "p95_ms": 2_140.0, "p99_ms": 3_860.0, "count": 6_118],
                "llm_latency": ["avg_ms": 4_120.0, "p50_ms": 3_400.0, "p95_ms": 9_800.0, "p99_ms": 18_200.0, "count": 6_118],
                "tool_calls": 7_210,
                "tool_latency": ["avg_ms": 340.0, "p50_ms": 120.0, "p95_ms": 1_560.0, "p99_ms": 4_200.0, "count": 7_210],
                "compactions": 14, "no_progress_warns": 3, "no_progress_blocks": 1,
            ],
        ])
    }

    /// 离屏验证要把按终态折叠的执行卡/步卡展开（真实交互中用户点标题即可）
    static func openAllTurns(_ s: AppState, expandTools: Bool = false) {
        for it in s.timeline {
            if it.event == "thinking" { s.ui.turnOverride[it.id] = true }
            if it.event == "tool_call" {
                if ["WriteFile", "EditFile", "Write", "Edit"].contains(it.toolName ?? "") {
                    s.ui.stepOverride[it.id] = true
                }
                if expandTools, it.before != nil || it.after != nil || !(it.resultText ?? "").isEmpty {
                    s.ui.expanded.insert(it.id)
                }
            }
        }
    }

    static func render(target: String, state s: AppState) {
        switch target {
        case "live":
            s.ui.tab = 0
            shot(SessionDetailView(state: s), "ca_live", 1180, 900)
        case "live-tall":
            // 实时会话的高窗口渲染：够高才能看到整段「正在执行中」卡的层级结构
            s.ui.tab = 0
            shot(SessionDetailView(state: s).frame(width: 1180, height: 2600), "ca_live_tall", 1180, 2600)
        case "live-tail":
            // 只保留最后一条用户消息及其后的事件：离屏滚动停在顶部，截到这里才看得到运行中的卡
            s.ui.tab = 0
            if let i = s.timeline.lastIndex(where: { $0.event == "user_message" }) {
                s.timeline = Array(s.timeline[i...])
            }
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1600), "ca_live_tail", 1180, 1600)
        case "live-done":
            // 最后一个「已收口」的轮次（user_message → result），验证完成卡秒数与默认收起层级
            s.ui.tab = 0
            if let r = s.timeline.lastIndex(where: { $0.event == "result" }),
               let u = s.timeline[..<r].lastIndex(where: { $0.event == "user_message" }) {
                s.timeline = Array(s.timeline[u...r])
            }
            shot(SessionDetailView(state: s).frame(width: 1180, height: 800), "ca_live_done", 1180, 800)
        case "live-result-turn":
            // 指定轮次的结果卡（CA_TURN，默认 229）：「变更文件 · N」必须来自服务端权威清单，
            // 而不是本地事件累计——重启/续传后同一张卡不能变数
            s.ui.tab = 0
            let want = Int(ProcessInfo.processInfo.environment["CA_TURN"] ?? "229") ?? 229
            s.timeline = s.timeline.filter {
                $0.event == "result" && $0.payload["turn_rounds"].int == want
            }
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1700), "ca_result_turn", 1180, 1700)
        case "live-summary":
            // 实时会话的「本轮概览」浮层：台账是跨轮全量，必须按 turn_start_round 过滤
            s.ui.tab = 0
            s.ui.turnSummaryOpen = true
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1000), "ca_live_summary", 1180, 1000)
        case "live-agg":
            // 非 git 工作区：改动面板默认展示全部历史变更（事件快照）
            s.ui.tab = 3
            s.ui.changesMeta = J(["is_repo": false])
            s.ui.changes = []
            s.ui.chgScope = -2
            let want = ProcessInfo.processInfo.environment["CA_FILE"] ?? ""
            // 已在 runShot 预选并补全时不再重置，否则正文又被打回空
            if s.ui.changeBefore == nil && s.ui.changeAfter == nil {
                if !want.isEmpty,
                   let hit = s.allHistoryFiles.first(where: { $0.file.path == want }) {
                    s.selectAllHistoryChange(hit.file, setIndex: hit.set)
                } else if let f = s.allHistoryFiles.first {
                    s.selectAllHistoryChange(f.file, setIndex: f.set)
                }
            }
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1000), "ca_live_agg", 1180, 1000)
        case "live-item-diff":
            // 预选在 runShot 的异步段完成（要 await 后端），这里只渲染
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1000), "ca_live_item_diff", 1180, 1000)
        case "live-agg-deep":
            // 选中列表深处（第 60 个）文件：验证进入对比面板时列表会滚到对应行
            s.ui.tab = 3
            s.ui.changesMeta = J(["is_repo": false])
            s.ui.changes = []
            s.ui.chgScope = -2
            let files = s.allHistoryFiles
            if files.count > 60 {
                let hit = files[60]
                s.selectAllHistoryChange(hit.file, setIndex: hit.set)
            }
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1000), "ca_live_agg_deep", 1180, 1000)
        case "timeline":
            s.ui.tab = 0
            openAllTurns(s)
            shot(SessionDetailView(state: s), "ca_timeline", 1180, 2750)
        case "md-table":
            // 消息里的 Markdown 表格必须渲染成列对齐表格，不能原样吐 |
            let src = """
            剩 8 项：

            | 项 | id | 现状 |
            |---|------|------|
            | P0-3 | t_74d3bc76 | 地形+草地已接（Renderer.java:181–217、372）。坦克/子弹/道具/特效/HUD 未接。取证已完备，正在写代码 |
            | P1-1 | t_065b19d4 | 未动，ROM 串 0x52c6/0x52cf 已证实清单形态 |
            | P1-2 | t_4ac2d918 | 未动，GameState 现 7 态缺 NAMCO_INTRO |

            台账核对：共 22 项，完成 11，未完成 8 项。
            """
            shot(ScrollView { MDBlocksView(source: src).padding(20) }
                    .frame(width: 1180, height: 620), "ca_md_table", 1180, 620)
        case "think-replay":
            // 回放历史：服务端把 thinking/thinking_ms 挂在 assistant message 上，客户端合成「已思考」行
            s.ui.tab = 0
            s.snapshot = J(["state": "IDLE", "mode": "ASK", "model": "auto", "title": "思考回放"])
            s.timeline = []
            if let u = TimelineItem.from(event: "user_message", payload: J([
                "text": "把权限链第 40 层的 Bash 豁免扩展到 $() 和 for 循环。",
                "ts": "2026-12-04T18:39:58Z"]), maxDetail: 4000) {
                s.timeline.append(u)
            }
            let samples: [(ms: Int, thinking: String, answer: String)] = [
                (4200, "先读 PermissionChain 的第 40 层，确认展开点插在切分之前还是之后；再决定 atoms() 的失败语义：展不出即询问，绝不静默放行。",
                 "第 40 层扩展点已定位，先插在 split() 之前。"),
                (2600, "随后补一组回归用例覆盖 $()、子壳与 for 循环，并在提交前跑全量自测。",
                 "用例已补齐，自测全绿。"),
            ]
            for (i, sample) in samples.enumerated() {
                let ts = "2026-12-04T18:40:0\(i)Z"
                if let t = TimelineItem.replayThinking(fromMessage: J([
                    "role": "assistant", "message_id": "m_th\(i)", "thinking": sample.thinking,
                    "thinking_ms": sample.ms, "ts": ts]), maxDetail: 4000) {
                    s.timeline.append(t)
                }
                if let m = TimelineItem.from(event: "message", payload: J([
                    "role": "assistant", "message_id": "m_th\(i)", "content": sample.answer,
                    "ts": ts]), maxDetail: 4000) {
                    s.timeline.append(m)
                }
                if i == 0, let tc = TimelineItem.from(event: "tool_call", payload: J([
                    "name": "Bash", "round": 11, "tool_use_id": "t1",
                    "args": ["command": "mvn -o -q test -Dtest=PermissionChainTest"],
                    "ts": "2026-12-04T18:40:05Z"]), maxDetail: 4000) {
                    s.timeline.append(tc)
                }
            }
            if let r = TimelineItem.from(event: "result", payload: J([
                "status": "success", "stop_reason": "completed", "turn_rounds": 12,
                "ts": "2026-12-04T18:40:10Z"]), maxDetail: 4000) {
                s.timeline.append(r)
            }
            s.ui.allDetail = true
            s.approvals = []
            shot(SessionDetailView(state: s).frame(width: 1180, height: 820), "ca_think_replay", 1180, 820)
        case "composer":
            // 离屏宿主按理想尺寸布局会裁掉 composer，须显式 frame 把整窗压回 900
            s.ui.tab = 0
            s.timeline = []
            s.snapshot = J(["state": "IDLE", "mode": "ASK", "model": "auto"])
            s.input = ""
            shot(SessionDetailView(state: s).frame(width: 1180, height: 900), "ca_composer", 1180, 900)
        case "composer-busy":
            s.ui.tab = 0
            s.timeline = []
            s.snapshot = J(["state": "RUNNING", "mode": "ASK", "model": "auto"])
            s.ui.steer = true
            s.input = "把碰撞盒再收窄一点"
            shot(SessionDetailView(state: s).frame(width: 1180, height: 900), "ca_composer_busy", 1180, 900)
        case "slash":
            // 输入「/」时的命令补全弹层（B/S .suggest 同构）
            s.ui.tab = 0
            s.timeline = []
            s.snapshot = J(["state": "IDLE", "mode": "ASK", "model": "auto"])
            s.commands = [
                CommandInfo(name: "help", description: "命令目录与当前能力概览", hint: "[命令名]", kind: "CONTROL"),
                CommandInfo(name: "clear", description: "清空上下文、任务台账与本轮步骤", hint: "", kind: "CONTROL"),
                CommandInfo(name: "compact", description: "立即压缩上下文", hint: "[聚焦指示]", kind: "CONTROL"),
                CommandInfo(name: "model", description: "查看或切换模型（下一轮生效）", hint: "[模型名]", kind: "CONTROL"),
                CommandInfo(name: "mode", description: "查看或切换权限模式（升权需审批）", hint: "[模式]", kind: "CONTROL"),
                CommandInfo(name: "init", description: "扫描工作区生成 AGENTS.md 草稿", hint: "", kind: "PROMPT"),
            ]
            s.input = "/"
            shot(SessionDetailView(state: s).frame(width: 1180, height: 900), "ca_slash", 1180, 900)
        case "timeline-running":
            // 只保留 result 之前的过程事件：验证「正在执行中」头部、运行中徽标与实时秒表
            s.ui.tab = 0
            s.timeline = s.timeline.filter { $0.event != "result" && $0.event != "permission_result" }
            shot(SessionDetailView(state: s), "ca_timeline_running", 1180, 2750)
        case "timeline-events":
            s.ui.tab = 0
            s.timeline = s.timeline.filter { ["compacting", "compressed", "error"].contains($0.event) }
            // 展开第一条带摘要的压缩行，验证「查看压缩摘要」就地展开
            for it in s.timeline where it.event == "compressed" && !it.detail.isEmpty {
                s.ui.expanded.insert(it.id); break
            }
            shot(SessionDetailView(state: s), "ca_timeline_events", 1180, 1000)
        case "approval":
            shot(ApprovalTray(state: s).frame(width: 1180).background(DS.bg), "ca_approval", 1180, 560)
        case "result-summary":
            s.ui.tab = 0
            s.timeline = s.timeline.filter { $0.event == "result" }
            for i in s.timeline.indices where s.timeline[i].event == "result" {
                s.timeline[i].turnFilesSnap = s.turnFiles
            }
            shot(SessionDetailView(state: s), "ca_result_summary", 1180, 760)
        case "timeline-diff":
            s.ui.tab = 0
            openAllTurns(s, expandTools: true)
            shot(SessionDetailView(state: s), "ca_timeline_diff", 1180, 3600)
        case "timeline-diff-split":
            s.ui.tab = 0
            s.ui.diffMode = .split
            openAllTurns(s, expandTools: true)
            shot(SessionDetailView(state: s), "ca_timeline_diff_split", 1180, 3600)
        case "turn-summary":
            // 底部汇总条 + 向上弹出的「本轮概览」浮层（B/S #turnSummary 同构）
            s.ui.tab = 0
            s.ui.turnSummaryOpen = true
            shot(SessionDetailView(state: s).frame(width: 1180, height: 1000),
                 "ca_turn_summary", 1180, 1000)
        case "key":
            s.ui.tab = 0
            s.ui.onlyImportant = true
            shot(SessionDetailView(state: s), "ca_timeline_key", 1180, 900)
        case "approvals":
            s.ui.tab = 0
            // 与 B/S 一致：审批卡只在 #approvals 固定区（ApprovalTray），不再混进事件流
            s.approvals = [Approval(id: "ap_demo_1", tool: "Bash",
                                    args: ["command": "for d in $(ls ..); do echo \"$d\"; done"],
                                    reason: "Bash 结构无法确定性解析（命令替换 $()），按询问处理",
                                    detail: "第 40 层 CommandRule", scope: "once", status: "PENDING",
                                    expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 300_000)]
            shot(SessionDetailView(state: s), "ca_approvals", 1180, 1500)
        case "approvals-long":
            // 超长 Bash 命令：卡片限高滚动，允许/拒绝按钮和输入区必须仍在窗口内
            s.ui.tab = 0
            let cmd = String(repeating: "cd /Users/hegan/codeagent-workspace/mario && sed -n '1741,1756p' src/model/World.java && ", count: 14)
            s.approvals = [Approval(id: "ap_demo_long", tool: "Bash",
                                    args: ["command": cmd],
                                    reason: "Bash 结构无法确定性解析（展开后的子命令仍含不可解析形态），按询问处理",
                                    detail: "第 40 层判定需审批", scope: "once", status: "PENDING",
                                    expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 300_000)]
            shot(SessionDetailView(state: s), "ca_approvals_long", 1180, 760)
        case "header-approval":
            // 待审批提醒的位置：紧跟成本串（「排队 N」之后），页签按钮位于其后
            s.ui.tab = 0
            s.approvals = [Approval(id: "ap_demo_1", tool: "Bash",
                                    args: ["command": "ls -la"],
                                    reason: "演示", detail: "", scope: "once", status: "PENDING",
                                    expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 300_000)]
            shot(SessionDetailView(state: s).frame(width: 1180, height: 320),
                 "ca_header_approval", 1180, 320)
        case "files":
            s.ui.tab = 1
            shot(SessionDetailView(state: s), "ca_files", 1180, 900)
        case "files-closed":
            s.ui.tab = 1
            s.ui.treeCollapsed = true
            shot(SessionDetailView(state: s), "ca_files_closed", 1180, 900)
        case "files-big":
            shot(FilesPane.BigFilePreview(state: s, onClose: {}), "ca_files_big", 1100, 760)
        case "checkpoints":
            s.ui.tab = 2
            shot(SessionDetailView(state: s), "ca_checkpoints", 1180, 900)
        case "changes":
            s.ui.tab = 3
            shot(SessionDetailView(state: s), "ca_changes", 1180, 900)
        case "changes-split":
            s.ui.tab = 3
            s.ui.diffMode = .split
            shot(SessionDetailView(state: s), "ca_changes_split", 1180, 900)
        case "changes-history":
            s.ui.tab = 3
            s.ui.chgScope = 0
            shot(SessionDetailView(state: s), "ca_changes_history", 1180, 900)
        case "changes-committed":
            // 已提交场景：结果卡仍可点，但工作区 vs HEAD 列表为空，应展示点击文件的快照而不是空态
            s.ui.changes = []
            s.ui.changesMeta = J(["is_repo": true, "branch": "main", "base": "HEAD", "count": 0])
            s.ui.chgScope = -1
            s.ui.changePath = "src/main/java/com/codeagent/permission/BashTokenizer.java"
            s.ui.changeBefore = "// scaffold"
            s.ui.changeAfter = "// expanded"
            s.ui.tab = 3
            shot(SessionDetailView(state: s), "ca_changes_committed", 1180, 900)
        case "shots":
            s.ui.tab = 4
            shot(SessionDetailView(state: s), "ca_shots", 1180, 900)
        case "monitor":
            s.ui.tab = 5
            shot(SessionDetailView(state: s), "ca_monitor", 1180, 900)
        case "sidebar":
            shot(sidebar(s), "ca_sidebar", 300, 780)
        case "collapsed":
            s.ui.sidebarCollapsed = true
            shot(SessionDetailView(state: s), "ca_collapsed", 1180, 900)
        case "sidebar-filter":
            s.ui.sidebarFilter = "计算"
            shot(sidebar(s), "ca_sidebar_filter", 300, 400)
        case "full":
            shot(full(s), "ca_full", 1480, 900)
        case "new":
            shot(NewSessionSheet(state: s), "ca_new", 560, 500)
        case "settings":
            shot(SettingsSheet(state: s), "ca_settings", 660, 540)
        case "management":
            s.ui.settingsTab = 2
            shot(SettingsSheet(state: s), "ca_management", 720, 640)
        case "management-emb":
            s.ui.settingsTab = 2
            s.ui.embModel = "text-embedding-v4"
            s.ui.embBaseURL = "https://dashscope.aliyuncs.com/compatible-mode/v1"
            s.ui.embKeyEnv = "DASHSCOPE_API_KEY"
            s.ui.embBatchSize = "10"
            shot(SettingsSheet(state: s), "ca_management_emb", 720, 760)
        case "management-compact":
            s.ui.settingsTab = 2
            shot(SettingsSheet(state: s), "ca_management_compact", 720, 1100)
        case "memory":
            s.ui.settingsTab = 4
            shot(SettingsSheet(state: s), "ca_memory", 720, 760)
        case "memory-open":
            s.ui.settingsTab = 4
            shot(SettingsSheet(state: s), "ca_memory_open", 720, 900)
        case "memory-form":
            s.ui.settingsTab = 4
            s.ui.memFormOpen = true
            s.ui.memEditingName = nil
            s.ui.memDraftScope = "project"
            s.ui.memDraftTitle = "构建命令约定"
            s.ui.memDraftType = "约束"
            s.ui.memDraftBody = "离线构建用 `./mvnw -o -q -DskipTests package`。"
            shot(SettingsSheet(state: s), "ca_memory_form", 720, 900)
        case "sidebar-buckets":
            let now = Date().timeIntervalSince1970 * 1000
            func row(_ id: String, _ title: String, _ ago: Double, _ order: Double,
                     sideOf: String = "", sideTitle: String = "", created: Bool = false) -> SessionInfo {
                SessionInfo(id: id, title: title, state: "PAUSED", mode: "ASK", model: "deepseek-flash",
                            workspace: "/Users/hegan/codeagent-workspace", rounds: 12, cost: 0.42,
                            currency: "CNY", pending: 0, queued: 0, isolated: false, pinned: false,
                            unread: false, group: created ? "分派" : "", createdAt: Int64(now - ago - 60_000),
                            updatedAt: Int64(now - ago), order: order, sideOf: sideOf, sideOfTitle: sideTitle)
            }
            s.persisted = [
                row("s_today_1", "今天 · 排序 1", 60_000, 1),
                row("s_today_2", "今天 · 排序 2", 120_000, 2),
                row("s_yday_1", "昨天 · 唯一", 90_000_000, 1, sideOf: "s_parent_123456789", sideTitle: "父会话"),
                row("s_week_1", "近 7 天 · 甲", 300_000_000, 1),
                row("s_week_2", "近 7 天 · 乙", 400_000_000, 2),
                row("s_old_1", "更早 · 甲", 900_000_000, 1),
            ]
            s.archived = [row("s_arch_1", "归档 · 可派生 Side", 500_000_000, 1)]
            shot(sidebarBuckets(s), "ca_sidebar_buckets", 400, 760)
        case "diag":
            s.ui.diagUsage = J([
                "days": 30,
                "totals": ["sessions": 12, "rounds": 5_402, "cost": 101.24,
                           "prompt_tokens": 372_100_000, "completion_tokens": 4_610_000,
                           "cache_hit_rate": 0.892, "tool_calls": 7_210,
                           "tool_result_chars": 7_124_800],
                "top_tools": [["name": "Bash", "calls": 3_749], ["name": "ReadFile", "calls": 993],
                              ["name": "EditFile", "calls": 947]],
                "top_read_files": [["path": "src/main/java/com/codeagent/agent/AgentLoop.java", "reads": 41],
                                   ["path": "src/main/java/com/codeagent/context/ContextManager.java", "reads": 33]],
                "sessions": [["id": "s_0a24b826", "rounds": 2_746, "cost": 46.21],
                             ["id": "s_3ce71b90", "rounds": 1_438, "cost": 27.65],
                             ["id": "s_77e0c421", "rounds": 799, "cost": 12.08]],
            ])
            s.ui.diagAuto = J([
                "strong": "qwen4-max", "default": "deepseek-flash",
                "work": ["model": "qwen3.8-flash", "reason": "实测成本低于阈值，降档执行"],
                "plan": ["model": "qwen4-max", "reason": "计划任务需要强模型"],
                "light": ["model": "qwen3.8-flash", "reason": "轻量检索"],
            ])
            s.ui.diagIndex = J([
                "enabled": true, "embedder": "remote:text-embedding-v4",
                "files": 4_000, "chunks": 43_973,
                "built_at": "2026-12-12T14:20:00Z",
                "dir": "/Users/hegan/.codeagent/index/308e0a4368c8", "note": "文件数达上限 4000",
            ])
            s.ui.diagWiki = J([
                "exists": true, "bytes": 48_213, "modified_at": "2026-12-12T08:00:00Z",
                "age_hours": 14, "plan_exists": true, "hint": "百科较新，可直接作为参考；结构大改后再刷新",
            ])
            s.ui.diagLsp = J([
                "servers": [["name": "jdtls", "extensions": ["java"], "source": "config", "running": true],
                            ["name": "clangd", "extensions": ["c", "h", "cpp"], "source": "detected", "running": false],
                            ["name": "gopls", "extensions": ["go"], "source": "detected", "running": false]],
            ])
            s.ui.tab = 6
            shot(SessionDetailView(state: s), "ca_diag", 1180, 900)
        case "diag-pane":
            s.ui.diagUsage = J([
                "days": 30,
                "totals": ["sessions": 12, "rounds": 5_402, "cost": 101.24,
                           "prompt_tokens": 372_100_000, "completion_tokens": 4_610_000,
                           "cache_hit_rate": 0.892, "tool_calls": 7_210,
                           "tool_result_chars": 7_124_800],
                "top_tools": [["name": "Bash", "calls": 3_749], ["name": "ReadFile", "calls": 993],
                              ["name": "EditFile", "calls": 947]],
                "top_read_files": [["path": "src/main/java/com/codeagent/agent/AgentLoop.java", "reads": 41]],
                "sessions": [["id": "s_0a24b826", "rounds": 2_746, "cost": 46.21]],
            ])
            s.ui.diagAuto = J([
                "strong": "qwen4-max", "default": "deepseek-flash",
                "work": ["model": "qwen3.8-flash", "reason": "实测成本低于阈值，降档执行"],
                "plan": ["model": "qwen4-max", "reason": "计划任务需要强模型"],
                "light": ["model": "qwen3.8-flash", "reason": "轻量检索"],
            ])
            s.ui.diagIndex = J([
                "enabled": true, "embedder": "remote:text-embedding-v4",
                "files": 4_000, "chunks": 43_973,
                "built_at": "2026-12-12T14:20:00Z",
                "dir": "/Users/hegan/.codeagent/index/308e0a4368c8", "note": "文件数达上限 4000",
            ])
            s.ui.diagWiki = J([
                "exists": true, "bytes": 48_213, "modified_at": "2026-12-12T08:00:00Z",
                "age_hours": 14, "plan_exists": true, "hint": "百科较新，可直接作为参考；结构大改后再刷新",
            ])
            s.ui.diagLsp = J([
                "servers": [["name": "jdtls", "extensions": ["java"], "source": "config", "running": true],
                            ["name": "clangd", "extensions": ["c", "h", "cpp"], "source": "detected", "running": false],
                            ["name": "gopls", "extensions": ["go"], "source": "detected", "running": false]],
            ])
            shot(DiagnosticsPane(state: s), "ca_diag_pane", 430, 1500)
        case "menubar":
            shot(MenuBarView(state: s, onOpen: {}, onQuit: {}), "ca_menubar", 320, 440)
        case "symbols":
            shot(symbolGrid(), "ca_symbols", 760, 560)
        default:
            print("[shot] 未知目标 \(target)")
        }
    }

    /// 侧栏单独渲染：List 可以离屏渲染，NavigationSplitView 不行
    static func sidebar(_ s: AppState) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass").font(.system(size: 10)).foregroundStyle(DS.dim2)
                Text(s.ui.sidebarFilter.isEmpty ? "过滤会话" : s.ui.sidebarFilter)
                    .font(DS.mono(12)).foregroundStyle(s.ui.sidebarFilter.isEmpty ? DS.dim2 : DS.fg)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(DS.panel2, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
            .padding(.bottom, 4)
            SectionLabel(text: "运行中")
            ForEach(s.live.filter { filterHit(s, $0) }) { SessionRow(session: $0, state: s, kind: .live, active: s.selectedID == $0.id) {} }
            let arch = s.archived.filter { filterHit(s, $0) }
            if !arch.isEmpty {
                SectionLabel(text: "归档").padding(.top, 6)
                ForEach(arch) { SessionRow(session: $0, state: s, kind: .archived, active: false) {} }
            }
            Spacer(minLength: 0)
        }
        .padding(8)
        .background(DS.panel)
    }

    /// 已暂停分区按日期桶分组的样本渲染（与 RootView 侧栏同口径）
    static func sidebarBuckets(_ s: AppState) -> some View {
        let order = ["今天", "昨天", "近 7 天", "更早"]
        return ScrollView {
            VStack(alignment: .leading, spacing: 4) {
                ForEach(order, id: \.self) { b in
                    let rows = s.persisted.filter { $0.dateBucket == b }
                    if !rows.isEmpty {
                        SectionLabel(text: "本地记录 · \(b)")
                        ForEach(s.displayOrder(rows)) { row in
                            SessionRow(session: row, state: s, kind: .paused, active: false,
                                       dragBucket: b) {}
                        }
                    }
                }
                let arch = s.archived
                if !arch.isEmpty {
                    SectionLabel(text: "归档").padding(.top, 6)
                    ForEach(arch) { row in
                        SessionRow(session: row, state: s, kind: .archived, active: false) {}
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(8)
        }
        .background(DS.panel)
    }

    static func filterHit(_ s: AppState, _ sinfo: SessionInfo) -> Bool {
        let q = s.ui.sidebarFilter.lowercased()
        guard !q.isEmpty else { return true }
        return sinfo.title.lowercased().contains(q) || sinfo.id.lowercased().contains(q)
            || sinfo.workspace.lowercased().contains(q)
    }

    static func full(_ s: AppState) -> some View {
        HStack(spacing: 0) {
            sidebar(s).frame(width: 400)
            Divider()
            SessionDetailView(state: s)
        }
        .background(DS.panel)
    }

    // MARK: 样本

    static let code = """
    package com.codeagent.permission;

    /** 受限 Bash 解析：无法确定性解析就交上层询问，绝不放行。 */
    public final class BashTokenizer {
        private static final long MAX = 2_000_000L;

        public static List<String> atoms(String command) {
            if (command == null || command.isBlank()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            return new Expander(new LinkedHashMap<>(), out, 0).run(command) ? out : List.of();
        }
    }
    """

    static let before = """
    public static Parsed parse(String command) {
        for (int i = 0; i < UNPARSEABLE.length; i++) {
            if (UNPARSEABLE[i].matcher(command).find()) {
                return new Parsed(List.of(), true, UNPARSEABLE_NAMES[i], false, null);
            }
        }
        return new Parsed(split(command), false, null, false, null);
    }
    """

    static let after = """
    public static Parsed parse(String command) {
        for (int i = 0; i < UNPARSEABLE.length; i++) {
            if (UNPARSEABLE[i].matcher(command).find()) {
                return new Parsed(List.of(), true, UNPARSEABLE_NAMES[i], false, null);
            }
        }
        return new Parsed(split(command), false, null, false, null);
    }

    /** 第 40 层豁免用的结构展开：把 $()、子壳、for 循环拆成原子命令。 */
    public static List<String> atoms(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        return new Expander(new LinkedHashMap<>(), out, 0).run(command) ? out : List.of();
    }
    """

    static func image() -> NSImage {
        let img = NSImage(size: NSSize(width: 640, height: 400))
        img.lockFocus()
        NSColor(calibratedWhite: 0.13, alpha: 1).setFill()
        NSRect(x: 0, y: 0, width: 640, height: 400).fill()
        NSColor.systemBlue.setFill()
        NSRect(x: 40, y: 300, width: 220, height: 44).fill()
        NSColor.white.setFill()
        NSRect(x: 40, y: 210, width: 560, height: 8).fill()
        NSRect(x: 40, y: 180, width: 420, height: 8).fill()
        NSColor.systemGreen.setFill()
        NSRect(x: 40, y: 60, width: 130, height: 70).fill()
        img.unlockFocus()
        return img
    }

    static func timeline() -> [TimelineItem] {
        // 与真实事件流同构：tool_call 经 applyResult 配对回写，不再手拼展示字符串
        var out: [TimelineItem] = []
        func push(_ event: String, _ pay: [String: Any]) {
            guard let it = TimelineItem.from(event: event, payload: J(pay), maxDetail: 4000) else { return }
            out.append(it)
        }
        func call(_ name: String, _ round: Int, _ args: [String: Any], _ tuid: String,
                  ok: Bool = true, ms: Int = 40, text: String = "", truncated: Bool = false,
                  change: [String: Any]? = nil) {
            guard var it = TimelineItem.from(event: "tool_call",
                payload: J(["name": name, "round": round, "tool_use_id": tuid, "args": args]),
                maxDetail: 4000) else { return }
            var rp: [String: Any] = ["ok": ok, "duration_ms": ms, "text": text,
                                     "truncated": truncated, "tool_use_id": tuid]
            if let change { rp["change"] = change }
            TimelineItem.applyResult(&it, J(rp))
            out.append(it)
        }
        push("user_message", ["text": "帮我把权限链第 40 层的 Bash 豁免扩展到 $() 和 for 循环，红线一条都不能松。"])
        push("thinking", ["message_id": "m_th1", "delta":
            "先读 PermissionChain 的第 40 层，确认展开点插在切分之前还是之后；再决定 atoms() 的失败语义：展不出即询问，绝不静默放行。随后补一组回归用例覆盖 $()、子壳与 for 循环。"])
        call("TodoWrite", 11, ["todos": (0..<7).map { i in
            ["content": "权限链第 40 层任务项 \(i + 1)", "status": i < 5 ? "completed" : "pending"] }],
            "tc_todo", ms: 0, text: "7 项待办已更新（5 完成 / 2 进行中）")
        call("Bash", 11, ["command": "cd mario && cat .gitignore && git status --short"], "tc_b1", ms: 11,
             text: "scratch/\nbuild/\n?? scratch/gen_songs.py\n M src/SongData.java")
        call("Bash", 12, ["command": "mvn -o -q test -Dtest=PermissionChainTest"], "tc_b2", ok: false, ms: 20300,
             text: "[ERROR] Tests run: 25, Failures: 1 — atoms() 未覆盖 for 循环形态")
        push("message", ["role": "assistant", "content": """
        ## 第 40 层扩展点已定位

        `split()` 之前插入结构展开是安全的：workspace 校验仍在最外层兜底。

        > 展不出即询问，绝不静默放行。

        把 `$()`、子壳、`for` 循环拆成**原子命令**逐条复检：

        - 命中高危形态 → 维持询问，红线不动
        - 全部落在工作区 → 放行并记录证据
        - 展不出来 → 退回 `UNPARSEABLE` 询问路径
        """])
        call("EditFile", 13,
             ["file_path": "/Users/hegan/codeagent-workspace/src/main/java/com/codeagent/permission/BashTokenizer.java"],
             "tc_e1", ms: 18, text: "已写入 BashTokenizer.java",
             change: ["path": "src/main/java/com/codeagent/permission/BashTokenizer.java",
                      "before": before, "after": after])
        call("WriteFile", 13,
             ["file_path": "/Users/hegan/codeagent-workspace/src/test/java/com/codeagent/permission/PermissionChainAtomsTest.java"],
             "tc_w1", ms: 9, text: "新建 PermissionChainAtomsTest.java",
             change: ["path": "src/test/java/com/codeagent/permission/PermissionChainAtomsTest.java",
                      "before": "", "after": """
                      @Test void atomsCoverForLoop() { assertEquals(3, atoms("for d in a b c; do echo $d; done").size()); }
                      @Test void atomsCoverCommandSubst() { assertTrue(atoms("cat $(ls)").isEmpty() == false); }
                      """])
        push("message", ["role": "assistant", "content": "补齐用例后整仓回归：先跑受影响的权限套件，再跑全量确认无语义漂移。"])
        call("Bash", 14, ["command": "cd /Users/hegan/codeagent-workspace && ./mvnw -o -q test"], "tc_b3", ms: 41500,
             text: "Tests run: 108, Failures: 0, Errors: 0, Skipped: 2\nBUILD SUCCESS\n（输出较长，已截断）",
             truncated: true)
        push("subagent_start", ["task_id": "t-8f13", "type": "Explore", "description": "考古 PermissionChain",
                                "round": 14, "max_rounds": 30, "status": "running"])
        push("subagent_done", ["task_id": "t-8f13", "type": "Explore", "description": "考古 PermissionChain",
                               "summary": ["status": "completed",
                                           "conclusion": "第 40 层展开点在 split() 之前插入安全；失败语义与 atoms() 对齐返回空列表。",
                                           "usage": ["rounds": 6],
                                           "changed_files": ["permission/Expander.java", "permission/BashTokenizer.java"]]])
        push("permission_result", ["request_id": "ap_demo_1", "tool": "Bash", "decision": "allow",
                                   "scope": "session_dir", "by": "user", "layer": 40,
                                   "reason": "Bash 结构无法确定性解析（命令替换 $()），按询问处理"])
        push("result", ["status": "success", "stop_reason": "completed", "turn_rounds": 139,
                        "prompt_tokens": 7161532, "completion_tokens": 97129, "cache_hit_tokens": 6933012,
                        "cost_total": 35.1371, "currency": "CNY", "active_ms": 13244000,
                        "final_text": """
                        25 个权限测试全绿，整仓 108 个测试通过。

                        - `$()`、子壳、`for` 循环已拆成原子命令逐条复检
                        - 高危形态维持询问，红线不动
                        """])
        push("cost_notice", ["message": "本次会话累计 ¥35.14，已跨过整元阈值。"])
        push("compacting", ["before_tokens": 105700, "trigger": "evict"])
        push("compressed", ["kind": "summary", "before_tokens": 109800, "after_tokens": 18400,
                            "summary": "已合并历史摘要：权限链第 40 层扩展方案已定，测试套件 108 绿。",
                            "warnings": ["淘汰 32 条旧消息"]])
        // 连续 compressed 在 appendTimeline 里合并成 ×N；fixture 直插不经合并，这里手工拼一条验证文案
        do {
            let p = J(["kind": "evict", "before_tokens": 89800, "after_tokens": 53600,
                       "summary": "降级：淘汰 32 条旧工具结果。"])
            if var it = TimelineItem.from(event: "compressed", payload: p, maxDetail: 4000) {
                it.mergeCount = 2
                it.aggKinds = ["摘要", "降级"]
                it.aggSaved = 127_600
                it.title = TimelineItem.compactOutcomeText(count: 2, saved: it.aggSaved,
                                                           kinds: it.aggKinds, p: p)
                out.append(it)
            }
        }
        push("error", ["code": "E_MODEL_GATEWAY", "recoverable": true,
                       "message": "网关 503（request_id 0f9c8a12-4b7e-4c1a-9d3f-6b2e1c5a7d90），本轮回退重试"])
        if var last = out.last, last.event == "error" {
            last.mergeCount = 3   // 同签名连续错误在 appendTimeline 里合并成 ×3
            out[out.count - 1] = last
        }
        return out
    }

    static func approval() -> Approval {
        Approval(id: "ap_demo_1", tool: "Bash",
                 args: ["command": "cd /Users/hegan/codeagent-workspace && ./mvnw -o -q test -Dtest=PermissionChainTest"],
                 reason: "工作区内命令，未命中 deny/ask 规则",
                 detail: "第 40 层 CommandRule", scope: "once", status: "pending", expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 271_000)
    }

    static func dangerousApproval() -> Approval {
        Approval(id: "ap_demo_2", tool: "Bash",
                 args: ["command": "git push origin main --force"],
                 reason: "高危形态：git push --force 会覆盖上游历史",
                 detail: "第 40 层 CommandRule · 高危", scope: "once", status: "pending", expiresAt: Int64(Date().timeIntervalSince1970 * 1000) + 271_000)
    }

    /// 自检：哪些 SF Symbol 名字在离屏渲染里拿不到（会画成黄色禁止符）
    static func symbolGrid() -> some View {
        let names = ["arrow.triangle.branch", "arrow.up", "checkmark.circle", "chevron.down", "clock",
                     "doc.text", "folder", "folder.badge.magnifyingglass", "photo",
                     "photo.on.rectangle.angled", "plusminus.circle", "power", "stop.fill", "terminal",
                     "xmark.circle.fill"]
        let cols = [GridItem](repeating: GridItem(.flexible(), spacing: 8), count: 5)
        return LazyVGrid(columns: cols, spacing: 14) {
            ForEach(names, id: \.self) { n in
                VStack(spacing: 6) {
                    Image(systemName: n).font(.system(size: 26))
                    Text(n).font(.system(size: 9)).lineLimit(2).multilineTextAlignment(.center)
                }
                .frame(height: 74)
            }
        }
        .padding(20)
        .background(DS.panel)
    }
}
