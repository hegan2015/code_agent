package com.codeagent.tool.builtin;

import com.codeagent.tool.ToolContext;
import com.codeagent.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话任务台账：跨轮稳定、只增改/标记放弃，不存在整体覆盖删除的入口。
 * 与 TodoList（本轮执行步骤）分离，杜绝模型重写清单导致任务静默消失。
 * 落盘 <workspace>/.codeagent/tasks/<sessionId>.json，按会话隔离。
 */
public final class TaskLedger {

    private static final Logger log = LoggerFactory.getLogger(TaskLedger.class);

    public static final int MAX_TASKS = 200;
    public static final int MAX_TEXT = 500;
    public static final List<String> STATUSES = List.of("pending", "in_progress", "completed", "dropped");

    /** 分段锁替代按文件路径无限增长的锁表：会话再多也只有固定数量的锁对象。 */
    private static final int LOCK_STRIPES = 64;
    private static final Object[] LOCKS = new Object[LOCK_STRIPES];

    static {
        for (int i = 0; i < LOCK_STRIPES; i++) {
            LOCKS[i] = new Object();
        }
    }

    private TaskLedger() {
    }

    public record Ledger(int rev, List<Map<String, Object>> tasks, String warning) {
        public static Ledger empty() {
            return new Ledger(0, List.of(), null);
        }
    }

    public record Applied(int rev, List<Map<String, Object>> tasks, List<String> notes) {
    }

    public static class LedgerException extends RuntimeException {
        public LedgerException(String message) {
            super(message);
        }
    }

    public static Path dir(Path workspace) {
        return workspace.resolve(".codeagent/tasks");
    }

    public static Path file(Path workspace, String sessionId) {
        return dir(workspace).resolve(safeId(sessionId) + ".json");
    }

    public static Path file(ToolContext ctx) {
        return file(ctx.session.workspace, ctx.sessionId());
    }

