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
        let text = raw.count > maxChars ? String(raw.prefix(maxChars)) + "\n…（过长，仅着色前 20 万字符）" : raw
        var out = AttributedString(text)
        out.foregroundColor = DS.text
        let ns = text as NSString

        func apply(_ pattern: String, _ color: Color, _ options: NSRegularExpression.Options = []) {
            guard let re = try? NSRegularExpression(pattern: pattern, options: options) else { return }
            let range = NSRange(location: 0, length: ns.length)
            for m in re.matches(in: text, options: [], range: range) {
                guard let r = Range(m.range, in: text), let ar = Range(r, in: out) else { continue }
                out[ar].foregroundColor = color
            }
        }

        // 注释
        apply("#[^\\n]*", DS.faint)
        apply("//[^\\n]*", DS.faint)
        apply("/\\*[\\s\\S]*?\\*/", DS.faint)
        apply("\"\"\"[\\s\\S]*?\"\"\"", Color.orange.opacity(0.9))
        // 字符串
        apply("\"(?:[^\"\\\\\\n]|\\\\.)*\"", Color.orange.opacity(0.95))
        apply("'(?:[^'\\\\\\n]|\\\\.)*'", Color.orange.opacity(0.95))
        // 数字
        apply("\\b\\d+(?:\\.\\d+)?\\b", Color(nsColor: .systemTeal))
        // 关键字
        let kws = keywordsFor(path)
        if !kws.isEmpty {
            apply("\\b(" + kws.joined(separator: "|") + ")\\b", Color.accentColor)
        }
        // Markdown 标题
        if (path as NSString).pathExtension.lowercased() == "md" {
            apply("(?m)^#{1,6}[^\\n]*", Color.accentColor)
        }
        return out
    }
}

struct CodeText: View {
    let text: String
    let path: String
    var numbered: Bool = true

    var body: some View {
        ScrollView([.horizontal, .vertical]) {
            HStack(alignment: .top, spacing: 0) {
                if numbered {
                    VStack(alignment: .trailing, spacing: 0) {
                        ForEach(1...max(1, lineCount), id: \.self) { n in
                            Text("\(n)")
                                .font(.system(size: 11, design: .monospaced))
                                .foregroundStyle(DS.faint)
                                .frame(height: 15)
                        }
                    }
                    .padding(.horizontal, 8).padding(.top, 10)
                    .background(DS.line.opacity(0.12))
                }
                Text(Highlight.attributed(text, path: path))
                    .font(.system(size: 11.5, design: .monospaced))
                    .lineSpacing(3)
                    .textSelection(.enabled)
                    .padding(.horizontal, 10).padding(.vertical, 10)
            }
        }
        .background(DS.surface)
    }

    private var lineCount: Int {
        min(text.split(separator: "\n", omittingEmptySubsequences: false).count, 20_000)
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
        v.backgroundColor = NSColor(DS.sunken)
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

    private var ext: String { (path as NSString).pathExtension.lowercased() }

    var body: some View {
        Group {
            if data == nil {
                placeholder("doc.questionmark", "选左侧文件查看内容", DS.faint)
            } else if ["png", "jpg", "jpeg", "gif", "heic", "webp", "tiff", "bmp"].contains(ext),
                      let img = NSImage(data: data!) {
                ScrollView([.horizontal, .vertical]) {
                    Image(nsImage: img).resizable().aspectRatio(contentMode: .fit)
                        .padding(DS.gapM)
                }
                .background(DS.sunken.opacity(0.4))
            } else if ext == "pdf" {
                PDFKitView(data: data!)
            } else if ext == "md" || ext == "markdown" {
                markdown
            } else {
                CodeText(text: decoded, path: path)
            }
        }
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
                Text(markdownText)
                    .font(.system(.body))
                    .foregroundStyle(DS.text)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(DS.gapL)
        }
        .background(DS.surface)
    }

    private var markdownText: AttributedString {
        let opts = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        return (try? AttributedString(markdown: decoded, options: opts)) ?? AttributedString(decoded)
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

// MARK: - Diff 视图（行内 / 并排）

enum DiffMode: String, CaseIterable, Identifiable {
    case unified = "行内"
    case split = "并排"
    var id: String { rawValue }
}

struct DiffLine: Identifiable {
    let id = UUID()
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
    var maxHeight: CGFloat = 420

    var body: some View {
        let rows = Self.build(before, after)
        VStack(alignment: .leading, spacing: 0) {
            header(rows)
            ScrollView([.horizontal, .vertical]) {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(rows) { r in row(r) }
                }
                .padding(.vertical, 4)
            }
            .frame(maxHeight: maxHeight)
        }
        .background(DS.surface, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).stroke(DS.line, lineWidth: 1))
    }

