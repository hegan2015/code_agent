import AppKit
import SwiftUI
import Carbon

// 重定向到文件时 stdout 默认块缓冲，调试日志会丢；行缓冲保证 print 即时可见
setvbuf(stdout, nil, _IOLBF, 0)

// MARK: - 全局快捷键（Carbon）
//
// ⌥⌘A 从任何 App 唤出主窗口；这是审批场景下最快的一条路径。

var hotKeyHandlers: [UInt32: () -> Void] = [:]
var hotKeyRefs: [EventHotKeyRef?] = []
var hotKeyInstalled = false

@MainActor
func registerHotKey(id: UInt32, keyCode: UInt32, mods: UInt32, handler: @escaping () -> Void) {
    hotKeyHandlers[id] = handler
    installHandlerIfNeeded()
    var hkID = EventHotKeyID(signature: OSType(0x4341474E), id: id)
    var ref: EventHotKeyRef?
    let status = RegisterEventHotKey(keyCode, mods, hkID, GetApplicationEventTarget(), 0, &ref)
    if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" {
        print("[keys] hotkey register status=\(status) ref=\(ref != nil)")
    }
    if status == noErr { hotKeyRefs.append(ref) }
}

func installHandlerIfNeeded() {
    guard !hotKeyInstalled else { return }
    hotKeyInstalled = true
    var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard),
                             eventKind: UInt32(kEventHotKeyPressed))
    InstallEventHandler(GetApplicationEventTarget(), { _, event, _ -> OSStatus in
        var hkID = EventHotKeyID()
        GetEventParameter(event, EventParamName(kEventParamDirectObject),
                          EventParamType(typeEventHotKeyID), nil,
                          MemoryLayout<EventHotKeyID>.size, nil, &hkID)
        let handler = MainActor.assumeIsolated { hotKeyHandlers[hkID.id] }
        if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" {
            print("[keys] hotkey fired id=\(hkID.id) handler=\(handler != nil)")
        }
        handler?()
        return noErr
    }, 1, &spec, nil, nil)
}

