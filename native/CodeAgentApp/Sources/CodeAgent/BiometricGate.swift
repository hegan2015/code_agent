import Foundation
import LocalAuthentication

/// Touch ID 门控：AUTO 模式切换、检查点回退这类「一次点错就出事」的操作前先验身份；审批不门控。
/// 没有 Touch ID 的机器（外接键盘的 Mac mini）退化为口令策略，再不行就交给调用方决定。
enum BiometricGate {
    static var biometricsAvailable: Bool {
        let ctx = LAContext()
        var err: NSError?
        return ctx.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &err)
    }

    static var anyAuthAvailable: Bool {
        let ctx = LAContext()
        var err: NSError?
        return ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err)
    }

    /// 返回 true 表示通过。用户取消、无生物识别能力都返回 false，调用方决定是否放行。
    static func request(reason: String) async -> Bool {
        let ctx = LAContext()
        var err: NSError?
        let policy: LAPolicy = ctx.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &err)
            ? .deviceOwnerAuthenticationWithBiometrics
            : .deviceOwnerAuthentication
        guard ctx.canEvaluatePolicy(policy, error: &err) else { return false }
        return await withCheckedContinuation { cont in
            ctx.evaluatePolicy(policy, localizedReason: reason) { ok, _ in
                cont.resume(returning: ok)
            }
        }
    }
}
