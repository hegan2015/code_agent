import SwiftUI
import AppKit
import PDFKit

// MARK: - 语法高亮
//
// 自己按正则上色，不引第三方库（本机没有 Xcode，加依赖会拖慢构建）。
// 只对前 200k 字符着色：再大的文件人也不会在这个面板里读。

enum Highlight {
    private static let maxChars = 200_000

    static let keywords: [String: [String]] = [
        "swift": ["import", "func", "let", "var", "struct", "class", "enum", "protocol", "extension", "return",
                  "if", "else", "guard", "switch", "case", "default", "for", "while", "break", "continue",
                  "async", "await", "throws", "try", "catch", "do", "in", "is", "as", "some", "any", "nil",
                  "true", "false", "self", "init", "deinit", "static", "private", "public", "internal", "final",
                  "override", "mutating", "lazy", "weak", "unowned", "typealias", "associatedtype", "where"],
        "java": ["package", "import", "public", "private", "protected", "class", "interface", "enum", "record",
                 "extends", "implements", "static", "final", "void", "int", "long", "double", "boolean", "var",
                 "new", "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break",
                 "continue", "try", "catch", "finally", "throw", "throws", "this", "super", "null", "true",
                 "false", "instanceof", "synchronized", "volatile", "abstract", "sealed", "yield"],
        "js": ["import", "export", "from", "const", "let", "var", "function", "return", "if", "else", "for",
               "while", "switch", "case", "default", "break", "continue", "new", "class", "extends", "async",
               "await", "try", "catch", "finally", "throw", "typeof", "instanceof", "null", "undefined", "true",
               "false", "this", "of", "in", "yield"],
        "py": ["import", "from", "as", "def", "class", "return", "if", "elif", "else", "for", "while", "break",
               "continue", "pass", "try", "except", "finally", "raise", "with", "lambda", "yield", "global",
               "nonlocal", "assert", "None", "True", "False", "and", "or", "not", "in", "is", "async", "await"],
        "go": ["package", "import", "func", "var", "const", "type", "struct", "interface", "map", "chan", "go",
               "defer", "return", "if", "else", "for", "range", "switch", "case", "default", "break", "continue",
               "nil", "true", "false", "make", "new", "select"],
        "sh": ["if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until", "case", "esac",
               "function", "return", "local", "export", "readonly", "shift", "exit", "set", "echo", "cd"],
    ]

    /// 扩展名 → 关键字表；不认识的按通用规则（字符串/注释/数字）着色
    static func keywordsFor(_ path: String) -> [String] {
        let ext = (path as NSString).pathExtension.lowercased()
        switch ext {
        case "swift": return keywords["swift"] ?? []
        case "java", "kt", "scala", "groovy": return keywords["java"] ?? []
        case "js", "jsx", "ts", "tsx", "mjs", "vue", "json": return keywords["js"] ?? []
        case "py": return keywords["py"] ?? []
        case "go": return keywords["go"] ?? []
        case "sh", "bash", "zsh": return keywords["sh"] ?? []
        case "md", "yml", "yaml", "toml", "ini", "conf", "xml", "html", "css", "sql", "c", "h", "cpp", "m", "rs":
            return keywords["js"] ?? []
        default: return keywords["swift"] ?? []
        }
    }

    static func attributed(_ raw: String, path: String) -> AttributedString {
        let key = "\((path as NSString).pathExtension.lowercased())\u{1}\(raw)" as NSString
        if let hit = lineCache.object(forKey: key) { return hit.v }
        let v = compute(raw, path: path)
        lineCache.setObject(AttrBox(v), forKey: key)
        return v
    }

    /// 按行缓存着色结果：会话流式刷新时 body 每秒重入多次，
    /// 不缓存就要对每个可见行重跑 9 条正则（且正则每次都重新编译）
    private final class AttrBox {
        let v: AttributedString
        init(_ v: AttributedString) { self.v = v }
    }
    private static let lineCache: NSCache<NSString, AttrBox> = {
        let c = NSCache<NSString, AttrBox>()
        c.countLimit = 5_000
        return c
    }()
    private static let regexCache = NSCache<NSString, NSRegularExpression>()

    private static func compiled(_ pattern: String) -> NSRegularExpression? {
        if let hit = regexCache.object(forKey: pattern as NSString) { return hit }
        guard let re = try? NSRegularExpression(pattern: pattern) else { return nil }
        regexCache.setObject(re, forKey: pattern as NSString)
        return re
    }

