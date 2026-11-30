package com.codeagent.agent;

import com.codeagent.llm.ChatMessage;
import com.codeagent.permission.PermissionMode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 会话态。每会话一份，无全局锁（解 G2）。 */
public class AgentSession {

    public final String id;
    public final long createdAt = System.currentTimeMillis();
    public volatile Path workspace;
    public volatile PermissionMode mode = PermissionMode.ASK;
    public volatile String modelName;
    public volatile String title = "新会话";
    public volatile Long approvalTimeoutMs = null;
    public volatile SessionState state = SessionState.IDLE;

    public final List<ChatMessage> history = Collections.synchronizedList(new ArrayList<>());
    public final List<Path> additionalDirectories = Collections.synchronizedList(new ArrayList<>());
    public final List<String> allowRules = Collections.synchronizedList(new ArrayList<>());
    public final List<String> denyRules = Collections.synchronizedList(new ArrayList<>());
    public final List<String> askRules = Collections.synchronizedList(new ArrayList<>());

    public final AtomicBoolean interruptRequested = new AtomicBoolean(false);
    public final AtomicBoolean cancelled = new AtomicBoolean(false);
    public final LinkedBlockingQueue<UserInput> queue = new LinkedBlockingQueue<>();

    public final Map<String, ReadState> readState = new ConcurrentHashMap<>();
    public final Map<String, String> sessionAllows = new ConcurrentHashMap<>();
    public final Map<String, ApprovalRequest> approvals = new ConcurrentHashMap<>();
    public final Map<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    public final Map<String, Integer> signatureCounts = new ConcurrentHashMap<>();
    public final Map<String, Object> fileLocks = new ConcurrentHashMap<>();
    public final Set<String> loadedSkills = Collections.synchronizedSet(new LinkedHashSet<>());
    public final Map<String, String> skillToolOwners = new ConcurrentHashMap<>();

    public final AtomicInteger rounds = new AtomicInteger(0);
    public volatile int lastTurnRounds = 0;
    public volatile int lastMaxRounds = 0;
    public volatile String lastStopReason = "completed";
    public volatile int consecutiveFailures = 0;
    public volatile boolean toolsWithdrawn = false;

    public volatile long promptTokens = 0;
    public volatile long completionTokens = 0;
    public volatile long cacheHitTokens = 0;
    public volatile long cacheMissTokens = 0;
    public volatile long compactionCalls = 0;
    public volatile double cost = 0;
    public volatile double childCost = 0;
    public volatile boolean usageMeasured = false;

    public volatile long activeMs = 0;
    private volatile long runningSince = 0;

    public volatile double charToTokenRatio = 0.3;
    public volatile int lastPromptTokens = 0;
    public volatile int lastTotalChars = 0;

    public volatile String parentId;
    public volatile int depth = 0;
    public volatile String subagentType;
    public volatile String teamId;
    public volatile String memberName;
    public final List<String> owns = Collections.synchronizedList(new ArrayList<>());

    public volatile double softCost = -1;
    public volatile double hardCost = -1;
    public volatile long activeSoftMs = -1;
    public volatile long activeHardMs = -1;
    public volatile boolean softCostWarned = false;
    public volatile boolean softTimeWarned = false;

    public final Map<String, Object> extra = new ConcurrentHashMap<>();

    public AgentSession(String id, Path workspace, String modelName) {
        this.id = id;
        this.workspace = workspace;
        this.modelName = modelName;
    }

    public synchronized void enterRunning() {
        state = SessionState.RUNNING;
        if (runningSince == 0) {
            runningSince = System.nanoTime();
        }
    }

    /** 离开 RUNNING：审批等待与 IDLE 不计活跃时长（红线 19）。 */
    public synchronized void leaveRunning(SessionState next) {
        if (runningSince != 0) {
            activeMs += (System.nanoTime() - runningSince) / 1_000_000L;
            runningSince = 0;
        }
        state = next;
    }

    public synchronized long activeMillis() {
        long extraMs = runningSince == 0 ? 0 : (System.nanoTime() - runningSince) / 1_000_000L;
        return activeMs + extraMs;
    }

    public long elapsedMillis() {
        return System.currentTimeMillis() - createdAt;
    }

    public double totalCost() {
        return cost + childCost;
    }

    public Object fileLock(String path) {
        return fileLocks.computeIfAbsent(path, k -> new Object());
    }

    public record ReadState(long mtime, String hash) {
    }

    public static final class UserInput {
        public final String id;
        public volatile String text;
        private volatile boolean highPriority;
        private final List<String> attachments;

        private UserInput(String id, String text, boolean highPriority, List<String> attachments) {
            this.id = id;
            this.text = text;
            this.highPriority = highPriority;
            this.attachments = attachments;
        }

        public static UserInput queued(String text, boolean highPriority, List<String> attachments) {
            return new UserInput("q_" + java.util.UUID.randomUUID().toString().substring(0, 8), text, highPriority, attachments);
        }

        public String id() { return id; }
        public String text() { return text; }
        public boolean highPriority() { return highPriority; }
        public List<String> attachments() { return attachments; }
    }

    public UserInput updateQueued(String queueId, String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("待发送消息不能为空");
        }
        for (UserInput input : queue) {
            if (input.id().equals(queueId)) {
                input.text = text;
                return input;
            }
        }
        return null;
    }

    public UserInput promoteQueued(String queueId) {
        for (UserInput input : queue) {
            if (input.id().equals(queueId)) {
                input.highPriority = true;
                return input;
            }
        }
        return null;
    }

    public List<Map<String, Object>> queuedMessages() {
        List<Map<String, Object>> items = new ArrayList<>();
        int position = 1;
        for (UserInput input : queue) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", input.id());
            item.put("text", input.text());
            item.put("priority", input.highPriority() ? "HIGH" : "NORMAL");
            item.put("position", position++);
            items.add(item);
        }
        return items;
    }

    public static class ApprovalRequest {
        public String requestId;
        public String tool;
        public Map<String, Object> args = new LinkedHashMap<>();
        public String reason;
        public String detail;
        public long requestedAt = System.currentTimeMillis();
        public long expiresAt;
        public volatile String status = "pending";
        public volatile String scope = "once";
        public volatile String decision;
        public volatile String by;
        public volatile String userReason;
        public final java.util.concurrent.CompletableFuture<Boolean> future = new java.util.concurrent.CompletableFuture<>();
    }

    public static class BackgroundTask {
        public String taskId;
        public String command;
        public Path logFile;
        public volatile Process process;
        public volatile String status = "running";
        public volatile Integer exitCode;
        public volatile boolean lost = false;
        public final long startedAt = System.currentTimeMillis();
    }
}