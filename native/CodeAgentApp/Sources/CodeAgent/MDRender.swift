import SwiftUI
import AppKit

// MARK: - 块级 Markdown 渲染（对应 B/S 端 MD.render）

struct MDBlock: Identifiable {
    // 序号身份：同一段文本重复解析得到相同 id，避免每次 body 重算都整批重建行视图
    var seq = 0
    var id: Int { seq }
    enum Kind {
        case heading(level: Int)
        case para
        case bullet
        case numbered(idx: Int)
        case quote
        case code(lang: String)
        case divider
        case table(header: [String], rows: [[String]], aligns: [HorizontalAlignment])
    }
    var kind: Kind
    var text: String
}

enum MD {
    private static let cacheLock = NSLock()
    private static var blockCache: [String: [MDBlock]] = [:]
    private static var inlineCache: [String: AttributedString] = [:]

    static func blocks(_ src: String) -> [MDBlock] {
        cacheLock.lock()
        let hit = blockCache[src]
        cacheLock.unlock()
        if let hit { return hit }
        let parsed = parseBlocks(src)
        cacheLock.lock()
        if blockCache.count > 400 { blockCache.removeAll(keepingCapacity: true) }
        blockCache[src] = parsed
        cacheLock.unlock()
        return parsed
    }

    private static func parseBlocks(_ src: String) -> [MDBlock] {
        var out: [MDBlock] = []
        let lines = src.components(separatedBy: "\n")
        var inCode = false
        var codeLang = ""
        var codeBuf: [String] = []
        var i = 0
        while i < lines.count {
            let raw = lines[i]
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.hasPrefix("```") {
                if inCode {
                    out.append(MDBlock(kind: .code(lang: codeLang), text: codeBuf.joined(separator: "\n")))
                    codeBuf = []
                    inCode = false
                    codeLang = ""
                } else {
                    inCode = true
                    codeLang = String(line.dropFirst(3)).trimmingCharacters(in: .whitespaces)
                }
                i += 1
                continue
            }
            if inCode { codeBuf.append(raw); i += 1; continue }
            if line.isEmpty { i += 1; continue }
            if let t = table(at: i, lines) {
                out.append(MDBlock(kind: .table(header: t.header, rows: t.rows, aligns: t.aligns), text: ""))
                i = t.end
                continue
            }
            if line == "---" || line == "***" { out.append(MDBlock(kind: .divider, text: "")); i += 1; continue }
            if let m = headLevel(line) { out.append(MDBlock(kind: .heading(level: m.0), text: m.1)); i += 1; continue }
            if line == ">" || line.hasPrefix("> ") {
                out.append(MDBlock(kind: .quote, text: line == ">" ? "" : String(line.dropFirst(2))))
                i += 1
                continue
            }
            if line.hasPrefix("- ") || line.hasPrefix("* ") {
                out.append(MDBlock(kind: .bullet, text: String(line.dropFirst(2))))
                i += 1
                continue
            }
            if let n = numberedItem(line) {
                out.append(MDBlock(kind: .numbered(idx: n.0), text: n.1))
                i += 1
                continue
            }
            out.append(MDBlock(kind: .para, text: line))
            i += 1
        }
        if inCode {
            out.append(MDBlock(kind: .code(lang: codeLang), text: codeBuf.joined(separator: "\n")))
        }
        for i in out.indices { out[i].seq = i }
        return out
    }

    /// Markdown 表格：当前行含 | 且下一行是「只有 -/:/空格」的分隔行（与网页端 md.js 口径一致）
    private static func table(at i: Int, _ lines: [String])
        -> (header: [String], rows: [[String]], aligns: [HorizontalAlignment], end: Int)? {
        guard i + 1 < lines.count else { return nil }
        let head = lines[i].trimmingCharacters(in: .whitespaces)
        guard head.contains("|") else { return nil }
        let sepCells = splitRow(lines[i + 1])
        guard sepCells.count >= 2 else { return nil }
        for c in sepCells {
            let t = c.trimmingCharacters(in: .whitespaces)
            guard t.contains("-"), t.allSatisfy({ $0 == "-" || $0 == ":" || $0 == " " }) else { return nil }
        }
        let header = splitRow(head)
        guard header.count == sepCells.count else { return nil }
        var rows: [[String]] = []
        var j = i + 2
        while j < lines.count {
            let l = lines[j].trimmingCharacters(in: .whitespaces)
            if l.isEmpty || !l.contains("|") || l.hasPrefix("```") { break }
            rows.append(splitRow(l))
            j += 1
        }
        return (header, rows, sepCells.map(alignOf), j)
    }

