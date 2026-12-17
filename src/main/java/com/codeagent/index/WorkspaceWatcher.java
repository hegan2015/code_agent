package com.codeagent.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作区文件监听（WatchService）：递归监听工作区目录，文件增删改或事件溢出时递增该工作区的代次（generation）。
 * 索引层把「上次构建时的代次」与当前代次比对，变化时跳过 TTL 节流立即增量刷新，替代 30s 轮询延迟；
 * 监听不可用或注册失败时该工作区代次恒为 0，索引退回原有 TTL 轮询。
 */
public final class WorkspaceWatcher {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceWatcher.class);

    /** 工作区规范路径 → 变更代次。 */
    private static final ConcurrentHashMap<String, Long> GENERATIONS = new ConcurrentHashMap<>();
    /** 已尝试注册监听的工作区（成功失败都记录，失败不反复重试）。 */
    private static final ConcurrentHashMap<String, Session> SESSIONS = new ConcurrentHashMap<>();

    private static final Set<WatchEvent.Kind<?>> KINDS = Set.of(
            StandardWatchEventKinds.ENTRY_CREATE,
            StandardWatchEventKinds.ENTRY_MODIFY,
            StandardWatchEventKinds.ENTRY_DELETE);

    private WorkspaceWatcher() {
    }

    private static final class Session {
        static final Session FAILED = new Session(false, null);
        final boolean ready;
        final WatchService service;

        Session(boolean ready, WatchService service) {
            this.ready = ready;
            this.service = service;
        }
    }

    /** 当前代次：首次调用时惰性注册监听；工作区不存在或监听不可用返回 0。 */
    public static long generation(Path workspace) {
        if (workspace == null) {
            return 0L;
        }
        Path root = workspace.toAbsolutePath().normalize();
        String key = root.toString();
        Session s = SESSIONS.get(key);
        if (s == null) {
            s = SESSIONS.computeIfAbsent(key, k -> start(root, key));
        }
        return s.ready ? GENERATIONS.getOrDefault(key, 0L) : 0L;
    }

    /** 手动失效（测试/批量落盘后立即让索引重扫）：代次 +1。 */
    public static void invalidate(Path workspace) {
        if (workspace == null) {
            return;
        }
        String key = workspace.toAbsolutePath().normalize().toString();
        GENERATIONS.merge(key, 1L, Long::sum);
    }

    private static Session start(Path root, String key) {
        if (!Files.isDirectory(root)) {
            return Session.FAILED;
        }
        try {
            WatchService service = FileSystems.getDefault().newWatchService();
            registerTree(root, service);
            Thread t = new Thread(() -> loop(key, service), "ws-watch-" + Integer.toHexString(key.hashCode()));
            t.setDaemon(true);
            t.start();
            log.info("workspace watcher started root={}", root);
            return new Session(true, service);
        } catch (Exception e) {
            log.debug("workspace watcher unavailable root={} msg={}; fallback to TTL polling", root, e.getMessage());
            return Session.FAILED;
        }
    }

    private static void registerTree(Path root, WatchService service) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(root) && skip(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                try {
                    dir.register(service, StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
                } catch (IOException e) {
                    if (dir.equals(root)) {
                        throw e;
                    }
                    log.debug("watch register skip dir={} msg={}", dir, e.getMessage());
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void registerSubtree(Path dir, WatchService service) {
        try {
            registerTree(dir, service);
        } catch (Exception e) {
            log.debug("watch register subtree fail dir={} msg={}", dir, e.getMessage());
        }
    }

    private static boolean skip(Path dir) {
        Path name = dir.getFileName();
        return name != null && IndexFiles.SKIP_DIRS.contains(name.toString());
    }

    private static void loop(String key, WatchService service) {
        while (true) {
            try {
                WatchKey wk = service.take();
                boolean changed = false;
                while (wk != null) {
                    for (WatchEvent<?> ev : wk.pollEvents()) {
                        changed = true;
                        WatchEvent.Kind<?> kind = ev.kind();
                        if (kind == StandardWatchEventKinds.OVERFLOW) {
                            continue;
                        }
                        if (!(wk.watchable() instanceof Path dir) || !(ev.context() instanceof Path rel)) {
                            continue;
                        }
                        Path child = dir.resolve(rel);
                        if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child) && !skip(child)) {
                            registerSubtree(child, service);
                        }
                    }
                    wk.reset();
                    wk = service.poll();
                }
                if (changed) {
                    GENERATIONS.merge(key, 1L, Long::sum);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.debug("workspace watcher loop error key={} msg={}", key, e.getMessage());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
