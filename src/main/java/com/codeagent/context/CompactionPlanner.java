package com.codeagent.context;

import com.codeagent.config.AppProps;
import com.codeagent.llm.ChatModel;

import java.util.ArrayList;
import java.util.List;

/**
 * 压缩判定与计划：阈值、批处理间隔、摘要候选筛选、切点与摘要提示拼装。
 * 全是无副作用的纯决策，方便单测固定行为。
 */
final class CompactionPlanner {

    private final AppProps props;

    CompactionPlanner(AppProps props) {
        this.props = props;
    }

    /** 是否达到压缩触发条件：enabled=false 只关自动压缩；force（手动 /compact）优先于开关。 */
    static boolean shouldCompact(boolean force, CompactSettings cfg, double ratio) {
        return force || (cfg.enabled() && ratio >= cfg.evictRatio());
    }

    boolean tooShort(int historySize) {
        return historySize <= props.getKeepRecent() + 2;
    }

    boolean rejectRatio(double ratio) {
        return ratio >= props.getCompactRejectRatio();
    }

    /** evict 档按间隔轮次跳过：压缩改写历史会打断服务端提示缓存；摘要档与手动 /compact 始终执行。 */
    boolean skipEvictTier(boolean force, String trigger, int round) {
        int every = Math.max(1, props.getEvictEveryRounds());
        return !force && "evict".equals(trigger) && every > 1 && round % every != 0;
    }

    int keepRecent() {
        return props.getKeepRecent();
    }

    int renderCap() {
        return props.getSummaryInputCap() > 0 ? props.getSummaryInputCap()
                : ContextManager.SUMMARY_RENDER_CAP;
    }

    int summaryOutputTokens() {
        return props.getSummaryOutputTokens() > 0 ? props.getSummaryOutputTokens() : 800;
    }

    static String buildPrompt(boolean mergedPrevious, String focus) {
        String prompt = SummaryInvoker.SUMMARY_PROMPT;
        if (mergedPrevious) {
            prompt += "\n" + SummaryInvoker.MERGE_INSTRUCTION;
        }
        if (focus != null && !focus.isBlank()) {
            prompt += "\n本次压缩的聚焦指示（用户指定，优先保留相关内容）：" + focus;
        }
        return prompt;
    }

    static List<ChatModel> mergeCandidates(List<ChatModel> candidates, ChatModel main) {
        List<ChatModel> out = new ArrayList<>();
        if (candidates != null) {
            for (ChatModel m : candidates) {
                if (m != null && out.stream().noneMatch(x -> x.name().equals(m.name()))) {
                    out.add(m);
                }
            }
        }
        if (main != null && out.stream().noneMatch(x -> x.name().equals(main.name()))) {
            out.add(main);
        }
        return out;
    }

    /** 候选摘要模型按窗口装得下筛选；主模型始终放在最后兜底。 */
    List<ChatModel> usableSummarizers(List<ChatModel> candidates, ChatModel main, int renderChars) {
        List<ChatModel> out = new ArrayList<>();
        if (candidates != null) {
            for (ChatModel m : candidates) {
                if (m == null || main != null && m.name().equals(main.name())) {
                    continue;
                }
                if (out.stream().anyMatch(x -> x.name().equals(m.name()))) {
                    continue;
                }
                int window = m.contextWindow() > 0 ? m.contextWindow() : props.getContextWindow();
                // 粗估 2 字符/token，再留输出与提示余量：装不下就跳过该候选
                if (window >= renderChars / 2 + 4000) {
                    out.add(m);
                }
            }
        }
        if (main != null && out.stream().noneMatch(x -> x.name().equals(main.name()))) {
            out.add(main);
        }
        if (out.isEmpty() && candidates != null) {
            for (ChatModel m : candidates) {
                if (m != null) {
                    out.add(m);
                    break;
                }
            }
        }
        return out;
    }
}
