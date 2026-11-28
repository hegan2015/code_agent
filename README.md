# code-agent

用 Java / Spring Boot 实现的**终端型 Coding Agent**：给目标，它自己读代码、改文件、跑命令、看结果、再决策，直到任务收敛。

> **当前状态：P0 + P1 + P2 全部 13 项能力已实现并可运行。**
> 默认模型是 `local-stub`——一个**确定性本地桩，不是真 LLM**，用于零依赖、免 Key 地跑通并验证全套内核机制。
> 要让它真的写代码，必须按 §5 接一个真实模型端点。

---

## 1 快速开始（开箱即用）

```bash
./run.sh              # 自动选 JDK 21+、按需构建、后台起服务、等健康检查通过
open http://127.0.0.1:8104
./scripts/verify.sh   # 逐项真实断言验收，产出 target/verify-report.json
./stop.sh
```

`run.sh` 不需要任何 Key、不需要 Docker、不需要外网。首次构建约 1–2 分钟。

| 项 | 实际值 |
|---|---|
| 端口 | **8104**（验收另临时用 8105-8108 四个隔离实例，结束自动关闭） |
| 形态 | Spring Boot + Web 终端页面（DOM 实现，非 xterm.js、非真实 CLI） |
| JDK | **编译目标 Java 21**（虚拟线程）；实测运行在 corretto-26 |
| 数据目录 | `~/.codeagent/`（会话轨迹 / 用户级技能 / 命令 / 记忆） |
| 工作区 | `./workspace/`（gitignore；可用 `POST /api/sessions {"workspace": "..."}` 指定任意目录） |
| 日志 / PID | `logs/app.log`、`logs/app.pid` |
| 密钥 | `~/.config/code-agent/<model>.key`（600，**仓库外**）或环境变量 |
| 单价配置 | `~/.config/code-agent/pricing.json`（**仓库外**，可用 `--codeagent.pricing-file` 覆盖），仓库只留 [config/pricing.example.json](config/pricing.example.json) |

---

## 2 文档索引

| 文档 | 内容 | 什么时候读 |
|---|---|---|
| [docs/功能说明.md](docs/功能说明.md) | 需求规格：13 项能力逐项的「用户怎么用 → 系统行为 → 边界 → 验收」 | 想知道能干什么 |
| [docs/架构设计.md](docs/架构设计.md) | 边界与不变量：3 内核 + 10 扩展点、模块划分、核心接口、Turn 时序、选型 tradeoff、原型 vs 生产差距、19 条红线 | 动手前必读，尤其 §11 红线 |
| [docs/详细设计.md](docs/详细设计.md) | 参数与协议契约：工具 schema、SSE 事件与错误码、会话恢复、权限链、五闸、记忆、Skill、命令、Hook、MCP、SubAgent、Worktree、Teams、验收判据 | 写代码时逐节对照 |
| [docs/操作手册.md](docs/操作手册.md) | 实操：启停、接 DeepSeek、Web 页面、权限审批、13 命令、可复制 curl、ops-pro 纳管、验收、故障排查、安全红线 | 拿到仓库要跑起来/用时 |
| [COLLABORATION.md](COLLABORATION.md) | 与同工作区其他系统并行开发的资源边界与提交纪律 | 任何会话开工前 |

三份文档是同一套规格的三个层次，**不得只改一份**。

---

## 3 已实现的 13 项能力

| # | 能力 | 落地位置 |
|---|---|---|
| 1 | 终端交互（流式 / 排队 / 插话 / 中断 / 恢复 / `@` 引用 / 长粘贴折叠 / 历史召回） | `web/`、`static/app.js`、`agent/SessionManager` |
| 2 | 六工具 ReadFile / WriteFile / EditFile / Bash / Glob / Grep（+ 后台任务、待办、审批查询） | `tool/builtin/` |
| 3 | 自主 Agent Loop（轮次 / 熔断 / 五闸 / 收敛） | `agent/AgentLoop` |
| 4 | MCP（stdio + Streamable HTTP，懒加载三元工具） | `mcp/` |
| 5 | Skill 三层渐进披露 + 自带工具 | `skill/` |
| 6 | Slash Commands（12 内置控制类 + 自定义提示类） | `command/` |
| 7 | Hooks（内部 Bean + 外部进程同总线） | `hook/` |
| 8 | 五层纵深权限防御 + 审批宿主 | `permission/` |
| 9 | 全口径预算 / 压缩 / 成本核算 / 磁盘配额 / 活跃时长闸 | `context/` |
| 10 | 跨会话记忆（用户级 + 项目级，索引自动注入） | `memory/` |
| 11 | SubAgent 派发（类型工具集 / 深度 / 并发闸 / 结构化回执） | `subagent/` |
| 12 | Git Worktree 隔离（磁盘预检 / 冲突预测 / 不自动 merge） | `subagent/WorktreeManager` |
| 13 | Agent Teams（owns 边界 / 消息总线 / 环路防护 / 构建锁 / 总量闸） | `team/` |

### 不变量（改代码前先读）

