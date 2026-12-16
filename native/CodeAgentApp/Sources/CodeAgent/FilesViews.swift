import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 文件

/// 渲染/源码互斥按钮：选中态实心胶囊，未选中描边，二者只能亮一个
private func previewModeBtn(_ title: String, on: Bool, _ act: @escaping () -> Void) -> some View {
    Button(action: act) {
        Text(title)
            .font(.system(size: 10, weight: on ? .semibold : .regular))
            .foregroundStyle(on ? DS.bg : DS.sub)
            .padding(.horizontal, 7).padding(.vertical, 2)
            .background(on ? DS.accent2 : Color.clear, in: Capsule())
            .overlay(Capsule().stroke(on ? DS.accent2 : DS.line, lineWidth: 1))
            .contentShape(Capsule())
    }
    .buttonStyle(.plain)
    .help(on ? "当前展示方式：\(title)（与另一种互斥）" : "切换到\(title)展示")
}

struct FilesPane: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: DS.gapS) {
                Image(systemName: "folder.badge.magnifyingglass").foregroundStyle(DS.faint)
                TextField("相对工作区路径，留空为根", text: state.binding(\.ui.filePath))
                    .textFieldStyle(.roundedBorder)
                    .font(.system(size: 12, design: .monospaced))
                TextField("搜文件名 / 内容…", text: state.binding(\.ui.fileQuery))
                    .textFieldStyle(.roundedBorder)
                    .font(.system(size: 12, design: .monospaced))
                    .frame(maxWidth: 180)
                    .onSubmit { Task { await state.searchFiles(state.ui.fileQuery) } }
                if !state.ui.fileResults.isEmpty {
                    Button("清除搜索") { state.ui.fileResults = [] }
                        .buttonStyle(.webGhost).controlSize(.small)
                }
                Button {
                    Task { await state.loadTree(path: state.ui.filePath) }
                } label: {
                    Label("加载", systemImage: "arrow.clockwise")
                }
                .buttonStyle(.webGhost)
                Button {
                    Task { await state.loadTree(path: state.ui.filePath, refresh: true) }
                } label: {
                    Label("重建索引", systemImage: "arrow.triangle.2.circlepath")
                }
                .buttonStyle(.webGhost)
            }
            .controlSize(.regular)
            .padding(.horizontal, DS.gapL).padding(.vertical, DS.gapS)
            .background(DS.panel)
            Rectangle().fill(DS.line).frame(height: 1)
            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    Image(systemName: "folder").font(.system(size: 10)).foregroundStyle(DS.faint)
                    Text(state.ui.treeCollapsed ? "目录树已收起" : "目录树")
                        .font(.system(size: 11)).foregroundStyle(DS.sub)
                    Spacer()
                    Button {
                        state.ui.treeCollapsed.toggle()
                    } label: {
                        Image(systemName: state.ui.treeCollapsed ? "chevron.down" : "xmark")
                            .font(.system(size: 9, weight: .bold))
                            .frame(width: 18, height: 16).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).foregroundStyle(DS.dim2)
                    .help(state.ui.treeCollapsed ? "展开目录树" : "收起目录树")
                }
                .padding(.horizontal, DS.gapS).padding(.vertical, 4)
                .background(DS.panel2)
                if !state.ui.treeCollapsed {
                    ScrollViewReader { proxy in
                        ScrollView {
                            VStack(alignment: .leading, spacing: 1) {
                                ForEach(treeRows, id: \.path) { row in
                                    let active = row.path == state.ui.previewPath
                                    Button {
                                        Task { await open(row) }
                                    } label: {
                                        HStack(spacing: 5) {
                                            Image(systemName: row.isDir ? "folder.fill" : "doc")
                                                .font(.system(size: 10))
                                                .foregroundStyle(row.isDir
                                                    ? DS.accent.opacity(0.75) : (active ? DS.accent : DS.faint))
                                            Text(row.display)
                                                .font(.system(size: 11, design: .monospaced))
                                                .foregroundStyle(active ? DS.fg : DS.sub)
                                            Spacer(minLength: 0)
                                        }
                                        .padding(.horizontal, 6).padding(.vertical, 3)
                                        .background(active ? DS.accent.opacity(0.14) : Color.clear,
                                                    in: RoundedRectangle(cornerRadius: 4))
                                        .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)
                                    .id(row.path)
                                }
                            }
                            .padding(DS.gapS)
                        }
                        .onChange(of: state.ui.treeScrollTick) { _, _ in scrollTree(proxy) }
                        .frame(height: 230)
                        .background(DS.bg)
                    }
                    Rectangle().fill(DS.line).frame(height: 1)
                }
                VStack(spacing: 0) {
                    HStack(spacing: DS.gapS) {
                        Image(systemName: "doc.text").font(.system(size: 10)).foregroundStyle(DS.faint)
                        Text(state.ui.previewPath.isEmpty ? "未选择文件" : state.ui.previewPath)
                            .font(.system(size: 11, design: .monospaced)).foregroundStyle(DS.sub)
                            .lineLimit(1).truncationMode(.middle)
                        if !state.ui.previewPath.isEmpty {
                            previewModeBtn("渲染", on: state.ui.mdRender) { state.ui.mdRender = true }
                            previewModeBtn("源码", on: !state.ui.mdRender) { state.ui.mdRender = false }
                        }
                        Spacer()
                        if !state.ui.previewPath.isEmpty {
                            Button {
                                Task {
                                    await state.diffFileSmart(path: state.ui.previewPath)
                                }
                            } label: {
                                Label("与 HEAD 对比", systemImage: "plusminus")
                                    .lineLimit(1).fixedSize()
                            }
                            .buttonStyle(.webToolbar)
                            Button {
                                let ws = state.snapshot?["workspace"].text ?? ""
                                if !ws.isEmpty {
                                    NSWorkspace.shared.activateFileViewerSelecting(
                                        [URL(fileURLWithPath: ws + "/" + state.ui.previewPath)])
                                }
                            } label: {
                                Label("在 Finder 中显示", systemImage: "folder")
                                    .lineLimit(1).fixedSize()
                            }
                            .buttonStyle(.webToolbar)
                            Button {
                                PreviewWindowManager.shared.open(state: state)
                            } label: {
                                Image(systemName: "arrow.up.left.and.arrow.down.right").font(.system(size: 9))
                                    .frame(width: 12)
                            }
                            .buttonStyle(.webToolbar)
                            .help("在新窗口打开预览（可拖动、可缩放）")
                            Button {
                                state.closePreview()
                            } label: {
                                Image(systemName: "xmark").font(.system(size: 8, weight: .bold))
                                    .frame(width: 12)
                            }
                            .buttonStyle(.webToolbar)
                            .help("关闭预览")
                        }
                    }
                    .padding(.horizontal, DS.gapS).padding(.vertical, 5)
                    .background(DS.panel)
                    Rectangle().fill(DS.line).frame(height: 1)
                    if !state.ui.previewNote.isEmpty && state.ui.previewData != nil {
                        HStack(spacing: 6) {
                            Image(systemName: "info.circle").font(.system(size: 10))
                            Text(state.ui.previewNote).font(.system(size: 11)).lineLimit(2)
                            Spacer(minLength: 0)
                        }
                        .foregroundStyle(DS.warn)
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .background(DS.warn.opacity(0.08))
                    }
                    FilePreview(path: state.ui.previewPath, data: state.ui.previewData,
                                note: state.ui.previewNote, mdRender: state.ui.mdRender)
                }
                .frame(maxHeight: .infinity)
            }
        }
        .task(id: state.selectedID) {
            // 有待定位的预览文件时交给 locatePreviewFile 决定加载哪个目录，避免并发抢 tree
            if state.tree == nil && (state.ui.previewPath.isEmpty || state.ui.previewOpenSeq == 0) {
                await state.loadTree(path: "")
            }
        }
        .task(id: state.ui.previewOpenSeq) {
            await locatePreviewFile()
        }
    }

    /// 预览文件变化时让目录树跟过去：不在当前列表就切到父目录，再滚动并高亮该行
    private func locatePreviewFile() async {
        guard state.ui.previewOpenSeq > 0 else { return }
        let path = state.ui.previewPath
        guard state.selectedID != nil, !path.isEmpty else { return }
        if !treeRows.contains(where: { $0.path == path }) {
            if !state.ui.fileResults.isEmpty { state.ui.fileResults = [] }
            await state.loadTree(path: (path as NSString).deletingLastPathComponent)
            guard state.ui.previewPath == path else { return }
            state.ui.treeCollapsed = false
            try? await Task.sleep(nanoseconds: 80_000_000)
            guard state.ui.previewPath == path else { return }
        }
        state.ui.treeScrollPath = path
        state.ui.treeScrollTick += 1
    }

    private func scrollTree(_ proxy: ScrollViewProxy) {
        let path = state.ui.treeScrollPath
        guard !path.isEmpty else { return }
        proxy.scrollTo(path, anchor: .center)
        // 行尚未完成布局时同步滚动可能落空，双击补两次
        for delay in [0.12, 0.35] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                withAnimation(.easeOut(duration: 0.14)) { proxy.scrollTo(path, anchor: .center) }
            }
        }
    }

    /// 大窗预览：独立 NSWindow 承载，渲染/源码互斥，右上角关闭
    struct BigFilePreview: View {
        let state: AppState
        let onClose: () -> Void

        var body: some View {
            VStack(spacing: 0) {
                HStack(spacing: DS.gapS) {
                    Image(systemName: "doc.text").font(.system(size: 11)).foregroundStyle(DS.faint)
                    Text(state.ui.previewPath)
                        .font(.system(size: 12, design: .monospaced)).foregroundStyle(DS.fg)
                        .lineLimit(1).truncationMode(.middle)
                    previewModeBtn("渲染", on: state.ui.mdRender) { state.ui.mdRender = true }
                    previewModeBtn("源码", on: !state.ui.mdRender) { state.ui.mdRender = false }
                    Spacer()
                    Button {
                        onClose()
                    } label: {
                        Label("关闭", systemImage: "xmark.circle")
                    }
                    .buttonStyle(.webToolbar)
                }
                .padding(.horizontal, DS.gapL).padding(.vertical, 6)
                .background(DS.panel)
                Rectangle().fill(DS.line).frame(height: 1)
                if !state.ui.previewNote.isEmpty && state.ui.previewData != nil {
                    HStack(spacing: 6) {
                        Image(systemName: "info.circle").font(.system(size: 10))
                        Text(state.ui.previewNote).font(.system(size: 11)).lineLimit(2)
                        Spacer(minLength: 0)
                    }
                    .foregroundStyle(DS.warn)
                    .padding(.horizontal, 10).padding(.vertical, 5)
                    .background(DS.warn.opacity(0.08))
                }
                FilePreview(path: state.ui.previewPath, data: state.ui.previewData,
                            note: state.ui.previewNote, mdRender: state.ui.mdRender)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .preferredColorScheme(.dark)
        }
    }

    private struct TRow { let path: String; let display: String; let isDir: Bool }

    private var treeRows: [TRow] {
        if !state.ui.fileResults.isEmpty {
            return state.ui.fileResults.map {
                let dir = $0["dir"].boolOr()
                let p = $0["path"].text
                return TRow(path: p, display: dir ? p + "/" : p + "  \($0["size"].intOr())B", isDir: dir)
            }
        }
        guard let tree = state.tree else { return [] }
        var out: [TRow] = []
        func walk(_ node: J, _ depth: Int, _ parent: String) {
            let name = node["name"].text
            let kind = node["type"].text.isEmpty ? (node["dir"].boolOr() ? "dir" : "file") : node["type"].text
            // 用后端给的完整相对路径：自行拼名会丢掉已加载目录的前缀，进子目录后点击/定位全错位
            let rel = node["path"].text.isEmpty ? (parent.isEmpty ? name : parent + "/" + name) : node["path"].text
            let pad = String(repeating: "   ", count: depth)
            let suffix = kind == "dir" ? "/" : "  \(node["size"].intOr())B"
            if !name.isEmpty { out.append(TRow(path: rel, display: pad + name + suffix, isDir: kind == "dir")) }
            for c in node["children"].array { walk(c, depth + 1, rel) }
        }
        let root = tree["root"].exists ? tree["root"] : tree
        let kids = root["children"].array.isEmpty ? tree["entries"].array : root["children"].array
        if kids.isEmpty {
            for c in tree.array { walk(c, 0, "") }
        } else {
            for c in kids { walk(c, 0, "") }
        }
        return out
    }

    private func open(_ row: TRow) async {
        guard state.selectedID != nil else { return }
        if row.isDir {
            await state.loadTree(path: row.path)
            return
        }
        await state.openFile(path: row.path)
    }
}

