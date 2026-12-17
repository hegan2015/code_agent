import Foundation
import SwiftUI
import AppKit

// MARK: - 全局状态

/// 纯 UI 局部状态。因为本机 SDK 没有 SwiftUI 宏插件（@State 展不开），
/// 视图里的临时状态统一挂到这里，通过手写 Binding 读写。
struct UIState {
    var sidebarFilter = ""
    var sidebarCollapsed = false
    // 会话栏宽度与分隔条拖拽态（自绘分隔条，340–520）
    var sidebarWidth: CGFloat = 400
    var splitterHover = false
    var splitterDragStart: CGFloat?
    var onlyImportant = false
    var tab = 0
    var expanded = Set<UUID>()
    /// v2 对话块展开态（thinking 正文 / 工具详情）与「本轮详情」折叠态，按稳定块 id 记录
    var blockOpen = Set<String>()
    var blockTurnDetailsOpen = Set<String>()
    // 事件流「执行完成」卡 / 「轮次 N 文件变更」步卡的折叠覆盖（默认：运行中展开、结束后收起）
    var turnOverride: [UUID: Bool] = [:]
    var stepOverride: [UUID: Bool] = [:]
    // 复制按钮 1.2 秒「已复制」态
    var copiedPills = Set<Int>()
    var showNew = false
    var showSettings = false
    var settingsTab = 0
    var newWorkspace = ""
    var newMode = "ASK"
    var newModel = "auto"
    var newIsolated = false
    var filePath = ""
    var fileContent = ""
    var denyTarget: String?
    var denyReason = ""
    // 审批托盘内容高度：超过上限时托盘自己滚动，保证允许/拒绝按钮和输入区都在窗口内
    var approvalTrayH: CGFloat = 0
    var baseURLDraft = ""
    var tokenDraft = ""
    var keychainAccounts: [String] = []
    var diffMode: DiffMode = .unified
    var previewPath = ""
    var previewNote = ""
    var mdRender = true
    var diffScopeAll = true
    var treeCollapsed = false
    // 目录树定位：treeScrollTick 递增触发滚动，treeScrollPath 是要滚动到并高亮的行
    var treeScrollPath = ""
    var treeScrollTick = 0
    // 每次成功打开预览 +1，目录树据此跟到该文件（自检样本直接赋值 previewPath 不触发）
    var previewOpenSeq = 0
    var pendingImages: [PendingImage] = []
    // 附图放大面板：path 可为附件 URL 或旧轨迹的 dataURL；端内查看，不跳系统浏览器
    var viewerPath = ""
    var viewerName = ""
    var viewerOpen = false
    var planText = ""
    var fileQuery = ""
    var fileResults: [J] = []
    var previewData: Data?
    var changes: [J] = []
    var changesMeta: J?
    var changesLoading = false
    var changePath: String?
    var changeBefore: String?
    var changeAfter: String?
    var cpDiffPath: String?
    var cpDiffBefore: String?
    var cpDiffAfter: String?
    var shots: [J] = []
    var shotName: String?
    var shotImage: NSImage?
    // 改动范围：-1=本轮（工作区 vs HEAD），>=0 指向 turnHistory 下标
    var chgScope = -1
    /// 每次从外部指定要看的文件都递增：同一路径重复点击也要重新滚动定位
    var chgScrollTick = 0
    // 本轮概览浮层开关；allDetail 全局覆盖步骤卡展开态（展开/收起全部明细）
    var turnSummaryOpen = false
    var allDetail: Bool?
    /// 概览浮层实测高度（向上弹出时偏移用）
    var turnSummaryPopH: CGFloat = 0
    var trayScopes: [String: String] = [:]
    // 提问卡草稿：request_id → 每题已选标签 / 其他自由文本
    var askPicks: [String: [Set<String>]] = [:]
    var askOther: [String: [String]] = [:]
    var editingQueueID: String?
    var queueDraft = ""
    // composer 勾选（与 Web 同款「隔离/插话」）：插话→priority=HIGH；隔离→新会话用 worktree
    var steer = false
    var iso = false
    // 斜杠命令补全：选中项与 Esc 关闭标记（输入变化时复位）
    var sugIdx = 0
    var sugDismissed = false
    // 事件流贴底跟随：上翻解除，发送/切换会话重新吸底（由 NSScrollView 真实滚动驱动）
    var tlFollow = true
    // v2 时间线窗口化：只渲染最后 N 个主块，顶部「加载更早」按批放大
    var tlWindowLimit = 160
    // 手动重绘代次：递增即整段重建时间线（空白时兜底恢复）
    var repaintEpoch = 0
    var monitorTasks: [J] = []
    var monitorTeams: [J] = []
    var monitorNote = ""
    // 设置管理
    var mgModels: [J] = []
    var mgKeyDir = ""
    var mgMCP: [J] = []
    var mgMCPMeta = ""
    var mgSkills: [J] = []
    var mgResident = ""
    var modelFormOpen = false
    var modelEditing: String?
    var mDraftName = ""
    var mDraftURL = ""
    var mDraftWin = ""
    var mDraftEnv = ""
    var mDraftVis = false
    var mcpFormOpen = false
    var mcpEditing: String?
    var pDraftName = ""
    var pDraftCmd = ""
    var pDraftArgs = ""
    var pDraftURL = ""
    var pDraftEnv = ""
    var pDraftDis = false
    // 诊断面板（用量 / 索引 / 百科 / LSP / auto 路由）
    var diagUsage = J(nil)
    var diagIndex = J(nil)
    var diagWiki = J(nil)
    var diagLsp = J(nil)
    var diagAuto = J(nil)
    var diagNote = ""
    var diagLoading = false
    var diagRebuilding = false
    // embedding 配置草稿（设置 → 管理）
    var embModel = ""
    var embBaseURL = ""
    var embKeyEnv = ""
    var embBatchSize = ""
    // 会话行实测高度：拖拽排序判定落在上半还是下半（对应 Web drop 的 after 判定）
    var sessionRowH: [String: CGFloat] = [:]
    // 压缩设置（全局 merged.compact）
    var compactEnabled = true
    var compactAdaptive = true
    var compactEvict = ""
    var compactSummary = ""
    // 记忆治理（设置 → 记忆）
    var memEntries: [J] = []
    var memMeta = ""
    var memScope = ""
    var memQuery = ""
    var memLoading = false
    var memFormOpen = false
    var memEditingName: String?
    var memEditingScope = ""
    var memDraftScope = "project"
    var memDraftTitle = ""
    var memDraftType = ""
    var memDraftBody = ""
    // 诊断运行指标（/api/metrics）
    var diagMetrics = J(nil)
}
