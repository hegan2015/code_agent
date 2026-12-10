package com.codeagent.agent;

import java.util.Locale;

/**
 * 轻量意图分类：只决定本轮工具预算与提示，不改变权限模式。
 * 收尾类短句沿用 AgentLoop.classifyTurn 的口径，避免两套判定打架。
 */
public final class IntentClassifier {

    public enum Intent { LOCATE, QUESTION, ANALYZE, EDIT, REPORT, COMMIT, OTHER }

    /** 分析类措辞：出现即按「先给方案」处理，除非同时带有明确写动作。 */
    private static final String ANALYZE_MARK =
            "(?s).*(分析|方案|设计|评估|调研|对比|比较|建议|思路|可行性|权衡|选型|架构规划|拆解).*";

    /** 明确写动作：带这些动词时仍按编辑处理，避免「分析并实现」被降成只读。 */
    private static final String WRITE_VERB =
            "(?s).*(实现|修复|新增|添加|删除|移除|重构|重命名|迁移|改造|落地|改代码|改一下|改成|改为|写一|写个|编写).*";

    private IntentClassifier() {
    }

    public static Intent classify(String text) {
        if (text == null) {
            return Intent.OTHER;
        }
        if (text.contains("<script>") || text.indexOf("<attached_file") >= 0) {
            return Intent.OTHER;
        }
        String t = text.strip();
        if (t.isEmpty() || t.length() > 200) {
            return Intent.OTHER;
        }
        String kind = AgentLoop.classifyTurn(t);
        if ("report".equals(kind)) {
            return Intent.REPORT;
        }
        if ("commit".equals(kind)) {
            return Intent.COMMIT;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        boolean edit = lower.matches("(?s).*(改|修复|实现|新增|添加|删除|移除|重构|重命名|优化|调整|升级|迁移|写).*");
        if (lower.matches(ANALYZE_MARK) && !lower.matches(WRITE_VERB)) {
            return Intent.ANALYZE;
        }
        boolean locate = lower.matches("(?s).*(在哪|哪个文件|哪个类|哪个方法|哪里|谁调用|调用方|定义在|入口|定位|怎么实现|如何实现).*");
        if (locate && !edit) {
            return Intent.LOCATE;
        }
        if (edit) {
            return Intent.EDIT;
        }
        if (t.endsWith("？") || t.endsWith("?")
                || lower.matches("(?s).*(吗|呢|多少|为什么|怎么|如何).*")) {
            return Intent.QUESTION;
        }
        return Intent.OTHER;
    }
}