/// 预览大窗：独立 NSWindow，可拖动、可自由缩放，方便与主窗口并排对比。
final class PreviewWindowManager: NSObject, NSWindowDelegate {
    static let shared = PreviewWindowManager()
    private var window: NSWindow?

    func open(state: AppState) {
        if let w = window {
            w.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let host = NSHostingView(rootView: FilesPane.BigFilePreview(state: state,
                                                                   onClose: { [weak self] in self?.close() }))
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1100, height: 760),
                         styleMask: [.titled, .closable, .resizable, .miniaturizable],
                         backing: .buffered, defer: false)
        w.title = "文件预览"
        w.contentView = host
        w.minSize = NSSize(width: 640, height: 420)
        w.isReleasedWhenClosed = false
        w.appearance = NSAppearance(named: .darkAqua)
        w.backgroundColor = NSColor(DS.bg)
        w.delegate = self
        w.setFrameAutosaveName("CodeAgentFilePreview")
        w.center()
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = w
    }

    func close() {
        window?.close()
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}

/// 对比大窗：与文件预览同样独立成窗，可拖动、可自由缩放
final class DiffWindowManager: NSObject, NSWindowDelegate {
    static let shared = DiffWindowManager()
    private var window: NSWindow?

    func open(state: AppState) {
        if let w = window {
            w.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let host = NSHostingView(rootView: ChangesPane.BigDiff(state: state,
                                                               onClose: { [weak self] in self?.close() }))
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1200, height: 800),
                         styleMask: [.titled, .closable, .resizable, .miniaturizable],
                         backing: .buffered, defer: false)
        w.title = "文件对比"
        w.contentView = host
        w.minSize = NSSize(width: 720, height: 460)
        w.isReleasedWhenClosed = false
        w.appearance = NSAppearance(named: .darkAqua)
        w.backgroundColor = NSColor(DS.bg)
        w.delegate = self
        w.setFrameAutosaveName("CodeAgentDiffWindow")
        w.center()
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = w
    }

    func close() {
        window?.close()
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}
