package com.codeagent.tool;

import com.codeagent.agent.AgentSession;

import java.nio.file.Path;
import java.util.List;

/** 工具唯一可见的会话数据来源。工具实现必须无状态（红线 6）。 */
public class ToolContext {

    public final AgentSession session;
    public final Path workspaceRoot;
    public final List<Path> additionalDirectories;

    public ToolContext(AgentSession session, Path workspaceRoot, List<Path> additionalDirectories) {
        this.session = session;
        this.workspaceRoot = workspaceRoot;
        this.additionalDirectories = additionalDirectories;
    }

    public String sessionId() {
        return session.id;
    }

    /** 唯一的工作区路径谓词，权限链与 @ 引用共用（详细设计 §2.7）。 */
    public Path resolve(String relative) {
        Path p = workspaceRoot.resolve(relative).normalize();
        return p;
    }

    public boolean insideWorkspace(Path p) {
        if (p.startsWith(workspaceRoot)) {
            return true;
        }
        for (Path extra : additionalDirectories) {
            if (p.startsWith(extra)) {
                return true;
            }
        }
        return false;
    }
}