    private static func compute(_ raw: String, path: String) -> AttributedString {
        let text = raw.count > maxChars ? String(raw.prefix(maxChars)) + "\n…（过长，仅着色前 20 万字符）" : raw
        var out = AttributedString(text)
        out.foregroundColor = DS.fg
        let ns = text as NSString

        func apply(_ pattern: String, _ color: Color) {
            guard let re = compiled(pattern) else { return }
            let range = NSRange(location: 0, length: ns.length)
            for m in re.matches(in: text, options: [], range: range) {
                guard let r = Range(m.range, in: text), let ar = Range(r, in: out) else { continue }
                out[ar].foregroundColor = color
            }
        }

        // 注释
        apply("#[^\\n]*", DS.dim2)
        apply("//[^\\n]*", DS.dim2)
        apply("/\\*[\\s\\S]*?\\*/", DS.dim2)
        apply("\"\"\"[\\s\\S]*?\"\"\"", DS.tokLiteral)
        // 字符串
        apply("\"(?:[^\"\\\\\\n]|\\\\.)*\"", DS.tokString)
        apply("'(?:[^'\\\\\\n]|\\\\.)*'", DS.tokString)
        // 数字
        apply("\\b\\d+(?:\\.\\d+)?\\b", DS.tokNumber)
        // 关键字
        let kws = keywordsFor(path)
        if !kws.isEmpty {
            apply("\\b(" + kws.joined(separator: "|") + ")\\b", DS.accent2)
        }
        // Markdown 标题
        if (path as NSString).pathExtension.lowercased() == "md" {
            apply("(?m)^#{1,6}[^\\n]*", DS.accent2)
        }
        return out
    }
}

struct CodeText: View {
    let text: String
    let path: String
    var numbered: Bool = true

    /// 按行渲染并自动换行：此前横向 ScrollView 会把长行裁在窗口边缘，
    /// 且行号列（固定 16pt/行）与正文行高错位，看起来像“只有一半”。
    /// 行数组只切一次：原先 lines 是计算属性，每个可见行访问都重新切分全文，大文件直接卡死主线程。
    var body: some View {
        let lines = text.components(separatedBy: "\n")
        let count = min(lines.count, 20_000)
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 0) {
                ForEach(0..<count, id: \.self) { i in
                    HStack(alignment: .top, spacing: 0) {
                        if numbered {
                            Text("\(i + 1)")
                                .font(DS.mono(11))
                                .foregroundStyle(DS.dim2)
                                .frame(width: 46, alignment: .trailing)
                                .padding(.trailing, 8)
                                .background(DS.bg)
                        }
                        Text(Highlight.attributed(lines[i], path: path))
                            .font(DS.mono(12))
                            .lineSpacing(3)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .textSelection(.enabled)
                            .padding(.horizontal, 10)
                    }
                    .padding(.vertical, 1)
                }
            }
            .padding(.vertical, 8)
        }
        .background(DS.bg2)
    }
}

// MARK: - 文件预览

struct PDFKitView: NSViewRepresentable {
    let data: Data

    final class Holder { var data: Data? }

    func makeCoordinator() -> Holder { Holder() }

    func makeNSView(context: Context) -> PDFView {
        let v = PDFView()
        v.autoScales = true
        v.displayMode = .singlePageContinuous
        v.backgroundColor = NSColor(DS.bg)
        return v
    }

    func updateNSView(_ v: PDFView, context: Context) {
        guard context.coordinator.data != data else { return }
        context.coordinator.data = data
        v.document = PDFDocument(data: data)
    }
}

/// 按扩展名分流：图片 / PDF / Markdown / 代码
struct FilePreview: View {
    let path: String
    let data: Data?
    var note: String = ""
    var mdRender = true

    private var ext: String { (path as NSString).pathExtension.lowercased() }

    var body: some View {
        Group {
            if data == nil {
                VStack(spacing: DS.gapS) {
                    placeholder(path.isEmpty || note.isEmpty ? "doc.questionmark" : "exclamationmark.triangle",
                               note.isEmpty ? "选左侧文件查看内容" : note,
                               note.isEmpty ? DS.faint : (note.hasPrefix("预览失败") ? DS.err : DS.warn))
                }
            } else if ["png", "jpg", "jpeg", "gif", "heic", "webp", "tiff", "bmp"].contains(ext),
                      let img = NSImage(data: data!) {
                ScrollView([.horizontal, .vertical]) {
                    Image(nsImage: img).resizable().aspectRatio(contentMode: .fit)
                        .padding(DS.gapM)
                }
                .background(DS.sunken.opacity(0.4))
            } else if ext == "pdf" {
                PDFKitView(data: data!)
            } else if !mdRender {
                plainSource
            } else if ext == "md" || ext == "markdown" {
                markdown
            } else {
                CodeText(text: decoded, path: path)
            }
        }
    }

