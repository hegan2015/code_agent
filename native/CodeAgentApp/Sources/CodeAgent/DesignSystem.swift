import SwiftUI
import AppKit
import UniformTypeIdentifiers

import SwiftUI
import AppKit
import UniformTypeIdentifiers

/// 现场日志：GUI 进程的 print 会被丢弃，空白类问题需要事后取证
enum Trace {
    private static let path = ProcessInfo.processInfo.environment["CA_TRACE_FILE"] ?? "/tmp/ca_trace.log"

    static func log(_ msg: String) {
        let line = "\(Int(Date().timeIntervalSince1970)) \(msg)\n"
        let url = URL(fileURLWithPath: path)
        if let h = try? FileHandle(forWritingTo: url) {
            h.seekToEndOfFile()
            h.write(line.data(using: .utf8) ?? Data())
            try? h.close()
        } else {
            try? line.write(to: url, atomically: true, encoding: .utf8)
        }
    }
}

// MARK: - 设计令牌
//
// 与 B/S 端 src/main/resources/static/app.css 的 :root 一一对应：同一套深色底、
// 同一套等宽字体、同一套语义色，客户端和浏览器看起来是同一个产品。
// 说明：本机 SDK 没有 SwiftUI 宏插件（@State/@Binding 展不开），
// 所以局部 UI 状态统一挂在 AppState.ui 上，用手写 Binding 读写。

func hex(_ v: UInt32, _ a: Double = 1) -> Color {
    Color(red: Double((v >> 16) & 0xFF) / 255, green: Double((v >> 8) & 0xFF) / 255,
          blue: Double(v & 0xFF) / 255, opacity: a)
}

enum DS {
    // 间距
    static let gapXS: CGFloat = 4
    static let gapS: CGFloat = 8
    static let gapM: CGFloat = 12
    static let gapL: CGFloat = 16

    // --bg / --bg2 / --panel / --panel2 / --panel3
    static let bg = hex(0x0D1017)
    static let bg2 = hex(0x10141C)
    static let panel = hex(0x151A23)
    static let panel2 = hex(0x1B212C)
    static let panel3 = hex(0x212936)
    // --line / --line2
    static let line = hex(0x2A3240)
    static let line2 = hex(0x374152)
    // --fg / --dim / --dim2
    static let fg = hex(0xDBE3EE)
    static let dim = hex(0x8B97A8)
    static let dim2 = hex(0x6B7688)
    // --accent / --accent2 / --ok / --warn / --err
    static let accent = hex(0x4C9FFE)
    static let accent2 = hex(0x6FB6FF)
    static let ok = hex(0x3FB950)
    static let warn = hex(0xD29922)
    static let err = hex(0xF85149)
    // diff 专用前景：.diff-line.changed.add/.del .diff-code
    static let addText = hex(0x9AF0A5)
    static let delText = hex(0xFFB4AE)
    static let addText2 = hex(0x7EE787)
    static let delText2 = hex(0xFF9B95)
    // 语法高亮：.tok-*
    static let tokKeyword = hex(0xFF7B72)
    static let tokString = hex(0xA5D6FF)
    static let tokNumber = hex(0xD2A8FF)
    static let tokLiteral = hex(0xFFA657)

    static let ring = accent.opacity(0.35)

    // --r-sm / --r-md / --r-lg / .modal-card
    static let rSM: CGFloat = 6
    static let rMD: CGFloat = 8
    static let rLG: CGFloat = 10
    static let rCard: CGFloat = 12

    /// var(--mono)：全站等宽，13px 基准
    static func mono(_ size: CGFloat = 12, _ w: Font.Weight = .regular) -> Font {
        .system(size: size, weight: w, design: .monospaced)
    }

    /// 旧名字保持可用，统一映射到 B/S 令牌
    static let text = fg
    static let sub = dim
    static let faint = dim2
    static let surface = bg2
    static let sunken = bg

    static func tint(_ l: TimelineItem.Level) -> Color {
        switch l {
        case .ok: return ok
        case .warn: return warn
        case .error: return err
        case .think: return accent2
        case .tool: return accent
        case .info: return accent
        }
    }

