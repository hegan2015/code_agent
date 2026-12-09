import SwiftUI

/// 结果汇总里的台账卡片：统计条 + 未完成/已放弃逐条清单（对应 B/S .ledger-summary）
struct LedgerSummaryView: View {
    let ledger: ResultSummaryShape.Ledger

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 6) {
                chip(ledger.total, "任务", color: DS.fg, border: DS.line)
                chip(ledger.completed, "完成", color: DS.ok, border: DS.ok.opacity(0.42))
                chip(ledger.open.count, "未完成", color: DS.warn, border: DS.warn.opacity(0.42))
                if !ledger.dropped.isEmpty {
                    chip(ledger.dropped.count, "放弃", color: DS.dim, border: DS.line2)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
            .background(DS.panel2.opacity(0.32))
            .overlay(alignment: .bottom) { Rectangle().fill(DS.line).frame(height: 1) }

            if !ledger.open.isEmpty {
                group("未完成", ledger.open, open: true, topBorder: false)
            }
            if !ledger.dropped.isEmpty {
                group("已放弃", ledger.dropped, open: false, topBorder: !ledger.open.isEmpty)
            }
            if ledger.open.isEmpty && ledger.dropped.isEmpty {
                Text("全部任务已完成")
                    .font(.system(size: 12)).foregroundStyle(DS.ok)
                    .padding(.horizontal, 10).padding(.vertical, 9)
            }
        }
        .background(DS.bg2.opacity(0.62))
        .clipShape(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: DS.rMD, style: .continuous)
            .stroke(DS.line, lineWidth: 1))
        .textSelection(.enabled)
    }

    private func chip(_ n: Int, _ label: String, color: Color, border: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 4) {
            Text("\(n)").font(DS.mono(12, .semibold)).foregroundStyle(color)
            Text(label).font(.system(size: 11)).foregroundStyle(DS.dim)
        }
        .padding(.horizontal, 8).padding(.vertical, 3)
        .background(DS.panel, in: Capsule())
        .overlay(Capsule().stroke(border, lineWidth: 1))
    }

    private func group(_ title: String, _ items: [ResultSummaryShape.Item],
                       open: Bool, topBorder: Bool) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 6) {
                Text(title)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(open ? DS.warn : DS.dim)
                Text("\(items.count)")
                    .font(DS.mono(10)).foregroundStyle(DS.dim)
                    .padding(.horizontal, 6).padding(.vertical, 1)
                    .background(DS.panel3, in: Capsule())
                Spacer(minLength: 0)
            }
            .padding(.top, 8).padding(.bottom, 4)
            ForEach(Array(items.enumerated()), id: \.offset) { i, item in
                if i > 0 {
                    Rectangle().fill(DS.line.opacity(0.6)).frame(height: 1)
                }
                itemRow(item, open: open)
            }
        }
        .padding(.horizontal, 10)
        .padding(.bottom, 8)
        .overlay(alignment: .top) {
            if topBorder {
                Rectangle().fill(DS.line.opacity(0.7)).frame(height: 1)
            }
        }
    }

    private func itemRow(_ item: ResultSummaryShape.Item, open: Bool) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack(alignment: .top, spacing: 8) {
                Circle()
                    .fill(dotColor(item.status))
                    .frame(width: 6, height: 6)
                    .padding(.top, 5)
                Text(MD.inline(item.text.isEmpty ? "（无描述）" : item.text))
                    .font(DS.mono(12))
                    .foregroundStyle(open ? DS.fg : DS.dim)
                    .lineSpacing(2)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if !item.id.isEmpty {
                    Text(item.id)
                        .font(DS.mono(10)).foregroundStyle(DS.dim2)
                        .padding(.horizontal, 5).padding(.vertical, 1)
                        .background(DS.panel, in: RoundedRectangle(cornerRadius: 4))
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(DS.line, lineWidth: 1))
                }
            }
            if !item.note.isEmpty {
                Text(item.note)
                    .font(.system(size: 11))
                    .foregroundStyle(DS.dim2)
                    .lineSpacing(2)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.leading, 14)
            }
        }
        .padding(.vertical, 5)
    }

    private func dotColor(_ status: String) -> Color {
        switch status {
        case "in_progress": return DS.accent
        case "dropped": return DS.dim
        default: return DS.dim2
        }
    }
}