    private static func splitRow(_ line: String) -> [String] {
        var t = line.trimmingCharacters(in: .whitespaces)
        if t.hasPrefix("|") { t.removeFirst() }
        if t.hasSuffix("|") { t.removeLast() }
        return t.split(separator: "|", omittingEmptySubsequences: false)
            .map { $0.trimmingCharacters(in: .whitespaces) }
    }

    private static func alignOf(_ cell: String) -> HorizontalAlignment {
        let t = cell.trimmingCharacters(in: .whitespaces)
        let left = t.hasPrefix(":")
        let right = t.hasSuffix(":")
        if left && right { return .center }
        if right { return .trailing }
        return .leading
    }

    static func headLevel(_ line: String) -> (Int, String)? {
        var n = 0
        for c in line { if c == "#" { n += 1 } else { break } }
        guard n >= 1, n <= 6, line.count > n,
              line[line.index(line.startIndex, offsetBy: n)] == " " else { return nil }
        return (n, String(line.dropFirst(n + 1)))
    }

    static func numberedItem(_ line: String) -> (Int, String)? {
        var digits = ""
        var rest = Substring(line)
        while let c = rest.first, c.isNumber { digits.append(c); rest = rest.dropFirst() }
        guard !digits.isEmpty, rest.hasPrefix(". ") else { return nil }
        return (Int(digits) ?? 0, String(rest.dropFirst(2)))
    }

    /// 行内语法：**粗体**、*斜体*、`代码`，保留空白换行
    static func inline(_ s: String) -> AttributedString {
        cacheLock.lock()
        let hit = inlineCache[s]
        cacheLock.unlock()
        if let hit { return hit }
        let opts = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        let parsed = (try? AttributedString(markdown: s, options: opts)) ?? AttributedString(s)
        cacheLock.lock()
        if inlineCache.count > 800 { inlineCache.removeAll(keepingCapacity: true) }
        inlineCache[s] = parsed
        cacheLock.unlock()
        return parsed
    }
}

struct MDBlocksView: View {
    let source: String

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            ForEach(MD.blocks(source)) { b in row(b) }
        }
        // 整块可选中：此前只有代码块开了 textSelection，正文（标题/段落/列表）选不中
        .textSelection(.enabled)
    }

    @ViewBuilder
    private func row(_ b: MDBlock) -> some View {
        switch b.kind {
        case .heading(let lv):
            HStack(alignment: .top, spacing: 5) {
                Rectangle().fill(DS.accent)
                    .frame(width: 3, height: lv <= 2 ? 15 : 12)
                    .padding(.top, 2)
                Text(MD.inline(b.text))
                    .font(.system(size: lv <= 1 ? 15 : (lv <= 2 ? 13.5 : 12.5), weight: .semibold))
                    .foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.top, 3)
        case .para:
            Text(MD.inline(b.text))
                .font(DS.mono(12)).foregroundStyle(DS.fg).lineSpacing(3)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        case .bullet:
            HStack(alignment: .top, spacing: 6) {
                Text("•").font(DS.mono(12)).foregroundStyle(DS.accent2)
                Text(MD.inline(b.text))
                    .font(DS.mono(12)).foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.leading, 6)
            .frame(maxWidth: .infinity, alignment: .leading)
        case .numbered(let i):
            HStack(alignment: .top, spacing: 6) {
                Text("\(i).").font(DS.mono(11)).foregroundStyle(DS.accent2)
                Text(MD.inline(b.text))
                    .font(DS.mono(12)).foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.leading, 6)
            .frame(maxWidth: .infinity, alignment: .leading)
        case .quote:
            HStack(alignment: .top, spacing: 6) {
                Rectangle().fill(DS.line).frame(width: 2)
                    .padding(.vertical, 1)
                Text(MD.inline(b.text))
                    .font(DS.mono(12)).foregroundStyle(DS.dim)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        case .divider:
            Rectangle().fill(DS.line).frame(height: 1).padding(.vertical, 2)
        case .table(let header, let rows, let aligns):
            MDTableView(header: header, rows: rows, aligns: aligns)
        case .code(let lang):
            VStack(alignment: .leading, spacing: 0) {
                HStack {
                    Text(lang.isEmpty ? "code" : lang)
                        .font(DS.mono(9, .semibold)).foregroundStyle(DS.faint)
                    Spacer()
                    Button {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(b.text, forType: .string)
                    } label: {
                        Label("复制", systemImage: "doc.on.doc").font(.system(size: 10))
                    }
                    .buttonStyle(.borderless).foregroundStyle(DS.sub)
                }
                .padding(.horizontal, 8).padding(.vertical, 4)
                .background(DS.panel2)
                Text(b.text)
                    .font(DS.mono(11)).foregroundStyle(DS.fg)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(8)
            }
            .background(DS.bg2, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous)
                .stroke(DS.line, lineWidth: 1))
        }
    }
}