    /// .state-idle / .state-running / .state-awaiting
    static func stateColor(_ s: String) -> Color {
        switch s {
        case "RUNNING": return ok
        case "AWAITING_APPROVAL": return warn
        case "ERROR", "FAILED": return err
        case "IDLE": return dim
        default: return dim2
        }
    }

    /// color-mix(in srgb, <c> <p>%, var(--line))：状态色边框
    static func mixedBorder(_ c: Color, _ p: Double = 0.55) -> Color {
        c.opacity(p)
    }
}

/// .event-glyph：小圆角方块 + 图标，比裸 emoji 整齐
struct IconChip: View {
    let symbol: String
    let color: Color
    var size: CGFloat = 22

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.5, weight: .semibold))
            .foregroundStyle(color)
            .frame(width: size, height: size)
            .background(color.opacity(0.10), in: RoundedRectangle(cornerRadius: DS.rSM, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: DS.rSM, style: .continuous)
                .stroke(color.opacity(0.42), lineWidth: 1))
    }
}

/// .event-stat：竖排标签 + 数值
struct Stat: View {
    let label: String
    let value: String
    var color: Color = DS.fg

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(label).font(DS.mono(10)).foregroundStyle(DS.dim2)
            Text(value).font(DS.mono(12, .semibold))
                .foregroundStyle(color).monospacedDigit().lineLimit(1)
        }
        .padding(.horizontal, 10).padding(.vertical, 7)
        .frame(minWidth: 82, alignment: .leading)
        .background(DS.bg2.opacity(0.72), in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
    }
}

/// .chip：胶囊标签
struct Chip: View {
    let text: String
    var color: Color = DS.dim
    var border: Color?
    var dot: Bool = false

    var body: some View {
        HStack(spacing: 6) {
            if dot { Circle().fill(color).frame(width: 6, height: 6) }
            Text(text).font(DS.mono(11)).foregroundStyle(color)
                .lineLimit(1).truncationMode(.tail)
        }
        .padding(.horizontal, 9).padding(.vertical, 3)
        .background(DS.panel2, in: Capsule())
        .overlay(Capsule().stroke(border ?? DS.line, lineWidth: 1))
    }
}

/// .badge / .event-badge：语义色胶囊
struct Badge: View {
    let text: String
    var color: Color = DS.dim

    var body: some View {
        Text(text).font(DS.mono(10, .medium))
            .foregroundStyle(color)
            .padding(.horizontal, 8).padding(.vertical, 2)
            .background(color.opacity(0.09), in: Capsule())
            .overlay(Capsule().stroke(color.opacity(0.48), lineWidth: 1))
    }
}

/// .track + .fill + .mark：预算/上下文进度条，80% 处有一条刻度
struct BudgetTrack: View {
    let pct: Double
    var tone: Color = DS.accent

    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(DS.panel2)
                    .overlay(Capsule().stroke(DS.line, lineWidth: 1))
                Capsule()
                    .fill(LinearGradient(colors: [tone, tone.opacity(0.75)],
                                         startPoint: .leading, endPoint: .trailing))
                    .frame(width: max(0, min(1, pct)) * g.size.width)
                Rectangle().fill(DS.dim2).frame(width: 1)
                    .offset(x: g.size.width * 0.8)
            }
        }
        .frame(height: 6)
    }
}

/// .mon-label / .chg-sec-head / .result-changes-head：小号大写分区标题
struct SectionLabel: View {
    let text: String
    var body: some View {
        Text(text.uppercased()).font(DS.mono(10, .semibold))
            .foregroundStyle(DS.dim2).tracking(0.8)
    }
}

// MARK: - 按钮（button / button.ghost / .approval button.y / .n）

