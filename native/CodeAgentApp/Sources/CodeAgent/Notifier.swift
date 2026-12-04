import Foundation
import UserNotifications

/// 本地通知 + 横幅内动作：待审批直接在通知上点「本次允许 / 本目录允许 / 本会话允许 / 拒绝」，
/// 不用切窗口。Critical Alert 需要 Apple 单独批准的 entitlement，这里用响亮提示音 + 专注模式白名单替代。
final class Notifier: NSObject, UNUserNotificationCenterDelegate, @unchecked Sendable {
    static let shared = Notifier()

    static let approvalCategory = "codeagent.approval"
    static let failureCategory = "codeagent.failure"

    /// 通知动作回调，由 AppState 注入：收到后调 Backend.decide。
    var onApprovalAction: ((String, String, String, String) -> Void)?
    /// 点通知正文（不是动作按钮）时回到对应会话。
    var onOpenSession: ((String) -> Void)?

    private(set) var authorized = false

    private override init() { super.init() }

    /// SSE 字段解析：按规范剥掉冒号后的一个空格。
    static func trimField(_ line: String, prefix: String) -> String {
        var s = String(line.dropFirst(prefix.count))
        if s.hasPrefix(" ") { s.removeFirst() }
        return s
    }

    @discardableResult
    func setup() async -> Bool {
        // 裸可执行文件没有 bundle id，UNUserNotificationCenter 会直接抛异常
        guard Bundle.main.bundleIdentifier != nil else {
            NSLog("CodeAgent: 未以 .app 形式运行，通知不可用（用 build.sh 打包后重试）")
            return false
        }
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.setNotificationCategories([
            UNNotificationCategory(
                identifier: Notifier.approvalCategory,
                actions: [
                    UNNotificationAction(identifier: "allow_once", title: "本次允许", options: []),
                    UNNotificationAction(identifier: "allow_dir", title: "本目录允许", options: []),
                    UNNotificationAction(identifier: "allow_session", title: "本会话允许", options: []),
                    UNNotificationAction(identifier: "deny", title: "拒绝", options: [.destructive]),
                ],
                intentIdentifiers: [],
                options: [.customDismissAction]),
            UNNotificationCategory(
                identifier: Notifier.failureCategory,
                actions: [UNNotificationAction(identifier: "open", title: "打开会话", options: [.foreground])],
                intentIdentifiers: [],
                options: []),
        ])
        do {
            authorized = try await center.requestAuthorization(options: [.alert, .sound, .badge])
        } catch {
            authorized = false
            NSLog("CodeAgent: 通知授权失败 \(error.localizedDescription)")
        }
        return authorized
    }

    func approval(sessionID: String, requestID: String, title: String, body: String) {
        guard authorized else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.categoryIdentifier = Notifier.approvalCategory
        content.sound = .default
        content.interruptionLevel = .timeSensitive
        content.userInfo = ["session_id": sessionID, "request_id": requestID]
        let req = UNNotificationRequest(identifier: approvalID(sessionID, requestID), content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func failure(sessionID: String, title: String, body: String) {
        guard authorized else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.categoryIdentifier = Notifier.failureCategory
        content.sound = .defaultCritical
        content.interruptionLevel = .timeSensitive
        content.userInfo = ["session_id": sessionID]
        let req = UNNotificationRequest(identifier: "failure-\(sessionID)-\(UUID().uuidString)",
                                        content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    func info(title: String, body: String) {
        guard authorized else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        UNUserNotificationCenter.current()
            .add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }

    /// 审批已处理（窗口内点的、或超时被拒）就把横幅撤掉，避免陈旧提醒堆着。
    func clearApproval(sessionID: String, requestID: String) {
        // 没授权就从来没发过横幅；而且裸可执行文件里 current() 会直接抛异常
        guard authorized else { return }
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [approvalID(sessionID, requestID)])
    }

    private func approvalID(_ sessionID: String, _ requestID: String) -> String {
        "approval-\(sessionID)-\(requestID)"
    }

    // MARK: - UNUserNotificationCenterDelegate

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let info = response.notification.request.content.userInfo
        let sessionID = info["session_id"] as? String ?? ""
        let requestID = info["request_id"] as? String ?? ""
        let ident = response.actionIdentifier
        switch ident {
        case "allow_once": onApprovalAction?(sessionID, requestID, "allow", "once")
        case "allow_dir": onApprovalAction?(sessionID, requestID, "allow", "session_dir")
        case "allow_session": onApprovalAction?(sessionID, requestID, "allow", "session")
        case "deny": onApprovalAction?(sessionID, requestID, "deny", "once")
        default:
            if !sessionID.isEmpty { onOpenSession?(sessionID) }
        }
        DispatchQueue.main.async { completionHandler() }
    }
}
