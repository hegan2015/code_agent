package com.codeagent.team;

import com.codeagent.agent.AgentSession;
import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolProvider;
import com.codeagent.tool.ToolResult;
import com.codeagent.util.Json;
import java.util.Set;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent Teams 工具面（详细设计 §12）。 */
@Component
public class TeamToolProvider implements ToolProvider {

    /**
     * 团队成立后才存在的工具。校验成员 tools 时必须计入，
     * 否则任何声明 TeamMessage 的团队定义都会被「父会话没有这个工具」误拒。
     */
    public static final Set<String> TEAM_SCOPED = Set.of("TeamMessage", "TeamClose");

    private final TeamRunner runner;

    public TeamToolProvider(TeamRunner runner) {
        this.runner = runner;
    }

    @Override
    public int order() {
        return 80;
    }

    @Override
    public List<Tool> tools(ToolContext ctx) {
        AgentSession s = ctx.session;
        if (s.depth > 0) {
            return List.of();
        }
        return s.teamId == null ? List.of(new TeamStart())
                : List.of(new TeamStart(), new TeamMessage(), new TeamClose());
    }

    private final class TeamStart implements Tool {
        @Override
        public String name() {
            return "TeamStart";
        }

        @Override
        public Map<String, Object> spec() {
            return Schemas.spec(name(),
                    "按 .codeagent/teams/<name>.json 启动团队：创建常驻成员会话、注册 owns 边界与构建锁。"
                            + "lead 收到总目标，负责分派与验收，不亲自改代码。成员上限 5。",
                    Schemas.props(
                            "team", Schemas.prop("string", "团队定义名（文件名去 .json）"),
                            "goal", Schemas.prop("string", "交给 lead 的总目标")),
                    List.of("team", "goal"));
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
            TeamRunner.Started s = runner.start(ctx.session, String.valueOf(args.get("team")),
                    String.valueOf(args.get("goal")));
            if (s.error() != null) {
                return ToolResult.fail(s.error());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("team_id", s.teamId());
            out.put("members", s.members());
            out.put("warnings", s.warnings());
            out.put("note", "成员已常驻运行，消息在各自轮次边界注入；用 TeamMessage 分派，TeamClose 收口");
            return ToolResult.ok(Json.write(out));
        }
    }

    private final class TeamMessage implements Tool {
        @Override
        public String name() {
            return "TeamMessage";
        }

        @Override
        public Map<String, Object> spec() {
            return Schemas.spec(name(),
                    "给团队成员（或 all）发消息。同指纹往返 > 3 次触发环路防护；每成员消息数有上限。"
                            + "跨 owns 边界的改动必须用本工具协商，不要越界写。",
                    Schemas.props(
                            "to", Schemas.prop("string", "成员名或 all"),
                            "subject", Schemas.prop("string", "主题（环路指纹的一部分）"),
                            "body", Schemas.prop("string", "正文"),
                            "expects_reply", Schemas.prop("boolean", "默认 false；120s 超时回 fail 而非死等")),
                    List.of("to", "subject", "body"));
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
            if (ctx.session.teamId == null) {
                return ToolResult.fail("当前会话不在任何团队中，先用 TeamStart 启动");
            }
            String msg = runner.send(ctx.session, String.valueOf(args.get("to")),
                    String.valueOf(args.getOrDefault("subject", "(无主题)")),
                    String.valueOf(args.get("body")), Boolean.TRUE.equals(args.get("expects_reply")));
            return msg.startsWith("已投递") ? ToolResult.ok(msg) : ToolResult.fail(msg);
        }
    }

    private final class TeamClose implements Tool {
        @Override
        public String name() {
            return "TeamClose";
        }

        @Override
        public Map<String, Object> spec() {
            return Schemas.spec(name(),
                    "终止团队：中断所有成员、释放 owns 与构建锁，把汇总（各成员轮次/token/金额）回投给发起会话。",
                    Schemas.props(
                            "team_id", Schemas.prop("string", "TeamStart 返回的 team_id"),
                            "reason", Schemas.prop("string", "收口原因")),
                    List.of("team_id"));
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
            Map<String, Object> out = runner.close(String.valueOf(args.get("team_id")),
                    String.valueOf(args.getOrDefault("reason", "lead 主动收口")));
            return out.containsKey("error") ? ToolResult.fail(String.valueOf(out.get("error")))
                    : ToolResult.ok(Json.write(out));
        }
    }
}