import SwiftUI
import AppKit

/// 自绘输入框（NSTextView）。SwiftUI 的 TextEditor 在时间线高频刷新时会把底层
/// NSTextView 换成新实例（探针实测 _SystemTextFieldFieldEditor → PlatformTextView），
/// 输入法的组合文本（marked text）随之丢失，表现就是「刷屏时输入被打断」。
/// NSViewRepresentable 复用同一个 NSTextView，且组合期间不回写文本。
struct ComposerEditor: NSViewRepresentable {
    @Binding var text: String
    /// 粘贴图片回调（文件名, dataURL）；不设置时粘贴行为与原来一致。
    var onPasteImage: ((String, String) -> Void)? = nil

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> NSScrollView {
        let tv = PasteTextView()
        tv.onPasteImage = { [weak coordinator = context.coordinator] name, dataURL in
            coordinator?.parent.onPasteImage?(name, dataURL)
        }
        tv.delegate = context.coordinator
        tv.isRichText = false
        tv.allowsUndo = true
        tv.isEditable = true
        tv.isSelectable = true
        tv.font = .monospacedSystemFont(ofSize: 13, weight: .regular)
        tv.textColor = NSColor(srgbRed: 0.859, green: 0.890, blue: 0.933, alpha: 1)
        tv.insertionPointColor = NSColor(srgbRed: 0.298, green: 0.624, blue: 0.996, alpha: 1)
        tv.drawsBackground = false
        tv.textContainerInset = NSSize(width: 5, height: 4)
        tv.isAutomaticQuoteSubstitutionEnabled = false
        tv.isAutomaticDashSubstitutionEnabled = false
        tv.isAutomaticTextReplacementEnabled = false
        tv.isAutomaticSpellingCorrectionEnabled = false
        tv.isContinuousSpellCheckingEnabled = false
        tv.usesFindBar = false
        tv.isVerticallyResizable = true
        tv.isHorizontallyResizable = false
        tv.autoresizingMask = [.width]
        tv.minSize = NSSize(width: 0, height: 0)
        tv.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude)
        tv.textContainer?.widthTracksTextView = true
        tv.textContainer?.containerSize = NSSize(width: 0, height: CGFloat.greatestFiniteMagnitude)

        let scroll = NSScrollView()
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.hasVerticalScroller = false
        scroll.hasHorizontalScroller = false
        scroll.autohidesScrollers = true
        scroll.documentView = tv
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        guard let tv = scroll.documentView as? NSTextView else { return }
        context.coordinator.parent = self
        // 组合中（marked text）绝不能回写：会把输入法正在拼的文本顶掉
        if tv.string != text, !tv.hasMarkedText() {
            let sel = tv.selectedRange()
            tv.string = text
            let len = (text as NSString).length
            tv.setSelectedRange(NSRange(location: min(sel.location, len), length: 0))
        }
    }

    final class Coordinator: NSObject, NSTextViewDelegate {
        var parent: ComposerEditor

        init(_ parent: ComposerEditor) { self.parent = parent }

        func textDidChange(_ notification: Notification) {
            guard let tv = notification.object as? NSTextView else { return }
            let s = tv.string
            guard parent.text != s else { return }
            // 回调发生在文本系统处理按键的同一轮里，同步写会触发「视图更新中改状态」
            DispatchQueue.main.async { [weak self] in
                guard let self, self.parent.text != s else { return }
                self.parent.text = s
            }
        }
    }
}

/// 拦截图片粘贴（截图位图 / 复制的图片文件）转交附件区；其余粘贴走系统原路径。
final class PasteTextView: NSTextView {
    var onPasteImage: ((String, String) -> Void)?

    override func paste(_ sender: Any?) {
        // 剪贴板同时带纯文本时让系统粘文本（Excel/网页整段复制常附带位图），只有
        // 纯图片剪贴板才转附件区，避免把文字复制误判成插图。
        if !Self.hasPlainTextOnPasteboard(), let handler = onPasteImage,
           let img = Self.pastedImage() {
            handler(img.name, "data:\(img.mime);base64," + img.data.base64EncodedString())
            return
        }
        super.paste(sender)
    }

    /// 纯图片剪贴板时 NSTextView 读不出任何文本类型，会把「粘贴」菜单项/⌘V 校验为
    /// 禁用，paste(_:) 根本不触发；这里自行放行，事件才能走到上面的覆写。
    override func validateUserInterfaceItem(_ item: NSValidatedUserInterfaceItem) -> Bool {
        if item.action == #selector(NSText.paste(_:)), !Self.hasPlainTextOnPasteboard(),
           Self.hasPasteboardImage() {
            return true
        }
        return super.validateUserInterfaceItem(item)
    }

    private static func hasPlainTextOnPasteboard() -> Bool {
        NSPasteboard.general.availableType(from: [.string]) != nil
    }

    private static func hasPasteboardImage() -> Bool {
        let pb = NSPasteboard.general
        if pb.availableType(from: [.tiff, .png]) != nil { return true }
        let opts: [NSPasteboard.ReadingOptionKey: Any] =
            [.urlReadingContentsConformToTypes: ["public.image"]]
        if let urls = pb.readObjects(forClasses: [NSURL.self], options: opts) as? [URL],
           !urls.isEmpty { return true }
        return NSImage(pasteboard: pb) != nil
    }

    /// 与 attachImages 同口径：5MB 上限、按扩展名定 mime；位图统一转 PNG。
    private static func pastedImage() -> (data: Data, name: String, mime: String)? {
        let pb = NSPasteboard.general
        let opts: [NSPasteboard.ReadingOptionKey: Any] =
            [.urlReadingContentsConformToTypes: ["public.image"]]
        if let urls = pb.readObjects(forClasses: [NSURL.self], options: opts) as? [URL],
           let u = urls.first, let d = try? Data(contentsOf: u), d.count <= 5_000_000 {
            let ext = u.pathExtension.lowercased()
            let mime = ext == "png" ? "image/png"
                : (ext == "gif" ? "image/gif" : (ext == "webp" ? "image/webp" : "image/jpeg"))
            return (d, u.lastPathComponent, mime)
        }
        guard let img = NSImage(pasteboard: pb),
              let tiff = img.tiffRepresentation,
              let rep = NSBitmapImageRep(data: tiff),
              let png = rep.representation(using: .png, properties: [:]),
              png.count <= 5_000_000 else { return nil }
        return (png, "剪贴板图片.png", "image/png")
    }
}