// MARK: - 表格

private struct MDTableView: View {
    let header: [String]
    let rows: [[String]]
    let aligns: [HorizontalAlignment]

    var body: some View {
        let cols = max(1, header.count)
        let cells: [String] = header + rows.flatMap { r in
            (0..<cols).map { $0 < r.count ? r[$0] : "" }
        }
        MDTableLayout(columnCount: cols, weights: Self.weights(header: header, rows: rows, cols: cols)) {
            ForEach(cells.indices, id: \.self) { i in
                let isHeader = i < cols
                let align = i % cols < aligns.count ? aligns[i % cols] : .leading
                Text(MD.inline(cells[i]))
                    .font(DS.mono(11, isHeader ? .semibold : .regular))
                    .foregroundStyle(isHeader ? DS.accent2 : DS.fg)
                    .multilineTextAlignment(textAlign(align))
                    .padding(.vertical, 5)
                    .padding(.horizontal, 9)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: frameAlign(align))
                    .background(isHeader ? DS.panel2 : Color.clear)
                    .overlay(alignment: .bottom) {
                        Rectangle().fill(DS.line.opacity(0.6)).frame(height: 0.5)
                    }
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous)
            .stroke(DS.line, lineWidth: 1))
    }

    /// 列宽按内容长度分配（CJK 计 2），过长的列封顶避免一列吃掉整行
    private static func weights(header: [String], rows: [[String]], cols: Int) -> [CGFloat] {
        (0..<cols).map { c in
            var longest = min(displayLen(c < header.count ? header[c] : ""), 40)
            for r in rows where c < r.count {
                longest = max(longest, min(displayLen(r[c]), 40))
            }
            return CGFloat(max(10, longest))
        }
    }

    private static func displayLen(_ s: String) -> Int {
        s.reduce(0) { $0 + ($1.unicodeScalars.first!.value > 0x2E80 ? 2 : 1) }
    }

    private func textAlign(_ a: HorizontalAlignment) -> TextAlignment {
        if a == .center { return .center }
        if a == .trailing { return .trailing }
        return .leading
    }

    private func frameAlign(_ a: HorizontalAlignment) -> Alignment {
        if a == .center { return .center }
        if a == .trailing { return .trailing }
        return .leading
    }
}

/// 单元格由外层按列宽放置，行内单元格高度对齐，背景/分隔线在单元格内部铺满
private struct MDTableLayout: Layout {
    let columnCount: Int
    let weights: [CGFloat]

    struct Cache {
        var widths: [CGFloat] = []
        var heights: [CGFloat] = []
    }

    func makeCache(subviews: Subviews) -> Cache { Cache() }

    private func columnWidths(total: CGFloat) -> [CGFloat] {
        let sum = max(1, weights.reduce(0, +))
        return weights.map { max(40, total * $0 / sum) }
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Cache) -> CGSize {
        let width = proposal.width ?? 640
        let widths = columnWidths(total: width)
        let rowCount = (subviews.count + columnCount - 1) / columnCount
        var heights: [CGFloat] = []
        for r in 0..<rowCount {
            var h: CGFloat = 0
            for c in 0..<columnCount {
                let idx = r * columnCount + c
                if idx >= subviews.count { break }
                h = max(h, subviews[idx].sizeThatFits(ProposedViewSize(width: widths[c], height: nil)).height)
            }
            heights.append(h)
        }
        cache.widths = widths
        cache.heights = heights
        let totalH = heights.reduce(0, +)
        return CGSize(width: width, height: totalH)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Cache) {
        if cache.widths.isEmpty {
            _ = sizeThatFits(proposal: ProposedViewSize(width: bounds.width, height: nil),
                             subviews: subviews, cache: &cache)
        }
        var y = bounds.minY
        for r in 0..<cache.heights.count {
            var x = bounds.minX
            for c in 0..<columnCount {
                let idx = r * columnCount + c
                if idx >= subviews.count { break }
                subviews[idx].place(at: CGPoint(x: x, y: y), anchor: .topLeading,
                                    proposal: ProposedViewSize(width: cache.widths[c], height: cache.heights[r]))
                x += cache.widths[c]
            }
            y += cache.heights[r]
        }
    }
}