- **3 内核 + 扩展点**：加工具 / 技能 / Hook / MCP **不改 `AgentLoop` 一行源码**，一律实现 `ToolProvider` 或 `Hook` 并注册为 Bean。
- **五道闸不可互相替代**：窗口占用（%）、轮次、金额（货币）、磁盘（字节/个数）、活跃时长（时长）。
- **控制命令由宿主执行**，不进模型循环、不耗 token、不产生 `result` 事件，但必须留审计痕迹。
- **钱只用实测 usage 折算**；取不到单价就报「无法折算」并声明金额闸未生效，绝不猜价。子会话 token 不混入父，金额必须归集父。
- **恢复不猜成败**：孤立工具调用补「结果未知」合成结果；挂起审批恢复后一律按拒绝。
- **审批超时 → 拒绝；Hook 超时 → 放行**。方向刻意相反。
- **不用删除用户文件来解决资源告警**。

---

## 4 HTTP / SSE 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/sessions` | 建会话，可传 `workspace` / `mode` / `model` |
| GET | `/api/sessions` | 在跑的 + 已落盘的会话清单 |
| GET | `/api/sessions/{id}` | 只读快照：状态 / 全口径预算 / 成本 / 活跃时长 / 可见工具 |
| GET | `/api/sessions/{id}/events` | **SSE**；支持 `Last-Event-ID` 头或 `last_event_id` 参数续传 |
| POST | `/api/sessions/{id}/message` | 提交输入，`priority=HIGH` 走轮次边界插话 |
| POST | `/api/sessions/{id}/interrupt` | 中断本轮（挂起审批按拒绝） |
| DELETE | `/api/sessions/{id}` | 销毁会话并强杀其后台进程 |
| GET / POST | `/api/sessions/{id}/approvals[/{requestId}]` | 查挂起审批 / 裁决（`decision`、`scope=once\|session\|always`） |
| POST | `/api/sessions/{id}/commands` | 命令派发；控制类直接执行，提示类展开后提交 |
| POST | `/api/sessions/{id}/resume` | 从 `source_id` 恢复，重建累计额度 |
| GET | `/api/commands` `/api/skills` `/api/mcp` `/api/models` `/api/teams` `/api/files` `/api/health` | 目录与状态 |

错误统一为 `{code, message, recoverable}`。

---

## 5 模型与 Key

默认 `local-stub`：按显式脚本 `<script>[{"name":"工具","args":{...}}]</script>` 或中英文意图启发式驱动工具，**不具备真实推理能力**。验收脚本正是靠显式脚本做确定性断言。

接真实模型（OpenAI 兼容端点）：

1. 在 `~/.codeagent/settings.json` 的 `models` 段声明端点（照抄 [config/settings.example.json](config/settings.example.json)）。
2. Key 放 `~/.config/code-agent/<name>.key`（`chmod 600`）或对应环境变量。**仓库内不存任何凭据，接口也不回显 Key。**
3. `POST /api/sessions {"model":"<name>"}` 或会话内 `/model <name>`。

`local-stub` 无视觉能力：提交图片会被**明确拒绝**并说明原因，不静默丢弃。

---

## 6 验收

```bash
./scripts/verify.sh
```

真实执行、真实断言，逐项对应 [详细设计 §13](docs/详细设计.md)。它会：

- 用主实例（8104）验终端 / 工具 / 权限 / 技能 / 命令 / Hook / 记忆 / SubAgent / Worktree / Teams；
- 另起四个**隔离实例**（各自独立 home，验收结束自动关闭）：
  - 8105：窗口 6000、审批超时 2s、轮次上限 4、活跃硬闸 1.5s，用来构造超时 / 轮次 / 熔断 / 压缩分支；
  - 8106：`headless=true`，验红线 3「无人可问时 Ask 转 Deny」；
  - 8107：带**合成单价表**（`target/verify-priced-home/pricing.json`，非任何厂商报价）+ 硬闸 1e-6，
    用来真实触发金额闸并逐位核对手工折算；无单价的「闸门如实失效」分支由 8106 覆盖；
  - 8108：窗口 6000 但放开轮次与时长闸，用来分别命中 70% 降级与 85% 摘要两档；
- 自带 stdio 与 Streamable HTTP 两个本地 MCP 测试服务器（纯标准库，免 Key、不出网）；
- 需要审批的分支走**真实裁决接口**（`POST /approvals/{id}`），不靠干等 300s 超时。

明细落 `target/verify-report.json`，每项标 PASS / FAIL / SKIP，**SKIP 必须写明原因且不计入通过**。
最近一次实测：**76 项，PASS 73 / FAIL 0 / SKIP 3**。
[详细设计 §13](docs/详细设计.md) 的判据仍有 3 项未自动化，在报告里显式记 SKIP 并写明原因：

| 未覆盖项 | 原因 |
|---|---|
| `team_terminated` 作为**会话级** `stop_reason` | 目前只作为团队事件出现；其余 9 个取值已逐一构造并核对 `status` 映射 |
| 磁盘将满时 worktree 创建被拒 | 无法在本机安全构造磁盘将满场景 |
| 记忆提到的已删除函数在推荐前被核实纠正 | 属真实模型语义行为，`local-stub` 无推理能力 |

---

## 7 明确不做

IDE 内联补全、图形化 diff/合并工具、自动合并分支、完整 bash 语法支持、多租户 SaaS、沙箱隔离、二进制文件编辑、旧 HTTP+SSE 双端点 MCP 传输（已于 2025-03-26 弃用）。

原型态与生产态的差距清单见 [架构设计 §10](docs/架构设计.md)。**Bash 工具等于远程命令执行，绝不裸暴露公网。**