package com.codeagent.skill;

import com.codeagent.agent.AgentSession;
import com.codeagent.config.AppProps;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 技能装载与三层渐进披露（详细设计 §6）。
 * L1 常驻、L2 由 LoadSkill 拉入、L3 由 ReadSkillResource 按需读。
 *
 * 解析结果按目录缓存：SKILL.md / references/ 的 mtime+size 未变就复用，
 * 列表轮询与每轮系统提示构建不再重复读盘。
 */
@Component
public class SkillsLoader {

    private static final Logger log = LoggerFactory.getLogger(SkillsLoader.class);

    private record Cached(long mdMtime, long mdSize, long refsMtime, SkillMeta meta) {
    }

    private final AppProps props;
    private final Map<String, Cached> dirCache = new ConcurrentHashMap<>();

    public SkillsLoader(AppProps props) {
        this.props = props;
    }

    public Path userDir() {
        return Path.of(props.getHome(), "skills");
    }

    public Path projectDir(AgentSession s) {
        return s.workspace.resolve(".codeagent/skills");
    }

    /** 项目级优先，同名以项目级为准。 */
    public Map<String, SkillMeta> scan(AgentSession s) {
        Map<String, SkillMeta> out = new LinkedHashMap<>();
        loadDir(userDir(), "user", out);
        loadDir(projectDir(s), "project", out);
        return out;
    }

    /** 仅用户级技能（无活动会话时供设置页展示）。 */
    public Map<String, SkillMeta> scanUser() {
        Map<String, SkillMeta> out = new LinkedHashMap<>();
        loadDir(userDir(), "user", out);
        return out;
    }

    /** 写入用户级技能（新建或覆盖同名用户级技能），返回新解析结果。 */
    public SkillMeta saveUserSkill(String name, String description, String body) {
        String n = name == null ? "" : name.trim();
        if (n.length() > 64 || !n.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("技能名须为小写字母/数字/连字符，且不超过 64 字符");
        }
        String desc = description == null ? "" : description.replaceAll("\\s+", " ").trim();
        if (desc.isEmpty()) {
            throw new IllegalArgumentException("description 不能为空");
        }
        if (desc.length() > 500) {
            throw new IllegalArgumentException("description 最长 500 字符");
        }
        String b = body == null ? "" : body.trim();
        if (b.isEmpty()) {
            throw new IllegalArgumentException("技能正文不能为空");
        }
        if (b.length() > 200_000) {
            throw new IllegalArgumentException("技能正文过长（上限 200000 字符）");
        }
        Path root = userDir().toAbsolutePath().normalize();
        Path dir = root.resolve(n).normalize();
        if (!root.equals(dir.getParent())) {
            throw new IllegalArgumentException("非法技能名：" + n);
        }
        try {
            Files.createDirectories(dir);
            Path md = dir.resolve("SKILL.md");
            String text = "---\nname: " + n + "\ndescription: " + desc + "\n---\n\n" + b + "\n";
            Path tmp = Files.createTempFile(dir, ".SKILL-", ".tmp");
            Files.writeString(tmp, text);
            try {
                Files.move(tmp, md, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, md, StandardCopyOption.REPLACE_EXISTING);
            }
            dirCache.remove(dir.toString());
            SkillMeta meta = parse(dir, "user", text);
            if (meta == null) {
                throw new IllegalStateException("技能写入后解析失败");
            }
            return meta;
        } catch (IOException e) {
            throw new IllegalStateException("写入技能失败：" + e.getMessage(), e);
        }
    }

    /** 删除用户级技能目录；不存在返回 false。项目级同名技能不在管理范围。 */
    public boolean deleteUserSkill(String name) {
        String n = name == null ? "" : name.trim();
        if (!n.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("非法技能名：" + n);
        }
        Path root = userDir().toAbsolutePath().normalize();
        Path dir = root.resolve(n).normalize();
        if (!root.equals(dir.getParent())) {
            throw new IllegalArgumentException("非法技能名：" + n);
        }
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (var st = Files.walk(dir)) {
            for (Path p : st.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new IllegalStateException("删除技能失败：" + e.getMessage(), e);
        }
        dirCache.remove(dir.toString());
        return true;
    }

    private void loadDir(Path dir, String scope, Map<String, SkillMeta> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var st = Files.list(dir)) {
            for (Path p : st.filter(Files::isDirectory).toList()) {
                Path md = p.resolve("SKILL.md");
                if (!Files.exists(md)) {
                    continue;
                }
                SkillMeta meta = cachedParse(p, md, scope);
                if (meta != null) {
                    out.put(meta.name(), meta);
                }
            }
        } catch (Exception e) {
            log.debug("skill dir scan fail dir={} msg={}", dir, e.getMessage());
        }
    }

