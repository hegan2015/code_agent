import Foundation
import SwiftUI
import AppKit

// MARK: - 视图模型

struct SessionInfo: Identifiable, Equatable {
    let id: String
    var title: String
    var state: String
    var mode: String
    var model: String
    var workspace: String
    var rounds: Int
    var cost: Double
    var currency: String
    var pending: Int
    var queued: Int
    var isolated: Bool
    var pinned: Bool
    var unread: Bool
    var group: String
    var createdAt: Int64
    /// 最近活动时间（毫秒）：运行中取轨迹 mtime，历史取 modified；旧服务端未下发时退回 createdAt
    var updatedAt: Int64
    /// 侧栏手动排序（meta.order）；nil 表示未排序
    var order: Double? = nil
    /// 派生的 Side task 关联（meta.side_of / side_of_title）
    var sideOf: String = ""
    var sideOfTitle: String = ""

    static func == (lhs: SessionInfo, rhs: SessionInfo) -> Bool {
        lhs.id == rhs.id && lhs.state == rhs.state && lhs.rounds == rhs.rounds
            && lhs.pending == rhs.pending && lhs.queued == rhs.queued && lhs.title == rhs.title
            && lhs.mode == rhs.mode && lhs.model == rhs.model && lhs.cost == rhs.cost
            && lhs.pinned == rhs.pinned && lhs.unread == rhs.unread && lhs.group == rhs.group
            && lhs.workspace == rhs.workspace && lhs.currency == rhs.currency
            && lhs.isolated == rhs.isolated && lhs.createdAt == rhs.createdAt
            && lhs.updatedAt == rhs.updatedAt && lhs.order == rhs.order
            && lhs.sideOf == rhs.sideOf && lhs.sideOfTitle == rhs.sideOfTitle
    }

    /// 已暂停会话按最近活动日期分桶（与 Web 端 dateBucket 同口径，用本地时区零点）
    var dateBucket: String {
        let t = Double(updatedAt)
        guard t > 0 else { return "更早" }
        let startToday = Calendar.current.startOfDay(for: Date()).timeIntervalSince1970 * 1000
        let day = 86_400_000.0
        if t >= startToday { return "今天" }
        if t >= startToday - day { return "昨天" }
        if t >= startToday - 6 * day { return "近 7 天" }
        return "更早"
    }
}

struct TurnStep: Identifiable, Equatable {
    let id = UUID()
    var status: String
    var text: String
    /// 台账条目最后被更新的轮次：「本轮概览」按 turn_start_round 用它过滤跨轮台账
    var updatedRound: Int = 0
    /// 台账条目创建轮次：历史 pending 条目被「顺手改备注」不算本轮，只有本轮新建才认
    var createdRound: Int = 0
}

struct TurnFile: Identifiable, Equatable {
    let id = UUID()
    var path: String
    var add: Int
    var del: Int
    var before: String?
    var after: String?
    /// 后端 change.kind（created/modified）：没有 before 快照时也能区分新增与修改
    var kind: String = ""

    /// 行数是否可由正文现算：没有 before/after 的还原清单不显示 ±（比 0 行更诚实）
    var hasStat: Bool { before != nil && after != nil }

    var created: Bool {
        if !kind.isEmpty { return kind == "created" }
        return (before ?? "").isEmpty
    }
}

/// 一轮结束时的变更快照：改动面板按轮次切换 diff 范围（对应 B/S 端 turnChanges）
struct TurnChangeSet: Identifiable {
    let id = UUID()
    var time: String
    var rounds: Int
    var endRound: Int = 0   // 本轮结束时的会话绝对轮次（checkpoint 按绝对轮次索引）
    var files: [TurnFile]
}

struct Approval: Identifiable, Equatable {
    let id: String           // request_id
    var tool: String
    var args: [String: String]
    var reason: String
    var detail: String
    var scope: String
    var status: String
    var expiresAt: Int64

    var command: String { args["command"] ?? "" }
}

/// 提问卡（AskUserQuestion）的单题与选项：由 question_ask 载荷渲染
struct AskQuestion: Equatable {
    var question: String
    var header: String
    var multi: Bool
    var options: [AskOption]
}

struct AskOption: Equatable {
    var label: String
    var description: String
}

/// question_result 回显的一行：题面 → 已选标签 + 自定义答案
struct AskAnswerLine: Equatable {
    var question: String
    var selected: [String]
    var other: String

    var text: String {
        var parts = selected
        if !other.isEmpty { parts.append("其他：" + other) }
        return parts.isEmpty ? "（未选择）" : parts.joined(separator: "、")
    }
}

struct ModelInfo: Identifiable, Equatable {
    let id: String
    var contextWindow: Int
    var vision: Bool
    var keyConfigured: Bool
}

