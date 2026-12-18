package com.codeagent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** codeagent.* 配置属性绑定：路径、模型、上下文压缩、预算、超时与各类开关。 */
@ConfigurationProperties(prefix = "codeagent")
public class AppProps {

    private String home = System.getProperty("user.home") + "/.codeagent";
    private String workspace = System.getProperty("user.home") + "/codeagent-workspace";
    private String model = "local-stub";
    /** 规划/探索阶段使用的强模型；空串表示按已配 Key 的最高单价模型自动选择。 */
    private String strongModel = "";
    private int maxRounds = 1000;
    private int contextWindow = 128000;
    private int keepRecent = 6;
    private double compactEvictRatio = 0.55;
    private double compactSummaryRatio = 0.85;
    private double compactRejectRatio = 0.95;
    /** 压缩阈值自适应：按会话缓存命中率/窗口压力/累计成本微调 evict/summary 阈值。 */
    private boolean compactAdaptive = true;
    private long approvalTimeoutMs = 300_000;
    /** AskUserQuestion 等待作答时限：超时后按各题首选项作答，把「默认选择」如实带回模型。 */
    private long questionTimeoutMs = 90_000;
    private long bashTimeoutMs = 120_000;
    /** 命令沙箱：off=关闭；auto=有系统沙箱则启用、不可用退回宿主；require=不可用则拒绝执行 Bash。 */
    private String sandboxMode = "auto";
    /** 沙箱内是否允许子进程联网：默认允许（装依赖/拉仓库需要）；false 时隔离网络。 */
    private boolean sandboxAllowNetwork = true;
    /** 额外可写路径（逗号分隔，支持 ~）：默认只放开工作区、临时目录与常见构建缓存（~/.m2 等）。 */
    private String sandboxExtraWritable = "";
    private long backgroundMaxAliveMs = 7_200_000;
    private long activeSoftMs = 1_800_000;
    private long activeHardMs = 3_600_000;
    private long sessionFileMaxBytes = 52_428_800L;
    private int sessionRetentionDays = 30;
    private int sessionRetentionCount = 50;
    private int exportRetentionDays = 7;
    private int exportRetentionCount = 20;
    private int maxWorktrees = 5;
    private int maxSubagents = 5;
    private int maxSubagentDepth = 2;
    private java.math.BigDecimal sessionHardCost = new java.math.BigDecimal("-1");
    private boolean headless = false;
    private String defaultMode = "ASK";
    /** ASK 模式下工作区内 L1 写入（可回滚的文件改动）是否免询问；false 恢复逐条询问。 */
    private boolean autoAllowLocalWrites = true;
    private String pricingFile = "";
    /** 单轮软预算（CNY，0=关闭）：过半提示收敛，到顶按 turnStopTools 决定是否摘工具。 */
    private java.math.BigDecimal turnSoftCost = new java.math.BigDecimal("5.0");
    /** 单轮软预算（轮次，0=关闭）。 */
    private int turnSoftRounds = 50;
    /** 单轮软预算（累计 token，0=关闭）。 */
    private long turnSoftTokens = 2_000_000L;
    /** 单轮软预算到顶时是否摘除写工具转只读汇总；false 只提示不摘。 */
    private boolean turnStopTools = false;
    /** 摘要压缩送入模型的单条正文上限（字符）与输出 token 上限。 */
    private int summaryInputCap = 500;
    private int summaryOutputTokens = 800;
    /** 自动压缩/淘汰批处理间隔轮数：>1 时只在每 N 轮或触发摘要压缩时做淘汰，减少改写前缀打断缓存。 */
    private int evictEveryRounds = 1;
    /** 跨会话模型成本台账开关、窗口天数与样本上限。 */
    private boolean modelLedgerEnabled = true;
    private int modelLedgerWindowDays = 30;
    private int modelLedgerMaxSamples = 50;
    /** 跨会话失败模式记忆开关与窗口天数。 */
    private boolean failureMemoryEnabled = true;
    private int failureMemoryWindowDays = 30;
    /** 长期经验沉淀开关：把本轮验证命令/失败归类写入项目记忆，跨会话继承。 */
    private boolean lessonMemoryEnabled = true;
    /** 用户偏好自动沉淀开关：把用户原话中的稳定偏好写入用户级记忆（type=user，固定召回）。 */
    private boolean preferenceMemoryEnabled = true;
    /** 可选 API 访问令牌：空=关闭鉴权（默认，仅回环监听）；设置后 /api/**（除 /api/health）需 Bearer 或 SSE ?token=。 */
    private String authToken = "";