    private SkillMeta cachedParse(Path dir, Path md, String scope) throws IOException {
        long mdMtime = Files.getLastModifiedTime(md).toMillis();
        long mdSize = Files.size(md);
        Path refs = dir.resolve("references");
        long refsMtime = Files.isDirectory(refs) ? Files.getLastModifiedTime(refs).toMillis() : -1;
        String key = dir.toAbsolutePath().normalize().toString();
        Cached c = dirCache.get(key);
        if (c != null && c.mdMtime() == mdMtime && c.mdSize() == mdSize && c.refsMtime() == refsMtime) {
            return c.meta();
        }
        SkillMeta meta = parse(dir, scope, Files.readString(md));
        if (meta == null) {
            dirCache.remove(key);
        } else {
            dirCache.put(key, new Cached(mdMtime, mdSize, refsMtime, meta));
        }
        return meta;
    }

    public SkillMeta parse(Path dir, String scope, String text) {
        if (!text.startsWith("---")) {
            return null;
        }
        int end = text.indexOf("\n---", 3);
        if (end < 0) {
            return null;
        }
        String front = text.substring(3, end);
        String body = text.substring(end + 4).replaceFirst("^\\s*\n", "");
        String name = null;
        String description = null;
        List<String> allowed = new ArrayList<>();
        boolean provides = false;
        for (String line : front.split("\n")) {
            String t = line.trim();
            if (t.startsWith("name:")) {
                name = t.substring(5).trim();
            } else if (t.startsWith("description:")) {
                description = t.substring(12).trim();
            } else if (t.startsWith("allowed-tools:")) {
                String v = t.substring(14).trim().replace("[", "").replace("]", "");
                for (String s : v.split(",")) {
                    if (!s.isBlank()) {
                        allowed.add(s.trim());
                    }
                }
            } else if (t.startsWith("provides-tools:")) {
                provides = Boolean.parseBoolean(t.substring(15).trim());
            }
        }
        if (name == null || description == null || !name.equals(dir.getFileName().toString())) {
            return null;
        }
        List<String> resources = new ArrayList<>();
        Path refs = dir.resolve("references");
        if (Files.isDirectory(refs)) {
            try (var st = Files.walk(refs)) {
                st.filter(Files::isRegularFile).forEach(p -> resources.add(refs.relativize(p).toString()));
            } catch (Exception e) {
                log.debug("skill references list fail dir={} msg={}", refs, e.getMessage());
            }
        }
        return new SkillMeta(name, description, allowed, provides, dir, scope, body, resources);
    }

    /** L1 元数据。技能数 > 30 时改为目录 + 检索，避免常驻预算失控。 */
    public String l1(AgentSession s) {
        Map<String, SkillMeta> all = scan(s);
        if (all.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("[可用技能] 动手前先核对下列 description；任务命中任一技能时，"
                + "第一步必须调用 LoadSkill 读取该技能正文后再执行，不要跳过技能凭记忆作答。"
                + "一次只加载相关的那一个，禁止全量加载。\n");
        if (all.size() > 30) {
            sb.append("技能数 ").append(all.size()).append(" 超 30，L1 改为目录：用 SearchSkills 检索后再 LoadSkill。\n");
            int i = 0;
            for (String n : all.keySet()) {
                sb.append(n).append(' ');
                if (++i >= 60) {
                    sb.append("…");
                    break;
                }
            }
            return sb.toString();
        }
        for (SkillMeta m : all.values()) {
            sb.append(m.l1()).append('\n');
        }
        return sb.toString();
    }

    public String validate(SkillMeta meta) {
        if (meta == null) {
            return "SKILL.md 缺 frontmatter 或 name/description，或 name 与目录名不一致";
        }
        if (!meta.name().matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            return "name 必须小写连字符：" + meta.name();
        }
        if (meta.providesTools() && !Files.isDirectory(meta.dir().resolve("tools"))) {
            return "声明 provides-tools 但无 tools/ 目录";
        }
        return null;
    }
}