/// 待发图片附件：UUID 身份保证增删时 SwiftUI 不会按下标取到越界元素
struct PendingImage: Identifiable, Equatable {
    let id = UUID()
    let name: String
    let dataURL: String
}

/// 斜杠命令目录（GET /api/commands?session_id=），用于输入区补全
struct CommandInfo: Identifiable, Equatable {
    var id: String { name }
    var name: String
    var description: String
    var hint: String
    var kind: String
}

struct TimelineItem: Identifiable {
    let id: UUID
    var ts: Date
    var event: String
    var level: Level
    var icon: String
    var title: String
    var detail: String
    var payload: J
    var before: String?
    var after: String?
    var collapsed: Bool
    var resulted: Bool = false
    var subID: String? = nil
    var turnFilesSnap: [TurnFile] = []
    // web 同款事件流行需要的结构化字段
    var toolName: String? = nil
    var toolUseID: String? = nil
    var roundNo: Int = 0
    var okFlag: Bool? = nil
    var durationMs: Int? = nil
    /// 工具结果到达时刻（回放取事件 ts）：步卡时长按首末事件时间还原
    var resultAt: Date? = nil
    var resultText: String? = nil
    var truncatedFlag = false
    var addLines = 0
    var delLines = 0
    // tool_result.change.path（工作区相对路径），变更行按 B/S 显示相对路径
    var changePath: String? = nil
    // 助手/思考正文的不截断副本（detail 会被 clip，卡片要展示全文）
    var fullText: String = ""
    /// 旧轨迹回显：user_message 事件没带 images，图片只存在 message(user) 记录里（dataURL）
    var fallbackImages: [J] = []
    // 思考行结束时刻：算「已思考 · N秒」
    var endedAt: Date? = nil
    // 连续同签名错误合并计数（对应 B/S errAgg ×N）
    var mergeCount: Int = 1
    // 连续 compressed 合并：累计节省与压缩类型集合（对应 B/S compactAgg）
    var aggSaved: Int = 0
    var aggKinds: [String] = []
    /// 提问卡的 question_result 载荷：原地回写到对应 question_ask 行
    var askResult: J? = nil

    enum Level { case info, ok, warn, error, tool, think }
}

extension SessionInfo {
    static func from(_ j: J) -> SessionInfo {
        SessionInfo(
            id: j["session_id"].text,
            title: j["title"].text.isEmpty ? j["session_id"].text : j["title"].text,
            state: j["state"].text,
            mode: j["mode"].text,
            model: j["effective_model"].text.isEmpty ? j["model"].text : j["effective_model"].text,
            workspace: j["workspace"].text,
            rounds: j["rounds"].intOr(),
            cost: j["cost"].doubleOr(j["cost"]["total"].doubleOr()),
            currency: j["cost_currency"].text.isEmpty
                ? (j["cost"]["display_currency"].text.isEmpty ? "CNY" : j["cost"]["display_currency"].text)
                : j["cost_currency"].text,
            pending: pendingCount(j["pending_approvals"]),
            queued: j["queued"].intOr(),
            isolated: j["isolated"].boolOr(),
            pinned: j["meta"]["pinned"].boolOr(),
            unread: j["meta"]["unread"].boolOr(),
            group: j["meta"]["group"].text,
            createdAt: Int64(j["created_at"].doubleOr(0)),
            updatedAt: Int64(j["updated_at"].doubleOr(j["created_at"].doubleOr(0))),
            order: j["meta"]["order"].double,
            sideOf: j["meta"]["side_of"].text,
            sideOfTitle: j["meta"]["side_of_title"].text
        )
    }

    /// /api/sessions 给的是数字（条数），SSE hello/快照给的是 request_id 数组，两种都要认。
    private static func pendingCount(_ v: J) -> Int {
        let ids = v.array
        return ids.isEmpty ? v.intOr() : ids.count
    }
}

extension Approval {
    static func from(_ j: J) -> Approval {
        var args: [String: String] = [:]
        for (k, v) in j["args"].dict {
            args[k] = J(v).string ?? String(describing: v)
        }
        return Approval(
            id: j["request_id"].text,
            tool: j["tool"].text,
            args: args,
            reason: j["reason"].text,
            detail: j["detail"].text,
            scope: j["scope"].text,
            status: j["status"].text,
            expiresAt: Int64(j["expires_at"].doubleOr(0))
        )
    }
}

// MARK: - 全局状态

/// 纯 UI 局部状态。因为本机 SDK 没有 SwiftUI 宏插件（@State 展不开），
/// 视图里的临时状态统一挂到这里，通过手写 Binding 读写。