struct WebButtonStyle: ButtonStyle {
    enum Kind { case primary, ghost, ok, no, seg, segOn }
    var kind: Kind = .primary
    var padH: CGFloat = 14
    var padV: CGFloat = 6
    var fontSize: CGFloat? = nil

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .font(DS.mono(fontSize ?? (kind == .primary || kind == .ok || kind == .no ? 12 : 11),
                          kind == .ghost ? .regular : .semibold))
            .foregroundStyle(fg)
            .padding(.horizontal, padH).padding(.vertical, padV)
            .background(background(pressed))
            .clipShape(RoundedRectangle(cornerRadius: kind == .seg || kind == .segOn ? 7 : DS.rMD, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: kind == .seg || kind == .segOn ? 7 : DS.rMD, style: .continuous)
                .stroke(kind == .ghost ? DS.line : .clear, lineWidth: 1))
            .opacity(configuration.isPressed ? 0.9 : 1)
            .offset(y: pressed ? 1 : 0)
    }

    private var fg: Color {
        switch kind {
        case .primary: return hex(0x06121F)
        case .ok: return hex(0x06210C)
        case .no: return hex(0x2A0705)
        case .ghost: return DS.fg
        case .seg: return DS.dim
        case .segOn: return DS.fg
        }
    }

    @ViewBuilder
    private func background(_ pressed: Bool) -> some View {
        switch kind {
        case .primary:
            LinearGradient(colors: [DS.accent2, DS.accent], startPoint: .top, endPoint: .bottom)
        case .ok:
            LinearGradient(colors: [hex(0x4AC95E), DS.ok], startPoint: .top, endPoint: .bottom)
        case .no:
            LinearGradient(colors: [hex(0xFF6B63), DS.err], startPoint: .top, endPoint: .bottom)
        case .ghost:
            (pressed ? DS.panel3 : DS.panel2)
        case .seg:
            Color.clear
        case .segOn:
            DS.accent.opacity(0.16)
        }
    }
}

extension ButtonStyle where Self == WebButtonStyle {
    static var webPrimary: WebButtonStyle { WebButtonStyle(kind: .primary) }
    static var webGhost: WebButtonStyle { WebButtonStyle(kind: .ghost) }
    static var webOK: WebButtonStyle { WebButtonStyle(kind: .ok) }
    static var webNo: WebButtonStyle { WebButtonStyle(kind: .no) }
    static var webMini: WebButtonStyle { WebButtonStyle(kind: .ghost, padH: 8, padV: 2) }
    /// 预览/对比工具条上的小按钮：比 webMini 再小一号字
    static var webToolbar: WebButtonStyle { WebButtonStyle(kind: .ghost, padH: 7, padV: 2, fontSize: 10) }
    static var webSeg: WebButtonStyle { WebButtonStyle(kind: .seg, padH: 10, padV: 4) }
    static var webSegOn: WebButtonStyle { WebButtonStyle(kind: .segOn, padH: 10, padV: 4) }
}

/// .card / .modal-card：面板 + 1px 边 + 圆角
struct CardBG: View {
    var radius: CGFloat = DS.rLG
    var fill: Color = DS.panel
    var stroke: Color = DS.line
    var body: some View {
        RoundedRectangle(cornerRadius: radius, style: .continuous)
            .fill(fill)
            .overlay(RoundedRectangle(cornerRadius: radius, style: .continuous).stroke(stroke, lineWidth: 1))
    }
}

/// .pick-btn：胶囊选择器外观
struct PickPill: View {
    let label: String
    let value: String
    var warn = false
    var body: some View {
        HStack(spacing: 6) {
            Text(label).font(DS.mono(11)).foregroundStyle(DS.dim)
            Text(value).font(DS.mono(10, .semibold)).foregroundStyle(warn ? DS.warn : DS.fg).lineLimit(1)
            Text("▾").font(DS.mono(9)).foregroundStyle(DS.dim2)
        }
        .padding(.horizontal, 12).padding(.vertical, 4)
        .background(DS.panel2, in: Capsule())
        .overlay(Capsule().stroke(DS.line, lineWidth: 1))
    }
}

/// NSMenu 回调（SwiftUI Menu 的 borderlessButton 样式在 macOS 26 只画第一个 Text，吞掉自定义标签）
final class PillPick: NSObject {
    let id: String
    let pick: (String) -> Void
    init(_ id: String, _ p: @escaping (String) -> Void) { self.id = id; pick = p }
}

final class PillMenuTarget: NSObject {
    @objc func fire(_ item: NSMenuItem) {
        guard let p = item.representedObject as? PillPick else { return }
        p.pick(p.id)
    }
}

let pillMenuTarget = PillMenuTarget()
