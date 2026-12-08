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
        for raw in lines {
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
                continue
            }
            if inCode { codeBuf.append(raw); continue }
            if line.isEmpty { continue }
            if line == "---" || line == "***" { out.append(MDBlock(kind: .divider, text: "")); continue }
            if let m = headLevel(line) { out.append(MDBlock(kind: .heading(level: m.0), text: m.1)); continue }
            if line == ">" || line.hasPrefix("> ") {
                out.append(MDBlock(kind: .quote, text: line == ">" ? "" : String(line.dropFirst(2))))
                continue
            }
            if line.hasPrefix("- ") || line.hasPrefix("* ") {
                out.append(MDBlock(kind: .bullet, text: String(line.dropFirst(2))))
                continue
            }
            if let n = numberedItem(line) {
                out.append(MDBlock(kind: .numbered(idx: n.0), text: n.1))
                continue
            }
            out.append(MDBlock(kind: .para, text: line))
        }
        if inCode {
            out.append(MDBlock(kind: .code(lang: codeLang), text: codeBuf.joined(separator: "\n")))
        }
        for i in out.indices { out[i].seq = i }
        return out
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
