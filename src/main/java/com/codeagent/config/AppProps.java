package com.codeagent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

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
    private double compactEvictRatio = 0.70;
    private double compactSummaryRatio = 0.85;
    private double compactRejectRatio = 0.95;
    private long approvalTimeoutMs = 300_000;
    /** AskUserQuestion 等待作答时限：问答不是审批，30 分钟未答按超时返回给模型自行决策。 */
    private long questionTimeoutMs = 1_800_000;
    private long bashTimeoutMs = 120_000;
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
    private double sessionHardCost = -1;
    /** auto 路由的降档线：会话累计金额达到该值后改用最便宜可用模型；0 = 不降档。 */
    private double autoDowngradeCost = 0;
    private boolean headless = false;
    private String defaultMode = "ASK";
    /** ASK 模式下工作区内 L1 写入（可回滚的文件改动）是否免询问；false 恢复逐条询问。 */
    private boolean autoAllowLocalWrites = true;
    private String pricingFile = "";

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

    public double getSessionHardCost() {
        return sessionHardCost;
    }

    public void setSessionHardCost(double v) {
        this.sessionHardCost = v;
    }

    public double getAutoDowngradeCost() {
        return autoDowngradeCost;
    }

    public void setAutoDowngradeCost(double v) {
        this.autoDowngradeCost = v;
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
}