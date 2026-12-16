import SwiftUI
import AppKit
import UniformTypeIdentifiers

/// 提问卡（AskUserQuestion）：对话内选择卡，不占审批托盘。
/// 单题单选点选即提交；多题或多选点「提交」；作答结果原地回显。
struct AskCardView: View {
    let state: AppState
    let item: TimelineItem

    private var qid: String { item.payload["request_id"].text }
    private var questions: [AskQuestion] { item.askQuestions }
    private var answers: [AskAnswerLine] { item.askAnswerLines }
    private var status: String { item.askStatus }
    private var pending: Bool { state.isAskPending(qid) && !state.isAskSubmitted(qid) }
    private var submitting: Bool { state.isAskSubmitting(qid) }
    private var singleChoice: Bool { questions.count == 1 && !(questions.first?.multi ?? false) }

    private var statusLabel: String {
        if submitting { return "提交中…" }
        if state.isAskSubmitted(qid) { return "已提交" }
        if !status.isEmpty {
            return ["answered": "已作答", "timeout": "超时·按首选项继续", "interrupted": "已中断",
                    "error": "提问失败"][status] ?? status
        }
        return pending ? "\(questions.count) 个问题" : "已结束"
    }

    private var statusColor: Color {
        if status == "answered" { return DS.ok }
        if ["timeout", "interrupted", "error"].contains(status) { return DS.warn }
        return pending ? DS.accent : DS.dim2
    }