    private static String safeId(String sessionId) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("非法会话 id:" + sessionId);
        }
        return sessionId;
    }

    private static Object lock(Path file) {
        String key = file.toAbsolutePath().normalize().toString();
        return LOCKS[(key.hashCode() & 0x7fffffff) % LOCK_STRIPES];
    }

    /** 会话归档/取消后释放内存态：清掉该会话台账的读缓存，锁表本身已固定大小。 */
    public static void release(Path workspace, String sessionId) {
        try {
            invalidateRead(file(workspace, sessionId));
        } catch (IllegalArgumentException ignored) {
            // 非法 id 不可能在缓存中有条目
        }
    }

    public static Ledger load(Path workspace, String sessionId) {
        Path f = file(workspace, sessionId);
        synchronized (lock(f)) {
            migrateLegacy(workspace, sessionId);
            return read(f);
        }
    }

    /** 旧工作区级 todos.json 一次性迁移为台账；只迁一次，不删原文件。 */
    private static void migrateLegacy(Path workspace, String sessionId) {
        Path marker = dir(workspace).resolve(".legacy-migrated");
        Path legacy = workspace.resolve(".codeagent/todos.json");
        synchronized (lock(marker)) {
            if (Files.exists(marker) || !Files.exists(legacy)) {
                return;
            }
            try {
                Path f = file(workspace, sessionId);
                if (!Files.exists(f)) {
                    List<Map<String, Object>> steps = TodoListTool.loadList(legacy);
                    if (!steps.isEmpty()) {
                        write(f, 1, fromSteps(steps, "migrated", 0));
                    }
                }
                Files.createDirectories(dir(workspace));
                Files.writeString(marker, Instant.now().toString(),
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (Exception e) {
                log.debug("task ledger migrate fail workspace={} msg={}", workspace, e.getMessage());
            }
        }
    }

    /** 首次 TodoList 种子：台账文件不存在时，把本轮清单一次性导入台账。返回告警（无动作返回 null）。 */
    public static String seedIfEmpty(ToolContext ctx, List<Map<String, Object>> steps) {
        Path f = file(ctx);
        synchronized (lock(f)) {
            if (Files.exists(f) || steps == null || steps.isEmpty()) {
                return null;
            }
            try {
                write(f, 1, fromSteps(steps, "seed", ctx.session.rounds.get()));
                return "台账为空，已按本轮清单初始化任务台账（之后 TodoList 不再改动台账，请用 TaskUpdate 维护）";
            } catch (Exception e) {
                return "任务台账初始化失败：" + e.getMessage();
            }
        }
    }

    private static List<Map<String, Object>> fromSteps(List<Map<String, Object>> steps, String source, int round) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        boolean inProgress = false;
        String now = Instant.now().toString();
        for (Map<String, Object> step : steps) {
            if (step == null) {
                continue;
            }
            String content = text(step.get("content"));
            if (content.isBlank() || tasks.size() >= MAX_TASKS) {
                continue;
            }
            String status = text(step.get("status"));
            if (!STATUSES.contains(status) || "dropped".equals(status)) {
                status = "pending";
            }
            if ("in_progress".equals(status)) {
                if (inProgress) {
                    status = "pending";
                } else {
                    inProgress = true;
                }
            }
            tasks.add(newTask(content, status, source, round, now));
        }
        return tasks;
    }

    public static Applied apply(ToolContext ctx, List<Map<String, Object>> ops) {
        if (ops == null || ops.isEmpty()) {
            throw new LedgerException("operations 不能为空。至少提交一个 add / update / drop / reopen 操作。");
        }
        Path f = file(ctx);
        synchronized (lock(f)) {
            migrateLegacy(ctx.session.workspace, ctx.sessionId());
            Ledger led = read(f);
            List<Map<String, Object>> tasks = new ArrayList<>();
            for (Map<String, Object> t : led.tasks()) {
                tasks.add(new LinkedHashMap<>(t));
            }
            List<String> notes = new ArrayList<>();
            int round = ctx.session.rounds.get();
            String now = Instant.now().toString();
            for (Map<String, Object> op : ops) {
                if (op == null) {
                    throw new LedgerException("operations 每项必须是对象。");
                }
                String kind = text(op.get("op"));
                switch (kind) {
                    case "add" -> add(ctx, tasks, op, round, now, notes);
                    case "update" -> update(ctx, tasks, op, round, now, notes);
                    case "drop" -> drop(tasks, op, round, now, notes);
                    case "reopen" -> reopen(tasks, op, round, now, notes);
                    default -> throw new LedgerException("未知 op：" + kind
                            + "。只能是 add / update / drop / reopen。");
                }
            }
            validate(tasks);
            int rev = led.rev() + 1;
            try {
                write(f, rev, tasks);
            } catch (Exception e) {
                throw new LedgerException("任务台账落盘失败：" + e.getMessage());
            }
            return new Applied(rev, tasks, notes);
        }
    }

    private static void add(ToolContext ctx, List<Map<String, Object>> tasks, Map<String, Object> op, int round,
                            String now, List<String> notes) {
        String content = text(op.get("content"));
        if (content.isBlank()) {
            throw new LedgerException("add 需要非空 content。");
        }
        requireLength(content, "content");
        String norm = normalize(content);
        for (Map<String, Object> t : tasks) {
            if (!"dropped".equals(text(t.get("status"))) && normalize(text(t.get("content"))).equals(norm)) {
                notes.add("已存在，未重复添加：" + t.get("id") + "（" + content + "）");
                return;
            }
        }
        if (tasks.size() >= MAX_TASKS) {
            throw new LedgerException("任务数已达上限 " + MAX_TASKS + "，请先完成或放弃部分任务。");
        }
        Map<String, Object> task = newTask(content, "pending", "taskupdate", round, now);
        String note = text(op.get("note"));
        if (!note.isBlank()) {
            requireLength(note, "note");
            task.put("note", note);
        }
        String acceptance = text(op.get("acceptance"));
        if (!acceptance.isBlank()) {
            requireLength(acceptance, "acceptance");
            task.put("acceptance", acceptance);
        } else if (ctx.session.extra.get("default_acceptance") instanceof String def && !def.isBlank()) {
            // 规格卡已确认验收命令：新任务默认继承，避免验收只停在首条占位任务上
            task.put("acceptance", def);
            notes.add("新任务继承本轮验收命令：" + def);
        }
        List<String> after = stringList(op.get("after"));
        if (!after.isEmpty()) {
            validateAfter(tasks, after, null);
            task.put("after", new ArrayList<>(after));
        }
        tasks.add(task);
        notes.add("新增 " + task.get("id") + "：" + content);
    }

    private static void update(ToolContext ctx, List<Map<String, Object>> tasks, Map<String, Object> op, int round,
                               String now, List<String> notes) {
        Map<String, Object> task = find(tasks, op);
        if ("dropped".equals(text(task.get("status")))) {
            throw new LedgerException("任务 " + task.get("id") + " 已放弃，不能用 update 修改；如需恢复请用 reopen。");
        }
        boolean changed = false;
        if (op.containsKey("status")) {
            String status = text(op.get("status"));
            if (!STATUSES.contains(status) || "dropped".equals(status)) {
                throw new LedgerException("status 只能是 pending / in_progress / completed；放弃任务请用 drop。");
            }
            if ("completed".equals(status) && !"completed".equals(text(task.get("status")))) {
                requireEvidence(ctx, task);
                if (!text(task.get("acceptance")).isBlank()) {
                    task.put("verified_at", now);
                }
            }
            task.put("status", status);
            changed = true;
        }
        if (op.containsKey("acceptance")) {
            String acceptance = text(op.get("acceptance"));
            requireLength(acceptance, "acceptance");
            task.put("acceptance", acceptance);
            task.put("verified_at", "");
            changed = true;
        }
        if (op.containsKey("content")) {
            String content = text(op.get("content"));
            if (content.isBlank()) {
                throw new LedgerException("update 的 content 不能为空。");
            }
            requireLength(content, "content");
            task.put("content", content);
            changed = true;
        }
        if (op.containsKey("note")) {
            String note = text(op.get("note"));
            requireLength(note, "note");
            task.put("note", note);
            changed = true;
        }
        if (op.containsKey("after")) {
            List<String> after = stringList(op.get("after"));
            validateAfter(tasks, after, String.valueOf(task.get("id")));
            task.put("after", new ArrayList<>(after));
            changed = true;
        }
        if (!changed) {
            notes.add("无字段变更：" + task.get("id"));
            return;
        }
        task.put("updated_round", round);
        task.put("updated_at", now);
        notes.add("更新 " + task.get("id") + "：" + task.get("status") + " · " + task.get("content"));
    }

    /**
     * 完成闸门：completed 必须有「同一条验收命令最近一次跑通」的证据。
     * 未声明 acceptance 同样拒绝——留空验收就能绕过证据门禁，正是「说 5 做 3」的来源。
     */
    private static void requireEvidence(ToolContext ctx, Map<String, Object> task) {
        String id = String.valueOf(task.get("id"));
        String acceptance = text(task.get("acceptance"));
        if (acceptance.isBlank()) {
            throw new LedgerException("任务 " + id + " 没有验收命令，不能标记 completed。"
                    + "请先用 update 声明 acceptance（一条可执行的检查命令，如测试/构建/文件断言），"
                    + "再用 VerifyItem 跑通（item_id=" + id + "）；确实无法验证或不再需要请用 drop 并写明 reason。");
        }
        if (Evidence.passed(ctx.session.workspace, ctx.sessionId(), id, acceptance)) {
            return;
        }
        throw new LedgerException("任务 " + id + " 声明了验收命令「" + acceptance
                + "」，但台账里没有该命令最近一次跑通的记录，不能标记 completed。"
                + "请先用 VerifyItem 执行这条命令（item_id=" + id + "），通过后再 update；"
                + "确实无法完成请用 drop 并写明 reason。");
    }

    private static void drop(List<Map<String, Object>> tasks, Map<String, Object> op, int round, String now,
                             List<String> notes) {
        Map<String, Object> task = find(tasks, op);
        String reason = text(op.get("reason"));
        if (reason.isBlank()) {
            throw new LedgerException("drop 必须提供非空 reason。任务不会被删除，只会标记为 dropped；"
                    + "请说明放弃原因，例如「用户确认本期不做」。");
        }
        requireLength(reason, "reason");
        if ("dropped".equals(text(task.get("status")))) {
            notes.add("任务已处于 dropped，未重复处理：" + task.get("id"));
            return;
        }
        task.put("status", "dropped");
        task.put("drop_reason", reason);
        task.put("updated_round", round);
        task.put("updated_at", now);
        notes.add("已放弃 " + task.get("id") + "：" + task.get("content") + "（理由：" + reason + "）");
    }

    private static void reopen(List<Map<String, Object>> tasks, Map<String, Object> op, int round, String now,
                               List<String> notes) {
        Map<String, Object> task = find(tasks, op);
        if (!"dropped".equals(text(task.get("status")))) {
            throw new LedgerException("只有 dropped 任务需要 reopen；" + task.get("id")
                    + " 当前状态是 " + task.get("status") + "。");
        }
        task.put("status", "pending");
        task.put("drop_reason", "");
        task.put("updated_round", round);
        task.put("updated_at", now);
        notes.add("已恢复 " + task.get("id") + "：" + task.get("content"));
    }

    private static void validate(List<Map<String, Object>> tasks) {
        if (tasks.size() > MAX_TASKS) {
            throw new LedgerException("任务数超过上限 " + MAX_TASKS + "。");
        }
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> t : tasks) {
            ids.add(String.valueOf(t.get("id")));
        }
        for (Map<String, Object> t : tasks) {
            String id = String.valueOf(t.get("id"));
            for (String dep : stringList(t.get("after"))) {
                if (dep.equals(id)) {
                    throw new LedgerException("任务 " + id + " 不能依赖自己。");
                }
                if (!ids.contains(dep)) {
                    throw new LedgerException("任务 " + id + " 的 after 引用了未知任务 id：" + dep);
                }
            }
        }
        List<String> inProgress = new ArrayList<>();
        for (Map<String, Object> t : tasks) {
            if ("in_progress".equals(text(t.get("status")))) {
                inProgress.add(String.valueOf(t.get("id")));
            }
        }
        if (inProgress.size() > 1) {
            throw new LedgerException("同时 in_progress 有 " + inProgress.size() + " 条" + inProgress
                    + "，至多 1 条。请先把其他任务置为 completed / pending。");
        }
    }

    private static Map<String, Object> find(List<Map<String, Object>> tasks, Map<String, Object> op) {
        String id = text(op.get("id"));
        if (id.isBlank()) {
            throw new LedgerException("该操作缺少 id。");
        }
        for (Map<String, Object> t : tasks) {
            if (id.equals(t.get("id"))) {
                return t;
            }
        }
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < tasks.size() && i < 12; i++) {
            Map<String, Object> t = tasks.get(i);
            if (ids.length() > 0) {
                ids.append("、");
            }
            ids.append(t.get("id")).append("(").append(t.get("content")).append(")");
        }
        throw new LedgerException("未知任务 id：" + id + "。当前任务："
                + (ids.length() == 0 ? "空" : ids.toString()));
    }

    private static Map<String, Object> newTask(String content, String status, String source, int round, String now) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", "t_" + UUID.randomUUID().toString().substring(0, 8));
        t.put("content", content);
        t.put("status", status);
        t.put("note", "");
        t.put("acceptance", "");
        t.put("verified_at", "");
        t.put("after", new ArrayList<String>());
        t.put("source", source);
        t.put("drop_reason", "");
        t.put("created_round", round);
        t.put("updated_round", round);
        t.put("created_at", now);
        t.put("updated_at", now);
        return t;
    }

    private static void requireLength(String text, String field) {
        if (text.length() > MAX_TEXT) {
            throw new LedgerException(field + " 超过 " + MAX_TEXT + " 字符，请精简。");
        }
    }

    @SuppressWarnings("unchecked")
    private static Ledger read(Path f) {
        if (!Files.exists(f)) {
            return Ledger.empty();
        }
        // 台账被快照/尾注入每轮多次读取：mtime+size 未变直接复用解析结果
        long mtime = -1;
        long size = -1;
        try {
            mtime = Files.getLastModifiedTime(f).toMillis();
            size = Files.size(f);
            if (mtime >= 0) {
                String key = f.toAbsolutePath().normalize().toString();
                CachedLedger c = READ_CACHE.get(key);
                if (c != null && c.mtime() == mtime && c.size() == size) {
                    return c.ledger();
                }
            }
        } catch (Exception e) {
            log.debug("task ledger stat fail file={} msg={}", f, e.getMessage());
        }
        Ledger ledger = readUncached(f);
        if (mtime >= 0) {
            READ_CACHE.put(f.toAbsolutePath().normalize().toString(), new CachedLedger(mtime, size, ledger));
        }
        return ledger;
    }

    private record CachedLedger(long mtime, long size, Ledger ledger) {
    }

    private static final int READ_CACHE_MAX = 256;
    /** 读缓存用访问序 LRU 并设上限，避免长期运行后按会话文件数无限堆积。 */
    private static final Map<String, CachedLedger> READ_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedLedger> eldest) {
                    return size() > READ_CACHE_MAX;
                }
            });

    private static void invalidateRead(Path f) {
        READ_CACHE.remove(f.toAbsolutePath().normalize().toString());
    }

    @SuppressWarnings("unchecked")
    private static Ledger readUncached(Path f) {
        try {
            Object o = Json.read(Files.readString(f, StandardCharsets.UTF_8));
            if (!(o instanceof Map<?, ?> m)) {
                return quarantine(f, "顶层不是对象");
            }
            List<Map<String, Object>> tasks = new ArrayList<>();
            if (m.get("tasks") instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> tm)) {
                        continue;
                    }
                    Map<String, Object> task = normalizeTask((Map<String, Object>) tm);
                    if (!String.valueOf(task.get("id")).isBlank()
                            && !String.valueOf(task.get("content")).isBlank()) {
                        tasks.add(task);
                    }
                }
            }
            int rev = m.get("rev") instanceof Number n ? n.intValue() : 0;
            return new Ledger(rev, tasks, null);
        } catch (Exception e) {
            return quarantine(f, e.getMessage());
        }
    }

    private static Map<String, Object> normalizeTask(Map<String, Object> raw) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", text(raw.get("id")));
        t.put("content", text(raw.get("content")));
        String status = text(raw.get("status"));
        t.put("status", STATUSES.contains(status) ? status : "pending");
        t.put("note", text(raw.get("note")));
        t.put("acceptance", text(raw.get("acceptance")));
        t.put("verified_at", text(raw.get("verified_at")));
        t.put("after", stringList(raw.get("after")));
        t.put("source", text(raw.get("source")));
        t.put("drop_reason", text(raw.get("drop_reason")));
        t.put("created_round", number(raw.get("created_round")));
        t.put("updated_round", number(raw.get("updated_round")));
        t.put("created_at", text(raw.get("created_at")));
        t.put("updated_at", text(raw.get("updated_at")));
        return t;
    }

    /** 损坏文件保留现场，从空台账继续，避免静默丢数据。 */
    private static Ledger quarantine(Path f, String reason) {
        invalidateRead(f);
        try {
            Files.move(f, f.resolveSibling(f.getFileName() + ".corrupt-" + System.currentTimeMillis()),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.debug("task ledger quarantine move fail file={} msg={}", f, e.getMessage());
        }
        return new Ledger(0, List.of(), "任务台账文件损坏已隔离（" + reason
                + "），从空台账继续；原文件保留在同目录 .corrupt-*");
    }

    private static void write(Path f, int rev, List<Map<String, Object>> tasks) throws IOException {
        invalidateRead(f);
        Files.createDirectories(f.getParent());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("rev", rev);
        root.put("tasks", tasks);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, Json.write(root), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try {
            Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static String renderSummary(int rev, List<Map<String, Object>> tasks, List<String> notes) {
        StringBuilder sb = new StringBuilder();
        sb.append("任务台账 rev ").append(rev).append("：").append(countsLine(tasks)).append('\n');
        appendTasks(sb, tasks, false);
        for (String note : notes) {
            sb.append("- ").append(note).append('\n');
        }
        return sb.toString().trim();
    }

    /** 宿主尾注入正文（不含 [宿主注入] 头）。 */
    public static String renderHost(Ledger led) {
        if (led.tasks().isEmpty() && led.warning() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (led.warning() != null) {
            sb.append("[台账告警] ").append(led.warning()).append('\n');
        }
        sb.append("任务 ").append(led.tasks().size()).append(" 项：").append(countsLine(led.tasks())).append('\n');
        appendTasks(sb, led.tasks(), true);
        return sb.toString().trim();
    }

    /** 未收敛项：pending + in_progress。完成闸门、尾注入、最终报告共用同一判据。 */
    public static List<Map<String, Object>> openItems(List<Map<String, Object>> tasks) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tasks) {
            String status = text(t.get("status"));
            if ("pending".equals(status) || "in_progress".equals(status)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 宿主生成的收尾台账行，追加到最终文本；不经过模型，无法被「总结掉」。 */
    public static String reportLine(Ledger led) {
        if (led.tasks().isEmpty()) {
            return "";
        }
        int completed = 0;
        int dropped = 0;
        List<String> open = new ArrayList<>();
        List<String> abandoned = new ArrayList<>();
        for (Map<String, Object> t : led.tasks()) {
            String status = text(t.get("status"));
            if ("completed".equals(status)) {
                completed++;
            } else if ("dropped".equals(status)) {
                dropped++;
                abandoned.add(t.get("content") + "（" + text(t.get("drop_reason")) + "）");
            } else {
                open.add(t.get("content") + "（" + t.get("id") + "）");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("台账核对：共 ").append(led.tasks().size()).append(" 项，完成 ").append(completed);
        if (!open.isEmpty()) {
            sb.append("，未完成 ").append(open.size()).append(" 项：").append(String.join("；", open));
        }
        if (dropped > 0) {
            sb.append("，放弃 ").append(dropped).append(" 项：").append(String.join("；", abandoned));
        }
        return sb.toString();
    }

    private static String countsLine(List<Map<String, Object>> tasks) {
        int pending = 0, inProgress = 0, completed = 0, dropped = 0;
        for (Map<String, Object> t : tasks) {
            switch (text(t.get("status"))) {
                case "in_progress" -> inProgress++;
                case "completed" -> completed++;
                case "dropped" -> dropped++;
                default -> pending++;
            }
        }
        return "completed " + completed + " · in_progress " + inProgress
                + " · pending " + pending + " · dropped " + dropped;
    }

    private static void appendTasks(StringBuilder sb, List<Map<String, Object>> tasks, boolean withDroppedReason) {
        for (String status : List.of("in_progress", "pending", "completed")) {
            for (Map<String, Object> t : tasks) {
                if (!status.equals(text(t.get("status")))) {
                    continue;
                }
                sb.append("- [").append(status).append("] ").append(t.get("content"))
                        .append("（").append(t.get("id")).append("）");
                String note = text(t.get("note"));
                if (!note.isBlank()) {
                    sb.append(" 备注：").append(note);
                }
                String acceptance = text(t.get("acceptance"));
                if (!acceptance.isBlank()) {
                    sb.append(" 验收：").append(acceptance);
                }
                sb.append('\n');
            }
        }
        for (Map<String, Object> t : tasks) {
            if (!"dropped".equals(text(t.get("status")))) {
                continue;
            }
            sb.append("- [dropped] ").append(t.get("content")).append("（").append(t.get("id")).append("）");
            if (withDroppedReason) {
                String reason = text(t.get("drop_reason"));
                if (!reason.isBlank()) {
                    sb.append(" 理由：").append(reason);
                }
            }
            sb.append('\n');
        }
    }

    public static void clear(Path workspace, String sessionId) throws IOException {
        Files.deleteIfExists(file(workspace, sessionId));
    }

    /** 依赖给定任务（after 命中）且未放弃的任务，格式化后供宿主提示局部重规划。 */
    public static List<String> dependents(List<Map<String, Object>> tasks, Set<String> droppedIds) {
        List<String> out = new ArrayList<>();
        if (droppedIds == null || droppedIds.isEmpty()) {
            return out;
        }
        for (Map<String, Object> t : tasks) {
            if ("dropped".equals(text(t.get("status")))) {
                continue;
            }
            for (String dep : stringList(t.get("after"))) {
                if (droppedIds.contains(dep)) {
                    out.add("- " + t.get("id") + "（" + t.get("content") + "）依赖 " + dep);
                    break;
                }
            }
        }
        return out;
    }

    private static void validateAfter(List<Map<String, Object>> tasks, List<String> after, String selfId) {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> t : tasks) {
            ids.add(String.valueOf(t.get("id")));
        }
        for (String dep : after) {
            if (dep.equals(selfId)) {
                throw new LedgerException("任务不能依赖自己。");
            }
            if (!ids.contains(dep)) {
                throw new LedgerException("after 引用了未知任务 id：" + dep + "。请先 add 该任务，或去掉该依赖。");
            }
        }
    }

    private static List<String> stringList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> list) {
            for (Object item : list) {
                String s = text(item);
                if (!s.isBlank()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static String normalize(String content) {
        return content.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String text(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static int number(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }
}