// MARK: - AppDelegate

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSPopoverDelegate {

    let state = AppState()
    private var window: NSWindow!
    private var statusItem: NSStatusItem?
    private var popover: NSPopover?
    private var keyMonitor: Any?
    private var titleTimer: Timer?
    private var lastStatusTitle = ""
    private var dumpSignal: DispatchSourceSignal?
    // 时间线空白自检：连续两次命中就重建时间线，兜住尚未定位的触发路径
    private var blankTimer: Timer?
    private var blankStrikes = 0
    // 探针（CA_PROBE=1）：主线程卡顿 / 第一响应者变化 / 草稿长度，量化「刷屏时输入被打断」
    private var probeTimer: DispatchSourceTimer?
    private var probeLastFR = "-"
    private var probeLastInput = -1

    private func installProbe() {
        var last = CFAbsoluteTimeGetCurrent()
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now() + .milliseconds(50), repeating: .milliseconds(50),
                   leeway: .milliseconds(2))
        t.setEventHandler { [weak self] in
            guard let self else { return }
            let now = CFAbsoluteTimeGetCurrent()
            let gapMs = (now - last) * 1000
            last = now
            if gapMs > 120 { Trace.log("probe_stall \(Int(gapMs))ms") }
            let fr = NSApp.keyWindow?.firstResponder
            let cls = fr.map { String(describing: type(of: $0)) } ?? "nil"
            if cls != self.probeLastFR {
                Trace.log("probe_fr \(self.probeLastFR)->\(cls) active=\(NSApp.isActive) key=\(NSApp.keyWindow != nil)")
                self.probeLastFR = cls
                // 弹窗会抢走输入焦点：记下它是谁，别把「打字没进来」误判成按键丢失
                if cls.contains("Alert") || cls.contains("Sheet") {
                    var texts: [String] = []
                    func walk(_ v: NSView) {
                        if let tf = v as? NSTextField, !tf.stringValue.isEmpty { texts.append(tf.stringValue) }
                        for sub in v.subviews { walk(sub) }
                    }
                    if let cv = NSApp.keyWindow?.contentView { walk(cv) }
                    Trace.log("probe_alert \(NSApp.keyWindow?.title ?? "-") :: \(texts.joined(separator: " | "))")
                }
            }
            if self.state.input.count != self.probeLastInput {
                self.probeLastInput = self.state.input.count
                Trace.log("probe_input len=\(self.probeLastInput)")
            }
        }
        t.resume()
        probeTimer = t
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        let host = NSHostingController(rootView: RootView(state: state))
        window = NSWindow(contentViewController: host)
        window.title = "code-agent"
        window.setContentSize(NSSize(width: 1180, height: 760))
        window.styleMask = [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]
        window.titlebarAppearsTransparent = true
        // 标题已在头部展示，隐藏 titlebar 重复文本，省出一条空白
        window.titleVisibility = .hidden
        window.appearance = NSAppearance(named: .darkAqua)
        window.backgroundColor = NSColor(DS.bg)
        window.isReleasedWhenClosed = false
        window.setFrameAutosaveName("CodeAgentMainWindow")
        window.center()

        // 窗口不可见/被遮挡/App 失焦时事件先入队，不做布局；恢复可见后一次性补齐
        state.uiVisibleProvider = { [weak self] in
            guard let win = self?.window, win.isVisible, !win.isMiniaturized,
                  win.occlusionState.contains(.visible), NSApp.isActive else { return false }
            return true
        }
        for name in [NSApplication.didBecomeActiveNotification,
                     NSWindow.didDeminiaturizeNotification,
                     NSWindow.didChangeOcclusionStateNotification] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.state.flushPendingIfVisible() }
            }
        }

        buildMainMenu()
        setupStatusItem()
        if ProcessInfo.processInfo.environment["CA_PROBE"] == "1" { installProbe() }
        if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" {
            print("[keys] policy=\(NSApp.activationPolicy().rawValue) menuItems=\(NSApp.mainMenu?.items.count ?? -1)")
        }

        // 窗口内 ⌘. 中断本轮：不用去点按钮
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] ev in
            guard let self else { return ev }
            if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" {
                print("[keys] local char=\(ev.charactersIgnoringModifiers ?? "?") code=\(ev.keyCode) mods=\(ev.modifierFlags.rawValue)")
            }
            if ev.modifierFlags.contains(.command) && ev.charactersIgnoringModifiers == "." {
                if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] shortcut interrupt") }
                Task { @MainActor in await self.state.interrupt() }
                return nil
            }
            if ev.modifierFlags.contains(.command) && ev.charactersIgnoringModifiers == "n" {
                if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] shortcut new-session") }
                self.state.ui.showNew = true
                return nil
            }
            // ⌘↵ 发送：SwiftUI 的 keyboardShortcut 在 TextEditor 抢占焦点时不一定派发，这里兜底。
            // 小键盘 Enter 的 keyCode 是 76、字符是 \u{03}，主键盘 Return 是 36/\r，两者都要认
            let isReturn = ev.keyCode == 36 || ev.keyCode == 76
                || ev.charactersIgnoringModifiers == "\r"
                || ev.charactersIgnoringModifiers == "\u{03}"
            if ev.modifierFlags.contains(.command) && isReturn {
                if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] shortcut send") }
                Task { @MainActor in await self.state.send() }
                return nil
            }
            // 审批 y/n（B/S 同款）只在不处于文本输入态时接管。
            // 不能用「草稿为空」判断：中文拼音首字母、英文 no/yes 都会从空草稿开始打，
            // 一旦被吞就是「输入被打断」；光标在任意文本控件里时一律让给输入法。
            let noMods = ev.modifierFlags.intersection([.command, .option, .control]).isEmpty
            let editor = NSApp.keyWindow?.firstResponder as? NSTextView
            if noMods, let a = self.state.approvals.first, editor == nil {
                if ev.charactersIgnoringModifiers == "y" {
                    if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] shortcut approve y") }
                    let scope = self.state.ui.trayScopes[a.id] ?? "once"
                    Task { @MainActor in await self.state.decide(requestID: a.id, decision: "allow", scope: scope) }
                    return nil
                }
                if ev.charactersIgnoringModifiers == "n" {
                    if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] shortcut deny n") }
                    self.state.ui.denyTarget = a.id
                    return nil
                }
            }
            return ev
        }

        registerHotKey(id: 1, keyCode: 0, mods: UInt32(optionKey | cmdKey)) { [weak self] in
            self?.toggleMainWindow()
        }

        // kill -USR1：进程内自截窗口位图 + 时间线滚动几何，绕开系统录屏权限做验收取证
        signal(SIGUSR1, SIG_IGN)
        let src = DispatchSource.makeSignalSource(signal: SIGUSR1, queue: .main)
        src.setEventHandler { [weak self] in self?.dumpWindow() }
        src.resume()
        dumpSignal = src

        state.bootstrap()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)

        // @Observable 没有 objectWillChange，菜单栏标题低频刷新；标题未变不重复写 AppKit
        titleTimer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.updateStatusTitle() }
        }

        // 像素自检要栅格化整棵图层树（3k 行的窗口很贵），只在窗口重新获得焦点时做一次；
        // 需要周期监控时用 CA_BLANK_PROBE=1 显式打开
        if ProcessInfo.processInfo.environment["CA_BLANK_PROBE"] == "1" {
            blankTimer = Timer.scheduledTimer(withTimeInterval: 5.0, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.checkTimelineBlank() }
            }
        }
        NotificationCenter.default.addObserver(forName: NSWindow.didBecomeKeyNotification,
                                               object: window, queue: .main) { [weak self] _ in
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
                MainActor.assumeIsolated { self?.checkTimelineBlank() }
            }
        }
    }

    /// 时间线区域是否几乎无内容（整片空白）：采样窗口中部像素亮度占比。
    /// 连续三次命中（约 6s，排除批冲瞬间的空帧）就重建时间线（等价于 ⌘⌥R），并留现场证据。
    private func checkTimelineBlank() {
        guard let win = window, win.isVisible, !win.isMiniaturized,
              win.occlusionState.contains(.visible), NSApp.isActive,
              state.selectedID != nil, !state.timeline.isEmpty,
              let view = win.contentView else {
            blankStrikes = 0
            return
        }
        let b = view.bounds
        let roi = NSRect(x: b.width * 0.20, y: b.height * 0.25,
                         width: b.width * 0.70, height: b.height * 0.55)
        let w = 320
        let h = max(1, Int(Double(w) * roi.height / roi.width))
        guard let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: w, pixelsHigh: h,
                                         bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true,
                                         isPlanar: false, colorSpaceName: .deviceRGB,
                                         bytesPerRow: 0, bitsPerPixel: 0) else { return }
        rep.size = roi.size
        view.cacheDisplay(in: roi, to: rep)
        guard let data = rep.bitmapData else { return }
        var lit = 0, tot = 0
        for y in stride(from: 0, to: h, by: 2) {
            for x in stride(from: 0, to: w, by: 2) {
                let i = y * rep.bytesPerRow + x * 4
                let lum = (Int(data[i]) + Int(data[i + 1]) + Int(data[i + 2])) / 3
                if lum > 70 { lit += 1 }
                tot += 1
            }
        }
        let ratio = Double(lit) / Double(max(tot, 1))
        if ProcessInfo.processInfo.environment["CA_BLANK_PROBE"] == "1" {
            Trace.log(String(format: "probe ratio=%.4f strikes=%d follow=%@ events=%d",
                             ratio, blankStrikes, state.ui.tlFollow ? "1" : "0", state.timeline.count))
        }
        guard ratio < 0.004 else { blankStrikes = 0; return }
        blankStrikes += 1
        guard blankStrikes >= 3 else { return }
        blankStrikes = 0
        Trace.log(String(format: "BLANK healed ratio=%.4f follow=%@ events=%d epoch=%d",
                         ratio, state.ui.tlFollow ? "1" : "0", state.timeline.count, state.ui.repaintEpoch))
        dumpWindow()
        state.ui.repaintEpoch &+= 1
    }

    func applicationWillTerminate(_ notification: Notification) {
        state.shutdown()
        if let m = keyMonitor { NSEvent.removeMonitor(m) }
        titleTimer?.invalidate()
        blankTimer?.invalidate()
        for ref in hotKeyRefs { if let ref { UnregisterEventHotKey(ref) } }
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func toggleMainWindow() {
        if window.isVisible {
            window.orderOut(nil)
        } else {
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
        }
    }

    // MARK: 菜单栏

    /// kill -USR1 <pid>：把主窗口位图写到 /tmp/ca_dump.png，
    /// 时间线滚动几何与跟随状态写到 /tmp/ca_dump.txt，用于「整片空白」类问题取证。
    private func dumpWindow() {
        guard let view = window?.contentView else { return }
        var scrollers: [NSScrollView] = []
        func walk(_ v: NSView) {
            if let s = v as? NSScrollView { scrollers.append(s) }
            for c in v.subviews { walk(c) }
        }
        walk(view)
        // 时间线是面积最大的滚动区（编辑器/输入框都比它小）
        let tl = scrollers.max { $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height }
        var info = "timelineCount=\(state.timeline.count) selected=\(state.selectedID ?? "-")\n"
        if let s = tl {
            let docH = s.documentView?.bounds.height ?? -1
            let vis = s.contentView.documentVisibleRect
            info += String(format: "scrollFrame=%.0fx%.0f docH=%.1f visibleY=%.1f visH=%.1f scrollbar=%.3f\n",
                           s.frame.width, s.frame.height, docH, vis.origin.y, vis.height,
                           s.verticalScroller?.doubleValue ?? -1)
        }
        try? info.write(toFile: "/tmp/ca_dump.txt", atomically: true, encoding: .utf8)
        // 强制走完本轮布局/绘制，否则缓存显示拿到的是上一帧（会把刚修好的画面截成空白）
        view.layoutSubtreeIfNeeded()
        view.displayIfNeeded()
        if let rep = view.bitmapImageRepForCachingDisplay(in: view.bounds) {
            view.cacheDisplay(in: view.bounds, to: rep)
            if let data = rep.representation(using: .png, properties: [:]) {
                try? data.write(to: URL(fileURLWithPath: "/tmp/ca_dump.png"))
            }
        }
    }

    private func setupStatusItem() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        // 菜单栏用与 App 图标同源的单色模板图，跟随系统深浅色；拿不到才退回 SF Symbol
        if let path = Bundle.main.path(forResource: "status-template@2x", ofType: "png"),
           let img = NSImage(contentsOfFile: path) {
            img.isTemplate = true
            img.size = NSSize(width: 18, height: 18)
            item.button?.image = img
        } else {
            item.button?.image = NSImage(systemSymbolName: "terminal", accessibilityDescription: "code-agent")
        }
        item.button?.imagePosition = .imageLeft
        item.button?.action = #selector(statusItemClicked(_:))
        item.button?.target = self
        statusItem = item
        updateStatusTitle()
    }

    @objc private func statusItemClicked(_ sender: Any?) {
        if let p = popover, p.isShown {
            p.performClose(nil)
            popover = nil
            return
        }
        let p = NSPopover()
        p.behavior = .transient
        p.delegate = self
        p.contentViewController = NSHostingController(rootView: MenuBarView(
            state: state,
            onOpen: { [weak self] in
                self?.popover?.performClose(nil)
                self?.popover = nil
                self?.toggleMainWindow()
            },
            onQuit: { NSApp.terminate(nil) }))
        popover = p
        if let button = statusItem?.button {
            p.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        }
        updateStatusTitle()
    }

    /// 菜单栏：图标 + 今日成本；有待审批时把 ⚠︎条数 放在最前
    private func updateStatusTitle() {
        guard let button = statusItem?.button else { return }
        let pending = state.pendingCount
        let cost = String(format: "¥%.2f", state.todayCost)
        let title = pending > 0 ? "⚠︎\(pending) \(cost)" : cost
        if title != lastStatusTitle {
            lastStatusTitle = title
            button.title = title
        }
        button.imagePosition = .imageLeading
    }

    private func buildMainMenu() {
        let main = NSMenu()

        let appItem = NSMenuItem()
        main.addItem(appItem)
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "关于 code-agent", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)),
                        keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "隐藏", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "退出 code-agent", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appItem.submenu = appMenu

        let fileItem = NSMenuItem()
        main.addItem(fileItem)
        let fileMenu = NSMenu(title: "文件")
        fileMenu.addItem(withTitle: "新建会话", action: #selector(menuNewSession), keyEquivalent: "n")
        fileMenu.addItem(withTitle: "中断本轮", action: #selector(menuInterrupt), keyEquivalent: ".")
        fileMenu.addItem(.separator())
        fileMenu.addItem(withTitle: "刷新会话列表", action: #selector(menuRefresh), keyEquivalent: "r")
        fileItem.submenu = fileMenu

        // Edit 菜单必须在，否则 TextEditor 里 ⌘C/⌘V 不响应
        let editItem = NSMenuItem()
        main.addItem(editItem)
        let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "复制", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editItem.submenu = editMenu

        let viewItem = NSMenuItem()
        main.addItem(viewItem)
        let viewMenu = NSMenu(title: "视图")
        viewMenu.addItem(withTitle: "重绘时间线", action: #selector(menuRepaint), keyEquivalent: "r")
        viewMenu.items.last?.keyEquivalentModifierMask = [.command, .option]
        viewItem.submenu = viewMenu

        let winItem = NSMenuItem()
        main.addItem(winItem)
        let winMenu = NSMenu(title: "窗口")
        winMenu.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        winMenu.addItem(withTitle: "缩放", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        winItem.submenu = winMenu
        NSApp.windowsMenu = winMenu

        NSApp.mainMenu = main
    }

    @objc private func menuRepaint() {
        state.ui.repaintEpoch &+= 1
        state.ui.tlFollow = true
    }

    @objc private func menuNewSession() {
        if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] menuNewSession") }
        state.ui.showNew = true; toggleMainWindow()
    }
    @objc private func menuRefresh() { Task { await state.refreshSessions() } }
    @objc private func menuInterrupt() {
        if ProcessInfo.processInfo.environment["CA_DEBUG_EVENTS"] == "1" { print("[keys] menuInterrupt") }
        Task { await state.interrupt() }
    }
}

// MARK: - 入口
//
// main.swift 的顶层代码不算 MainActor 上下文，用 assumeIsolated 进主线程域；
// NSApp.delegate 是 unsafe 引用，必须自己持有 delegate。

nonisolated(unsafe) var appDelegate: AppDelegate?

/// 无界面自检：验证 REST + SSE + 时间线映射，跑完打印摘要后退出。
/// 截图/点击这类可视化验证需要「屏幕录制」「辅助功能」权限，本机终端没有，所以用这条路径兜底。
@MainActor
func runSmokeTest() {
    let app = NSApplication.shared
    app.setActivationPolicy(.prohibited)
    let s = AppState()
    smokeState = s
    EventStream.verbose = true
    Task { @MainActor in
        await s.refreshModels()
        await s.refreshSessions()
        print("[smoke] live=\(s.live.count) persisted=\(s.persisted.count) archived=\(s.archived.count) models=\(s.models.count)")
        for m in s.models { print("[smoke] model \(m.id) window=\(m.contextWindow) vision=\(m.vision) key=\(m.keyConfigured)") }
        for r in s.live { print("[smoke] live session \(r.id) \(r.state) \(r.mode) \(r.model) pending=\(r.pending) cost=\(r.cost)") }
        if let id = s.selectedID {
            print("[smoke] selected=\(id)")
            s.select(id)
            await s.loadSnapshot(id)
            await s.refreshApprovals(id)
            await s.loadCheckpoints()
            await s.loadTree(path: "")
            print("[smoke] snapshot keys=\(s.snapshot?.keys.joined(separator: ",") ?? "nil")")
            print("[smoke] approvals=\(s.approvals.count) checkpoints=\(s.checkpoints.count)")
            print("[smoke] tree=\(s.tree == nil ? "nil" : "ok")")
        } else {
            print("[smoke] selected=nil（没有运行中的会话）")
        }
        print("[smoke] stream=\(s.streamState)")
        try? await Task.sleep(nanoseconds: 6_000_000_000)
        print("[smoke] 6s 后 stream=\(s.streamState) timeline=\(s.timeline.count) 条 approvals=\(s.approvals.count)")
        for it in s.timeline.suffix(8) { print("[smoke] · \(it.event) \(it.title)") }
        print("[smoke] DONE")
        app.terminate(nil)
        exit(0)
    }
    app.run()
}

nonisolated(unsafe) var smokeState: AppState?

if CommandLine.arguments.contains("--shot") {
    MainActor.assumeIsolated { runShot() }
} else if CommandLine.arguments.contains("--smoke") {
    MainActor.assumeIsolated { runSmokeTest() }
} else {

MainActor.assumeIsolated {
    // 必须先取 NSApplication.shared：没走 NSApplicationMain 时全局 NSApp 仍是 nil，直接读会 trap
    let app = NSApplication.shared
    let d = AppDelegate()
    appDelegate = d
    app.delegate = d
    app.setActivationPolicy(.regular)
    app.run()
}
}