    public String getHome() {
        return home;
    }

    public void setHome(String home) {
        this.home = home;
    }

    public String getWorkspace() {
        return workspace;
    }

    public void setWorkspace(String workspace) {
        this.workspace = workspace;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getStrongModel() {
        return strongModel;
    }

    public void setStrongModel(String strongModel) {
        this.strongModel = strongModel;
    }

    public int getMaxRounds() {
        return maxRounds;
    }

    public void setMaxRounds(int maxRounds) {
        this.maxRounds = maxRounds;
    }

    public int getContextWindow() {
        return contextWindow;
    }

    public void setContextWindow(int contextWindow) {
        this.contextWindow = contextWindow;
    }

    public int getKeepRecent() {
        return keepRecent;
    }

    public void setKeepRecent(int keepRecent) {
        this.keepRecent = keepRecent;
    }

    public double getCompactEvictRatio() {
        return compactEvictRatio;
    }

    public void setCompactEvictRatio(double v) {
        this.compactEvictRatio = v;
    }

    public double getCompactSummaryRatio() {
        return compactSummaryRatio;
    }

    public void setCompactSummaryRatio(double v) {
        this.compactSummaryRatio = v;
    }

    public double getCompactRejectRatio() {
        return compactRejectRatio;
    }

    public void setCompactRejectRatio(double v) {
        this.compactRejectRatio = v;
    }

    public boolean isCompactAdaptive() {
        return compactAdaptive;
    }

    public void setCompactAdaptive(boolean v) {
        this.compactAdaptive = v;
    }

    public long getApprovalTimeoutMs() {
        return approvalTimeoutMs;
    }

    public void setApprovalTimeoutMs(long v) {
        this.approvalTimeoutMs = v;
    }

    public long getQuestionTimeoutMs() {
        return questionTimeoutMs;
    }

    public void setQuestionTimeoutMs(long v) {
        this.questionTimeoutMs = v;
    }

    public long getBashTimeoutMs() {
        return bashTimeoutMs;
    }

    public void setBashTimeoutMs(long v) {
        this.bashTimeoutMs = v;
    }

    public String getSandboxMode() {
        return sandboxMode;
    }

    public void setSandboxMode(String v) {
        this.sandboxMode = v;
    }

    public boolean isSandboxAllowNetwork() {
        return sandboxAllowNetwork;
    }

    public void setSandboxAllowNetwork(boolean v) {
        this.sandboxAllowNetwork = v;
    }

    public String getSandboxExtraWritable() {
        return sandboxExtraWritable;
    }

    public void setSandboxExtraWritable(String v) {
        this.sandboxExtraWritable = v;
    }

    public long getBackgroundMaxAliveMs() {
        return backgroundMaxAliveMs;
    }

    public void setBackgroundMaxAliveMs(long v) {
        this.backgroundMaxAliveMs = v;
    }

    public long getActiveSoftMs() {
        return activeSoftMs;
    }

    public void setActiveSoftMs(long v) {
        this.activeSoftMs = v;
    }

    public long getActiveHardMs() {
        return activeHardMs;
    }

    public void setActiveHardMs(long v) {
        this.activeHardMs = v;
    }

    public long getSessionFileMaxBytes() {
        return sessionFileMaxBytes;
    }

    public void setSessionFileMaxBytes(long v) {
        this.sessionFileMaxBytes = v;
    }

    public int getSessionRetentionDays() {
        return sessionRetentionDays;
    }

    public void setSessionRetentionDays(int v) {
        this.sessionRetentionDays = v;
    }

    public int getSessionRetentionCount() {
        return sessionRetentionCount;
    }

    public void setSessionRetentionCount(int v) {
        this.sessionRetentionCount = v;
    }

    public int getExportRetentionDays() {
        return exportRetentionDays;
    }

    public void setExportRetentionDays(int v) {
        this.exportRetentionDays = v;
    }

    public int getExportRetentionCount() {
        return exportRetentionCount;
    }

    public void setExportRetentionCount(int v) {
        this.exportRetentionCount = v;
    }

    public int getMaxWorktrees() {
        return maxWorktrees;
    }

    public void setMaxWorktrees(int v) {
        this.maxWorktrees = v;
    }

    public int getMaxSubagents() {
        return maxSubagents;
    }

    public void setMaxSubagents(int v) {
        this.maxSubagents = v;
    }

    public int getMaxSubagentDepth() {
        return maxSubagentDepth;
    }

    public void setMaxSubagentDepth(int v) {
        this.maxSubagentDepth = v;
    }

    public java.math.BigDecimal getSessionHardCost() {
        return sessionHardCost;
    }

    public void setSessionHardCost(java.math.BigDecimal v) {
        this.sessionHardCost = v;
    }

    public boolean isHeadless() {
        return headless;
    }

    public void setHeadless(boolean headless) {
        this.headless = headless;
    }

    /** 新建会话的缺省权限模式；ASK = 兜底询问，AUTO = 免兜底询问（deny 与高危仍生效）。 */
    public String getDefaultMode() {
        return defaultMode;
    }

    public void setDefaultMode(String defaultMode) {
        this.defaultMode = defaultMode;
    }

    public boolean isAutoAllowLocalWrites() {
        return autoAllowLocalWrites;
    }

    public void setAutoAllowLocalWrites(boolean v) {
        this.autoAllowLocalWrites = v;
    }

    public String getPricingFile() {
        return pricingFile == null || pricingFile.isBlank() ? home + "/pricing.json" : pricingFile;
    }

    public void setPricingFile(String v) {
        this.pricingFile = v;
    }

    public java.math.BigDecimal getTurnSoftCost() {
        return turnSoftCost;
    }

    public void setTurnSoftCost(java.math.BigDecimal v) {
        this.turnSoftCost = v;
    }

    public int getTurnSoftRounds() {
        return turnSoftRounds;
    }

    public void setTurnSoftRounds(int v) {
        this.turnSoftRounds = v;
    }

    public long getTurnSoftTokens() {
        return turnSoftTokens;
    }

    public void setTurnSoftTokens(long v) {
        this.turnSoftTokens = v;
    }

    public boolean isTurnStopTools() {
        return turnStopTools;
    }

    public void setTurnStopTools(boolean v) {
        this.turnStopTools = v;
    }

    public int getSummaryInputCap() {
        return summaryInputCap;
    }

    public void setSummaryInputCap(int v) {
        this.summaryInputCap = v;
    }

    public int getSummaryOutputTokens() {
        return summaryOutputTokens;
    }

    public void setSummaryOutputTokens(int v) {
        this.summaryOutputTokens = v;
    }

    public int getEvictEveryRounds() {
        return evictEveryRounds;
    }

    public void setEvictEveryRounds(int v) {
        this.evictEveryRounds = v;
    }

    public boolean isModelLedgerEnabled() {
        return modelLedgerEnabled;
    }

    public void setModelLedgerEnabled(boolean v) {
        this.modelLedgerEnabled = v;
    }

    public int getModelLedgerWindowDays() {
        return modelLedgerWindowDays;
    }

    public void setModelLedgerWindowDays(int v) {
        this.modelLedgerWindowDays = v;
    }

    public int getModelLedgerMaxSamples() {
        return modelLedgerMaxSamples;
    }

    public void setModelLedgerMaxSamples(int v) {
        this.modelLedgerMaxSamples = v;
    }

    public boolean isFailureMemoryEnabled() {
        return failureMemoryEnabled;
    }

    public void setFailureMemoryEnabled(boolean v) {
        this.failureMemoryEnabled = v;
    }

    public int getFailureMemoryWindowDays() {
        return failureMemoryWindowDays;
    }

    public void setFailureMemoryWindowDays(int v) {
        this.failureMemoryWindowDays = v;
    }

    public boolean isLessonMemoryEnabled() {
        return lessonMemoryEnabled;
    }

    public void setLessonMemoryEnabled(boolean v) {
        this.lessonMemoryEnabled = v;
    }

    public boolean isPreferenceMemoryEnabled() {
        return preferenceMemoryEnabled;
    }

    public void setPreferenceMemoryEnabled(boolean v) {
        this.preferenceMemoryEnabled = v;
    }

    public String getAuthToken() {
        return authToken;
    }

    public void setAuthToken(String v) {
        this.authToken = v;
    }
}
