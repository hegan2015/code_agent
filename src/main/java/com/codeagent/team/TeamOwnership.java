package com.codeagent.team;

import org.springframework.stereotype.Component;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 团队文件所有权登记表（详细设计 §12.3）。
 * 缺省 owns = 空 = 只读；共享文件归 lead。
 */
@Component
public class TeamOwnership {

    private final Map<String, Map<String, List<String>>> teams = new ConcurrentHashMap<>();
    private final Map<String, String> leads = new ConcurrentHashMap<>();
    private final Map<String, String> buildLocks = new ConcurrentHashMap<>();

    public void register(String teamId, String lead, Map<String, List<String>> ownsByMember) {
        teams.put(teamId, new LinkedHashMap<>(ownsByMember));
        leads.put(teamId, lead);
    }

    public void drop(String teamId) {
        teams.remove(teamId);
        leads.remove(teamId);
        buildLocks.remove(teamId);
    }

    public boolean owns(String teamId, String member, Path absolute, Path workspaceRoot) {
        Map<String, List<String>> team = teams.get(teamId);
        if (team == null) {
            return true;
        }
        List<String> globs = team.getOrDefault(member, List.of());
        String rel = workspaceRoot.relativize(absolute).toString();
        for (String g : globs) {
            if (FileSystems.getDefault().getPathMatcher("glob:" + g).matches(Path.of(rel))) {
                return true;
            }
        }
        return false;
    }

    /** 越界时找出归属成员，供拒绝理由指路。找不到归属则归 lead。 */
    public String ownerOf(String teamId, Path absolute, Path workspaceRoot) {
        Map<String, List<String>> team = teams.get(teamId);
        if (team != null) {
            String rel = workspaceRoot.relativize(absolute).toString();
            for (Map.Entry<String, List<String>> e : team.entrySet()) {
                for (String g : e.getValue()) {
                    if (FileSystems.getDefault().getPathMatcher("glob:" + g).matches(Path.of(rel))) {
                        return e.getKey();
                    }
                }
            }
        }
        return leads.getOrDefault(teamId, "lead");
    }

    public List<String> ownsOf(String teamId, String member) {
        Map<String, List<String>> team = teams.get(teamId);
        return team == null ? List.of() : new ArrayList<>(team.getOrDefault(member, List.of()));
    }

    /** 同一仓库同时只允许一个成员构建（§12.3）。返回持锁者；null 表示抢到。 */
    public String tryBuild(String teamId, String member) {
        String prev = buildLocks.putIfAbsent(teamId, member);
        return prev == null || prev.equals(member) ? null : prev;
    }

    public void releaseBuild(String teamId, String member) {
        buildLocks.remove(teamId, member);
    }
}