package com.codeagent.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 歧义检测：在执行前识别明显缺目标/缺指代/不可逆范围不清的请求，生成一张定向澄清卡。 */
public final class AmbiguityDetector {

    private static final Pattern VAGUE_TARGET = Pattern.compile(
            "^(请|帮我|麻烦)?\\s*(优化|修改|改|处理|弄|搞|调整|重构|整理|修复|修|看看|看下|弄下|改下)"
                    + "(一下|下|一|吧|它|这个|那个)?[。.!！?？\\s]*$");
    private static final Pattern PRONOUN = Pattern.compile(
            ".*(它|这个文件|那个文件|刚才那个|上面那个|上述文件).*");
    private static final Pattern IRREVERSIBLE_VAGUE = Pattern.compile(
            "^(请|帮我|把)?\\s*(它|这个|那个)?\\s*(删掉|删除|清空|重置|覆盖)(一下|掉|吧)?[。.!！?？\\s]*$");
    private static final Pattern FILE_PATH = Pattern.compile("[\\w./-]+\\.[A-Za-z0-9]{1,8}\\b");

    private AmbiguityDetector() {
    }

    public record Ambiguity(String code, String header, String question, List<String[]> options) {
    }

    public static List<Ambiguity> detect(String text, List<String> focusFiles) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String t = text.strip();
        List<Ambiguity> out = new ArrayList<>();
        if (VAGUE_TARGET.matcher(t).matches()) {
            out.add(new Ambiguity("missing_target", "澄清目标",
                    "这条请求缺少具体对象/改动点，希望我怎么推进？",
                    List.of(new String[]{"先定位再改", "先用只读检索找到最可能的文件与入口，再按最小改动推进"},
                            new String[]{"只做只读分析", "只说明现状、风险与建议，不改任何文件"},
                            new String[]{"我来补充具体对象", "先等待我指定文件、模块或验收标准"})));
        }
        boolean hasPath = FILE_PATH.matcher(t).find() || t.contains("/");
        boolean hasFocus = focusFiles != null && !focusFiles.isEmpty();
        if (PRONOUN.matcher(t).find() && !hasPath && !hasFocus && t.length() <= 80) {
            out.add(new Ambiguity("missing_reference", "澄清指代",
                    "请求里的「它/这个文件/刚才那个」在本会话还没有明确指向，按哪种处理？",
                    List.of(new String[]{"先检索候选", "先只读定位所有候选文件，再确认目标"},
                            new String[]{"按最近会话文件", "按本会话最近出现的文件理解并继续"},
                            new String[]{"我来指定路径", "等待我补充具体文件或模块路径"})));
        }
        if (IRREVERSIBLE_VAGUE.matcher(t).matches() && !hasPath) {
            out.add(new Ambiguity("irreversible_scope", "确认范围",
                    "这是不可逆操作且作用范围不明确，按哪种方式处理？",
                    List.of(new String[]{"先列影响范围", "只读扫描可能受影响的文件/对象，确认后再执行"},
                            new String[]{"只处理会话焦点", "仅影响当前会话焦点文件/对象"},
                            new String[]{"取消操作", "暂不执行任何不可逆改动"})));
        }
        return out;
    }
}