    private func header(_ rows: [DiffLine]) -> some View {
        let add = rows.filter { $0.mark == "+" }.count
        let del = rows.filter { $0.mark == "-" }.count
        return HStack(spacing: DS.gapS) {
            Image(systemName: "plusminus.circle").font(.system(size: 11)).foregroundStyle(DS.sub)
            Text("+\(add)  −\(del)").font(.system(size: 11, design: .monospaced).weight(.medium))
                .foregroundStyle(DS.sub)
            Text(mode == .split ? "并排对比" : "行内对比").font(.system(size: 10)).foregroundStyle(DS.faint)
            Spacer()
        }
        .padding(.horizontal, 9).padding(.vertical, 5)
        .background(DS.line.opacity(0.16))
    }

    @ViewBuilder
    private func row(_ r: DiffLine) -> some View {
        if mode == .split {
            HStack(alignment: .top, spacing: 0) {
                cell(r.left, mark: r.mark == "+" ? " " : r.mark, no: r.leftNo,
                     color: r.mark == "-" ? .red : DS.sub,
                     bg: r.mark == "-" ? Color.red.opacity(0.09) : Color.clear)
                Rectangle().fill(DS.line).frame(width: 1)
                cell(r.right, mark: r.mark == "-" ? " " : r.mark, no: r.rightNo,
                     color: r.mark == "+" ? .green : DS.sub,
                     bg: r.mark == "+" ? Color.green.opacity(0.09) : Color.clear)
            }
        } else {
            HStack(alignment: .top, spacing: 6) {
                Text(r.mark == " " ? "" : r.mark)
                    .font(.system(size: 11, design: .monospaced).weight(.bold))
                    .foregroundStyle(markColor(r.mark))
                    .frame(width: 12, alignment: .trailing)
                Text(r.left.isEmpty ? r.right : r.left)
                    .font(.system(size: 11.5, design: .monospaced))
                    .foregroundStyle(r.mark == " " ? DS.sub : markColor(r.mark))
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
                .font(.system(size: 10, design: .monospaced))
                .foregroundStyle(DS.faint)
                .frame(width: 30, alignment: .trailing)
            Text(text)
                .font(.system(size: 11.5, design: .monospaced))
                .foregroundStyle(color)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 5).padding(.vertical, 1)
        .background(bg)
    }

    private func markColor(_ m: String) -> Color {
        switch m {
        case "+": return .green
        case "-": return .red
        default: return DS.sub
        }
    }

    private func bgColor(_ m: String) -> Color {
        switch m {
        case "+": return Color.green.opacity(0.09)
        case "-": return Color.red.opacity(0.09)
        default: return Color.clear
        }
    }

    /// LCS 行级 diff；超大输入退化为整块对照，避免卡 UI
    static func rows(_ a: String, _ b: String) -> [(String, String)] {
        let xs = a.components(separatedBy: "\n")
        let ys = b.components(separatedBy: "\n")
        if xs.count * ys.count > 250_000 {
            return [("-", "（改动过大，显示原文）")] + xs.map { ("-", $0) }
                + [("+", "（新内容）")] + ys.map { ("+", $0) }
        }
        var dp = [[Int]](repeating: [Int](repeating: 0, count: ys.count + 1), count: xs.count + 1)
        if !xs.isEmpty && !ys.isEmpty {
            for i in stride(from: xs.count - 1, through: 0, by: -1) {
                for j in stride(from: ys.count - 1, through: 0, by: -1) {
                    dp[i][j] = xs[i] == ys[j] ? dp[i + 1][j + 1] + 1 : max(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        var out: [(String, String)] = []
        var i = 0, j = 0
        while i < xs.count && j < ys.count {
            if xs[i] == ys[j] { out.append((" ", xs[i])); i += 1; j += 1 }
            else if dp[i + 1][j] >= dp[i][j + 1] { out.append(("-", xs[i])); i += 1 }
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
        return out
    }
}
