package com.codeagent.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * 自适应提示裁剪：上下文占用升高时先精简技能正文，再精简记忆总览，把预算留给对话证据。
 * 阈值按「总占用 / 窗口」的比值判定；未超阈值或内容本身很短时保持原样，不打断前缀缓存。
 */
public final class PromptTrimmer {

    static final double SKILL_TRIM_RATIO = 0.55d;
    static final double MEMORY_TRIM_RATIO = 0.70d;
    static final int SKILL_LIMIT = 2_000;
    static final int MEMORY_LIMIT = 1_500;
    static final int SKILL_L1_CAP = 1_600;

    private PromptTrimmer() {
    }

    public record Result(String skillMeta, String memory, boolean trimmed, List<String> parts) {
    }

    public static Result trim(String skillMeta, String memory, double ratio) {
        String sk = skillMeta == null ? "" : skillMeta;
        String mem = memory == null ? "" : memory;
        List<String> parts = new ArrayList<>();
        if (ratio >= SKILL_TRIM_RATIO && sk.length() > SKILL_LIMIT) {
            String next = trimSkills(sk);
            if (!next.equals(sk)) {
                sk = next;
                parts.add("skills");
            }
        }
        if (ratio >= MEMORY_TRIM_RATIO && mem.length() > MEMORY_LIMIT) {
            String next = trimMemory(mem, MEMORY_LIMIT);
            if (!next.equals(mem)) {
                mem = next;
                parts.add("memory");
            }
        }
        return new Result(sk, mem, !parts.isEmpty(), List.copyOf(parts));
    }

    /** 只保留技能 L1 描述（去掉已加载技能正文），并给 L1 列表设硬上限。 */
    static String trimSkills(String meta) {
        String l1 = meta;
        int loaded = meta.indexOf("\n[已加载技能正文");
        if (loaded >= 0) {
            l1 = meta.substring(0, loaded);
        }
        if (l1.length() > SKILL_L1_CAP) {
            l1 = l1.substring(0, SKILL_L1_CAP) + "\n[技能列表已按上下文压力裁剪，需要正文用 LoadSkill 按需加载]\n";
        } else if (loaded >= 0) {
            l1 = l1 + "\n[已加载技能正文已按上下文压力暂隐，需要细节用 LoadSkill 或 ReadFile 读取对应技能文档]\n";
        }
        return l1;
    }

    /** 保留记忆总览前部（标题+索引），截断处补提示让模型改用 MemorySearch。 */
    static String trimMemory(String memory, int cap) {
        if (memory.length() <= cap) {
            return memory;
        }
        String head = memory.substring(0, cap);
        int nl = head.lastIndexOf('\n');
        if (nl > cap / 2) {
            head = head.substring(0, nl);
        }
        return head + "\n[记忆总览已按上下文压力裁剪，需要正文用 MemorySearch 按主题取]\n";
    }
}