    private var plainSource: some View {
        ScrollView([.horizontal, .vertical]) {
            Text(decoded)
                .font(DS.mono(12))
                .foregroundStyle(DS.fg)
                .textSelection(.enabled)
                .padding(DS.gapM)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(DS.sunken.opacity(0.3))
    }

    private var decoded: String {
        if let s = String(data: data ?? Data(), encoding: .utf8) { return s }
        return "（非 UTF-8 文本，无法预览）"
    }

    private var markdown: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DS.gapS) {
                HStack {
                    Text("渲染").font(.system(size: 10, weight: .semibold)).foregroundStyle(DS.faint)
                    Spacer()
                }
                MDBlocksView(source: decoded)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(DS.gapL)
        }
        .background(DS.surface)
    }

    private func placeholder(_ symbol: String, _ text: String, _ color: Color) -> some View {
        VStack(spacing: DS.gapS) {
            Image(systemName: symbol).font(.system(size: 26)).foregroundStyle(color)
            Text(text).font(.callout).foregroundStyle(DS.sub)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(DS.sunken.opacity(0.25))
    }
}

// MARK: - Diff 视图（行内 / 并排 × 全部 / 仅变更）

enum DiffMode: String, CaseIterable, Identifiable {
    case unified = "行内"
    case split = "并排"
    var id: String { rawValue }
}

struct DiffLine: Identifiable {
    // 序号身份：同一对内容重复构建得到相同 id，避免父视图每次重绘都整批重建行视图
    var seq = 0
    var id: Int { seq }
    let mark: String      // " " / "+" / "-"
    let left: String
    let right: String
    var leftNo: Int?
    var rightNo: Int?
}

struct DiffViewer: View {
    let before: String
    let after: String
    var mode: DiffMode = .unified
    var onlyChanged: Bool = false
    var maxHeight: CGFloat = 420
    /// 换文件/换轮次/换对比范围时重建滚动容器：SwiftUI 会保留旧滚动偏移，
    /// 不重置就会落在上一个文件的中段（Web 每次整块重渲染，从文件头/首个改动开始）
    var resetKey: String = ""