    private var noteText: String {
        if submitting { return "已提交，等待 Agent 继续…" }
        if state.isAskSubmitted(qid) { return "已提交，等待 Agent 继续…" }
        if !status.isEmpty { return item.askNote }
        if !pending { return "该提问已结束" }
        let missing = state.askMissing(qid, payload: item.payload)
        if !missing.isEmpty { return "请作答第 " + missing.map(String.init).joined(separator: "、") + " 题" }
        return singleChoice ? "选中即提交，也可以填「其他」" : "答案会直接回传给 Agent 继续执行"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "hand.raised.fill")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(statusColor)
                    .frame(width: 20, height: 20)
                    .background(statusColor.opacity(0.10), in: RoundedRectangle(cornerRadius: DS.rSM))
                    .overlay(RoundedRectangle(cornerRadius: DS.rSM)
                        .stroke(statusColor.opacity(0.42), lineWidth: 1))
                Text("需要你拍板")
                    .font(DS.mono(12, .semibold)).foregroundStyle(DS.fg)
                Spacer(minLength: 6)
                Badge(text: statusLabel, color: statusColor)
            }
            ForEach(Array(questions.enumerated()), id: \.offset) { qi, q in
                questionBlock(qi, q)
            }
            if !answers.isEmpty {
                resultBlock
            } else if !status.isEmpty && !pending {
                Text(statusLabel + (item.askNote.isEmpty ? "" : "：" + item.askNote))
                    .font(DS.mono(10.5)).foregroundStyle(DS.dim)
                    .fixedSize(horizontal: false, vertical: true)
            }
            foot
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel, in: RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(pending ? DS.accent.opacity(0.55) : DS.line, lineWidth: 1))
        .padding(.vertical, 3)
    }

    private func questionBlock(_ qi: Int, _ q: AskQuestion) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top, spacing: 6) {
                Text("\(qi + 1)")
                    .font(DS.mono(10, .bold)).foregroundStyle(DS.accent2)
                    .frame(width: 16, height: 16)
                    .background(DS.accent2.opacity(0.12), in: Circle())
                Text(q.question)
                    .font(.system(size: 12.5, weight: .medium)).foregroundStyle(DS.fg)
                    .fixedSize(horizontal: false, vertical: true)
                if q.multi {
                    Text("可多选").font(DS.mono(9)).foregroundStyle(DS.dim2)
                        .padding(.horizontal, 5).padding(.vertical, 1)
                        .overlay(Capsule().stroke(DS.line, lineWidth: 1))
                }
            }
            ForEach(Array(q.options.enumerated()), id: \.offset) { oi, opt in
                optionButton(qi, q, oi, opt)
            }
            TextField("其他（可选，填了就按自定义答案提交）",
                      text: Binding(
                        get: { state.askOtherText(qid, qi) },
                        set: { state.askSetOther(qid, index: qi, text: $0, count: questions.count) }
                      ))
                .textFieldStyle(.plain)
                .font(.system(size: 11.5))
                .padding(.horizontal, 9).padding(.vertical, 6)
                .background(DS.panel2, in: RoundedRectangle(cornerRadius: 6))
                .overlay(RoundedRectangle(cornerRadius: 6).stroke(DS.line, lineWidth: 1))
                .disabled(!pending)
                .onSubmit { Task { await state.askSubmit(qid, payload: item.payload) } }
        }
    }

    private func optionButton(_ qi: Int, _ q: AskQuestion, _ oi: Int, _ opt: AskOption) -> some View {
        let picked = state.askPicked(qid, qi, opt.label)
        return Button {
            guard pending else { return }
            state.askToggle(qid, index: qi, label: opt.label, multi: q.multi, count: questions.count)
            if singleChoice {
                Task { await state.askSubmit(qid, payload: item.payload) }
            }
        } label: {
            HStack(alignment: .top, spacing: 8) {
                Image(systemName: picked ? "largecircle.fill.circle" : (q.multi ? "square" : "circle"))
                    .font(.system(size: 11))
                    .foregroundStyle(picked ? DS.accent : DS.dim2)
                    .padding(.top, 1)
                VStack(alignment: .leading, spacing: 2) {
                    Text(opt.label)
                        .font(.system(size: 12, weight: picked ? .semibold : .regular))
                        .foregroundStyle(DS.fg)
                    if !opt.description.isEmpty {
                        Text(opt.description)
                            .font(DS.mono(10.5)).foregroundStyle(DS.dim)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 10).padding(.vertical, 7)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(picked ? DS.accent.opacity(0.12) : DS.panel2,
                        in: RoundedRectangle(cornerRadius: 7, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 7, style: .continuous)
                .stroke(picked ? DS.accent.opacity(0.55) : DS.line, lineWidth: 1))
            .contentShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(!pending)
        .opacity(pending ? 1 : 0.75)
    }

    private var resultBlock: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(statusLabel).font(.system(size: 10, weight: .bold)).foregroundStyle(statusColor)
            ForEach(Array(answers.enumerated()), id: \.offset) { _, a in
                HStack(alignment: .top, spacing: 6) {
                    Text(a.question).font(DS.mono(10.5)).foregroundStyle(DS.dim)
                        .fixedSize(horizontal: false, vertical: true)
                    Text("→").font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                    Text(a.text).font(DS.mono(11, .semibold)).foregroundStyle(DS.fg)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(9)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(DS.panel2, in: RoundedRectangle(cornerRadius: 7))
    }

    private var foot: some View {
        HStack(spacing: 10) {
            if pending {
                Button(submitting ? "提交中…" : "提交选择") {
                    Task { await state.askSubmit(qid, payload: item.payload) }
                }
                .buttonStyle(.webOK)
                .controlSize(.small)
                .disabled(submitting || state.askAnswers(qid, payload: item.payload) == nil)
            }
            Text(noteText)
                .font(DS.mono(10.5)).foregroundStyle(DS.dim2)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }
}

/// 附图放大面板：应用内查看，不跳系统浏览器；× / Esc 关闭
struct ImageViewerSheet: View {
    let state: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Text(state.ui.viewerName.isEmpty ? "附图" : state.ui.viewerName)
                    .font(DS.mono(11, .semibold))
                    .foregroundStyle(DS.dim)
                    .lineLimit(1)
                Spacer(minLength: 8)
                Button { state.ui.viewerOpen = false } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.system(size: 17))
                        .foregroundStyle(DS.dim)
                }
                .buttonStyle(.plain)
                .keyboardShortcut(.cancelAction)
                .help("关闭（Esc）")
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            ZStack {
                Color.black
                content
            }
            .frame(minWidth: 480, minHeight: 320)
        }
        .frame(minWidth: 560, idealWidth: 960, minHeight: 400, idealHeight: 680)
        .background(DS.bg)
    }

    @ViewBuilder
    private var content: some View {
        if state.ui.viewerPath.hasPrefix("data:") {
            if let img = decodePayload {
                Image(nsImage: img).resizable().scaledToFit()
            } else {
                Text("图片解不开").font(.system(size: 12)).foregroundStyle(DS.dim)
            }
        } else if let url = URL(string: state.ui.viewerPath, relativeTo: state.backend.base) {
            AsyncImage(url: url) { phase in
                if let image = phase.image {
                    image.resizable().scaledToFit()
                } else if phase.error != nil {
                    Text("原图加载失败").font(.system(size: 12)).foregroundStyle(DS.dim)
                } else {
                    ProgressView().controlSize(.regular)
                }
            }
        } else {
            Text("图片地址无效").font(.system(size: 12)).foregroundStyle(DS.dim)
        }
    }

    private var decodePayload: NSImage? {
        let raw = state.ui.viewerPath
        guard let comma = raw.firstIndex(of: ","),
              let data = Data(base64Encoded: String(raw[raw.index(after: comma)...]),
                              options: .ignoreUnknownCharacters) else { return nil }
        return NSImage(data: data)
    }
}
