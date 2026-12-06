import SwiftUI
import AppKit

/// 自绘输入框（NSTextView）。SwiftUI 的 TextEditor 在时间线高频刷新时会把底层
/// NSTextView 换成新实例（探针实测 _SystemTextFieldFieldEditor → PlatformTextView），
/// 输入法的组合文本（marked text）随之丢失，表现就是「刷屏时输入被打断」。
/// NSViewRepresentable 复用同一个 NSTextView，且组合期间不回写文本。
struct ComposerEditor: NSViewRepresentable {
    @Binding var text: String

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> NSScrollView {
        let tv = NSTextView()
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
