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
        if let id = s.selectedID {
            await s.loadSnapshot(id)
            await s.refreshApprovals(id)
            await s.loadCheckpoints()
            await s.loadTree(path: "")
        }
        ShotData.fill(s)
        try? await Task.sleep(nanoseconds: 500_000_000)
        ShotData.fill(s)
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
    let win = NSWindow(contentRect: NSRect(origin: .zero, size: NSSize(width: w, height: h)),
                       styleMask: [.borderless], backing: .buffered, defer: false)
    // 离屏窗口没有用户偏好可继承，AppKit 背书控件（TextEditor/TabView）会按浅色画
    win.appearance = NSAppearance(named: .darkAqua)
    win.contentView = host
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
        s.approvals = [approval(), dangerousApproval()]
        s.ui.onlyImportant = false
        s.ui.previewPath = "src/main/java/com/codeagent/permission/BashTokenizer.java"
        s.ui.previewData = code.data(using: .utf8)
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
    }

    static func render(target: String, state s: AppState) {
        switch target {
        case "timeline":
            s.ui.tab = 0
            shot(SessionDetailView(state: s), "ca_timeline", 1180, 900)
        case "key":
            s.ui.tab = 0
            s.ui.onlyImportant = true
            shot(SessionDetailView(state: s), "ca_timeline_key", 1180, 900)
        case "approvals":
            s.ui.tab = 1
            shot(SessionDetailView(state: s), "ca_approvals", 1180, 900)
        case "files":
            s.ui.tab = 2
            shot(SessionDetailView(state: s), "ca_files", 1180, 900)
        case "checkpoints":
            s.ui.tab = 3
            shot(SessionDetailView(state: s), "ca_checkpoints", 1180, 900)
        case "changes":
            s.ui.tab = 4
            shot(SessionDetailView(state: s), "ca_changes", 1180, 900)
        case "changes-split":
            s.ui.tab = 4
            s.ui.diffMode = .split
            shot(SessionDetailView(state: s), "ca_changes_split", 1180, 900)
        case "shots":
            s.ui.tab = 5
            shot(SessionDetailView(state: s), "ca_shots", 1180, 900)
        case "sidebar":
            shot(sidebar(s), "ca_sidebar", 300, 780)
        case "full":
            shot(full(s), "ca_full", 1480, 900)
        case "new":
            shot(NewSessionSheet(state: s), "ca_new", 560, 500)
        case "settings":
            shot(SettingsSheet(state: s), "ca_settings", 660, 540)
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
        List(selection: s.binding(\.selectedID)) {
            Section("运行中") { ForEach(s.live) { SessionRow(session: $0) } }
            Section("归档") { ForEach(s.archived) { SessionRow(session: $0) } }
        }
        .listStyle(.sidebar)
        .background(DS.sunken.opacity(0.35))
    }

    static func full(_ s: AppState) -> some View {
        HStack(spacing: 0) {
            sidebar(s).frame(width: 290)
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
        func item(_ event: String, _ level: TimelineItem.Level, _ title: String, _ detail: String,
                  before: String? = nil, after: String? = nil) -> TimelineItem {
            TimelineItem(id: UUID(), ts: Date(), event: event, level: level, icon: "", title: title,
                         detail: detail, payload: J(["role": "assistant", "decision": "allow", "round": "12"]),
                         before: before, after: after, collapsed: false)
        }
        return [
            item("user_message", .info, "你",
                 "帮我把权限链第 40 层的 Bash 豁免扩展到 $() 和 for 循环，红线一条都不能松。"),
            item("thinking", .think, "思考",
                 "先读 PermissionChain 的第 40 层，确认展开点插在切分之前还是之后；再决定 atoms() 的失败语义。"),
            item("tool_call", .tool, "第 11 轮 · ReadFile",
                 "path=src/main/java/com/codeagent/permission/PermissionChain.java  offset=420  limit=90"),
            item("tool_result", .ok, "工具完成",
                 "读取 90 行，命中 workspaceSafe() 与 argsInsideWorkspace()。\n耗时 42 ms"),
            item("tool_call", .tool, "第 12 轮 · EditFile", "path=BashTokenizer.java",
                 before: before, after: after),
            item("message", .info, "助手",
                 "结构展开已经接进第 40 层：先把 $()、子壳、for 循环拆成原子命令，逐条复检高危形态与工作区边界，展不出来才退回询问。"),
            item("permission_ask", .warn, "待审批 · Bash",
                 "Bash 结构无法确定性解析（命令替换 $()），按询问处理\nfor d in $(ls ..); do echo \"$d\"; done"),
            item("permission_result", .ok, "审批结果 · allow", "session_dir · Touch ID"),
            item("result", .ok, "本轮结束 · success",
                 "stop_reason=END_TURN · 12 轮 · in 84210 / out 6120 / cache 79033\n25 个权限测试全绿，整仓 108 个测试通过。"),
            item("cost_notice", .warn, "成本提醒", "本次会话累计 ¥11.02，已跨过整元阈值。"),
            item("error", .error, "错误", "上游 429：模型限流，将在 800ms 后重试。"),
        ]
    }

    static func approval() -> Approval {
        Approval(id: "ap_demo_1", tool: "Bash",
                 args: ["command": "cd /Users/hegan/codeagent-workspace && ./mvnw -o -q test -Dtest=PermissionChainTest"],
                 reason: "工作区内命令，未命中 deny/ask 规则",
                 detail: "第 40 层 CommandRule", scope: "once", status: "pending", expiresAt: 0)
    }

    static func dangerousApproval() -> Approval {
        Approval(id: "ap_demo_2", tool: "Bash",
                 args: ["command": "git push origin main --force"],
                 reason: "高危形态：git push --force 会覆盖上游历史",
                 detail: "第 40 层 CommandRule · 高危", scope: "once", status: "pending", expiresAt: 0)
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