    var body: some View {
        let rows = Self.cachedBuild(before, after, mode: mode, onlyChanged: onlyChanged)
        VStack(alignment: .leading, spacing: 0) {
            header(rows)
            // 只纵向滚动：横向滚动的容器里行宽会塌成最小固有宽度，长行被挤成窄条反复折行
            // 两种模式都让行铺满面板宽度、长行折行
            ScrollView(.vertical) {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(rows) { r in row(r) }
                }
                .padding(.vertical, 4)
                .frame(maxWidth: .infinity)
            }
            .id("\(resetKey)|\(mode.rawValue)|\(onlyChanged)")
            .frame(maxHeight: maxHeight)
        }
        .background(DS.bg2, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous).stroke(DS.line, lineWidth: 1))
    }

    /// 对比结果按内容缓存：会话流式刷新时父视图每秒重绘多次，
    /// 不缓存每次都要在主线程重跑 O(行数²) 的 LCS。
    private final class RowsBox {
        let rows: [DiffLine]
        init(_ r: [DiffLine]) { rows = r }
    }
    private static let rowsCache: NSCache<NSString, RowsBox> = {
        let c = NSCache<NSString, RowsBox>()
        c.countLimit = 24
        return c
    }()

    static func cachedBuild(_ a: String, _ b: String, mode: DiffMode, onlyChanged: Bool) -> [DiffLine] {
        let key = "\(a.count):\(a.hashValue):\(b.count):\(b.hashValue):\(mode.rawValue):\(onlyChanged)" as NSString
        if let hit = rowsCache.object(forKey: key) { return hit.rows }
        var out = mode == .split ? build(a, b) : unified(a, b)
        if onlyChanged { out = out.filter { $0.mark != " " } }
        rowsCache.setObject(RowsBox(out), forKey: key)
        return out
    }

    /// 行内模式：原始 -/+ 逐行展示（配对会把新增行吞掉，只看到旧行）
    static func unified(_ a: String, _ b: String) -> [DiffLine] {
        var out: [DiffLine] = []
        var ln = 0, rn = 0
        for (i, pair) in rows(a, b).enumerated() {
            let (m, t) = pair
            var d: DiffLine
            switch m {
            case "-":
                ln += 1
                d = DiffLine(mark: "-", left: t, right: "", leftNo: ln, rightNo: nil)
            case "+":
                rn += 1
                d = DiffLine(mark: "+", left: "", right: t, leftNo: nil, rightNo: rn)
            default:
                ln += 1; rn += 1
                d = DiffLine(mark: " ", left: t, right: t, leftNo: ln, rightNo: rn)
            }
            d.seq = i
            out.append(d)
        }
        return out
    }

    /// 增删行数：按左右行号统计（并排模式配对行 mark 只有 "-"，按 mark 数会把新增漏掉）
    static func counts(_ rows: [DiffLine]) -> (add: Int, del: Int) {
        (rows.filter { $0.mark != " " && $0.rightNo != nil }.count,
         rows.filter { $0.mark != " " && $0.leftNo != nil }.count)
    }

    /// 清单行数的唯一口径：与本视图头部用同一份缓存 diff 计算
    static func counts(_ before: String, _ after: String) -> (add: Int, del: Int) {
        counts(cachedBuild(before, after, mode: .unified, onlyChanged: false))
    }

    private func header(_ rows: [DiffLine]) -> some View {
        let c = Self.counts(rows)
        let add = c.add, del = c.del
        return HStack(spacing: DS.gapS) {
            Image(systemName: "plusminus.circle").font(.system(size: 11)).foregroundStyle(DS.dim)
            Text("+\(add)").font(DS.mono(11, .bold)).foregroundStyle(DS.addText2)
            Text("−\(del)").font(DS.mono(11, .bold)).foregroundStyle(DS.delText2)
            Text(mode == .split ? "并排对比" : "行内对比")
                .font(DS.mono(10)).foregroundStyle(DS.dim2)
            if onlyChanged { Text("仅变更").font(DS.mono(10)).foregroundStyle(DS.dim2) }
            Spacer()
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .background(DS.panel2)
    }

    @ViewBuilder
    private func row(_ r: DiffLine) -> some View {
        if mode == .split {
            HStack(alignment: .top, spacing: 0) {
                cell(r.left, mark: r.mark == "+" ? " " : r.mark, no: r.leftNo,
                     color: r.mark == "-" ? DS.delText : DS.fg,
                     bg: r.mark == "-" ? DS.err.opacity(0.13) : Color.clear)
                Rectangle().fill(DS.line).frame(width: 1)
                cell(r.right, mark: r.mark == "-" ? " " : r.mark, no: r.rightNo,
                     color: r.mark == "+" ? DS.addText : DS.fg,
                     bg: r.mark == "+" ? DS.ok.opacity(0.13) : Color.clear)
            }
        } else {
            HStack(alignment: .top, spacing: 6) {
                Text(r.mark == " " ? "" : r.mark)
                    .font(DS.mono(11, .bold))
                    .foregroundStyle(markColor(r.mark))
                    .frame(width: 12, alignment: .trailing)
                Text(r.left.isEmpty ? r.right : r.left)
                    .font(DS.mono(12))
                    .foregroundStyle(r.mark == " " ? DS.fg : markColor(r.mark))
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 6).padding(.vertical, 1)
            .background(bgColor(r.mark))
        }
    }

    private func cell(_ text: String, mark: String, no: Int?, color: Color, bg: Color) -> some View {
        HStack(alignment: .top, spacing: 5) {
            Text(no.map(String.init) ?? "")
                .font(DS.mono(10))
                .foregroundStyle(DS.dim2)
                .frame(width: 30, alignment: .trailing)
            Text(text)
                .font(DS.mono(12))
                .foregroundStyle(color)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 5).padding(.vertical, 1)
        .background(bg)
    }

    private func markColor(_ m: String) -> Color {
        switch m {
        case "+": return DS.addText
        case "-": return DS.delText
        default: return DS.dim
        }
    }

    private func bgColor(_ m: String) -> Color {
        switch m {
        case "+": return DS.ok.opacity(0.13)
        case "-": return DS.err.opacity(0.13)
        default: return Color.clear
        }
    }

    /// LCS 行级 diff；先剥公共前后缀：整份源文件通常只动几行，
    /// 不剥前缀直接算 O(n×m) 必超限，会退化成「整文件删除 + 整文件新增」
    static func rows(_ a: String, _ b: String) -> [(String, String)] {
        // 空正文是 0 行：split 会得到 [""]，新建/删除文件就会被算出一条幻觉增删
        let xs = a.isEmpty ? [] : a.components(separatedBy: "\n")
        let ys = b.isEmpty ? [] : b.components(separatedBy: "\n")
        var head = 0
        while head < xs.count && head < ys.count && xs[head] == ys[head] { head += 1 }
        var tail = 0
        while tail < xs.count - head && tail < ys.count - head
            && xs[xs.count - 1 - tail] == ys[ys.count - 1 - tail] { tail += 1 }
        var out: [(String, String)] = []
        out.reserveCapacity(xs.count + ys.count)
        for i in 0..<head { out.append((" ", xs[i])) }
        out.append(contentsOf: lcs(Array(xs[head..<(xs.count - tail)]), Array(ys[head..<(ys.count - tail)])))
        for i in (xs.count - tail)..<xs.count { out.append((" ", xs[i])) }
        return out
    }

    /// 中段 LCS；仍超限时整块对照，避免卡 UI
    private static func lcs(_ xs: [String], _ ys: [String]) -> [(String, String)] {
        if xs.isEmpty { return ys.map { ("+", $0) } }
        if ys.isEmpty { return xs.map { ("-", $0) } }
        if xs.count * ys.count > 1_000_000 {
            return [("-", "（改动过大，显示原文）")] + xs.map { ("-", $0) }
                + [("+", "（新内容）")] + ys.map { ("+", $0) }
        }
        // 一维展开：[[Int]] 逐格下标检查太慢，1M 格在主线程也要压到几十毫秒
        let w = ys.count + 1
        var dp = [Int](repeating: 0, count: (xs.count + 1) * w)
        for i in stride(from: xs.count - 1, through: 0, by: -1) {
            let row = i * w
            let next = (i + 1) * w
            for j in stride(from: ys.count - 1, through: 0, by: -1) {
                dp[row + j] = xs[i] == ys[j] ? dp[next + j + 1] + 1 : max(dp[next + j], dp[row + j + 1])
            }
        }
        var out: [(String, String)] = []
        var i = 0, j = 0
        while i < xs.count && j < ys.count {
            if xs[i] == ys[j] { out.append((" ", xs[i])); i += 1; j += 1 }
            else if dp[(i + 1) * w + j] >= dp[i * w + j + 1] { out.append(("-", xs[i])); i += 1 }
            else { out.append(("+", ys[j])); j += 1 }
        }
        while i < xs.count { out.append(("-", xs[i])); i += 1 }
        while j < ys.count { out.append(("+", ys[j])); j += 1 }
        return out
    }

    /// 并排模式：把 -/+ 配对成同一行的左右两格，其余留空
    static func build(_ a: String, _ b: String) -> [DiffLine] {
        let raw = rows(a, b)
        var out: [DiffLine] = []
        var ln = 0, rn = 0
        var idx = 0
        while idx < raw.count {
            let (m, t) = raw[idx]
            if m == " " {
                ln += 1; rn += 1
                out.append(DiffLine(mark: " ", left: t, right: t, leftNo: ln, rightNo: rn))
                idx += 1
                continue
            }
            // 收集连续的删除块与新增块，逐条配对
            var dels: [String] = []
            var adds: [String] = []
            while idx < raw.count && raw[idx].0 == "-" { dels.append(raw[idx].1); idx += 1 }
            while idx < raw.count && raw[idx].0 == "+" { adds.append(raw[idx].1); idx += 1 }
            let n = max(dels.count, adds.count)
            for k in 0..<n {
                let hasL = k < dels.count
                let hasR = k < adds.count
                if hasL { ln += 1 }
                if hasR { rn += 1 }
                out.append(DiffLine(mark: hasL ? (hasR ? "-" : "-") : "+",
                                    left: hasL ? dels[k] : "",
                                    right: hasR ? adds[k] : "",
                                    leftNo: hasL ? ln : nil,
                                    rightNo: hasR ? rn : nil))
            }
        }
        for i in out.indices { out[i].seq = i }
        return out
    }
}
