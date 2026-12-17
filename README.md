# code-agent

用 Java / Spring Boot 实现的 **Web 终端型 Coding Agent**：给目标，它自己读代码、改文件、跑命令、看结果、再决策，直到任务收敛。

产品默认模型为 **`deepseek-flash`**（真实 OpenAI 兼容模型，需要 Key 与外网）；`local-stub` 是隐藏的**确定性本地桩，不是真 LLM**，用于零依赖、免 Key 的离线演示和自动化验收。

> **当前状态（2026-12-17）**：P0/P1/P2 内核能力与后续增量（F01-F38）均已落地，并有对应单测、隔离实例 API 实测或真实浏览器复验；逐项依据见 [docs/功能说明.md](docs/功能说明.md) 与 [docs/详细设计.md](docs/详细设计.md)，本文档不写死测试计数以免漂移。近期批次覆盖：记忆治理面（`/api/memory`）、结构化可观测指标（`/api/metrics` 与 Prometheus）、命令沙箱、检索收尾（本地 rerank、WorkspaceWatcher、C/C++ 结构分块）、评测扩容（`turn_bench` 纳入 `bench_ci`、`ab_bench` 增加 pass@1 与每成功任务成本）、压缩阈值自适应、Anthropic 4 断点与 Gemini 显式缓存、侧栏活动日期分组/拖拽排序/归档派生 Side task、工具幂等重放与可选 API 令牌鉴权、用户偏好自动沉淀到用户级、Web 设置弹窗/诊断面板/浏览器通知与原生端对齐。**已知限制（如实标注）**：Gemini 显式缓存与 `extra_body.google.cached_content` 协议仅经本地模拟 `cachedContents` 服务单测验证，未用真实 Key 实测；`turn_bench`/`ab_bench` 的 CI 链路以 local-stub 验证，真实模型指标需配置 Key 后手动重跑；命令沙箱是系统级轻量包装（macOS sandbox-exec / Linux bwrap，不可用时可回退），不是容器/gVisor 级强隔离。

---

## 1 优化历程（2026-11-27 ～ 12-17）

### 阶段一：从设计到可用（11-27 ～ 11-29）

| 日期 | 优化内容 |
|---|---|
| 11-27 | 写下《终端型 Coding Agent 设计规格》，确定整体方案（尚未实现） |
| 11-28 | 一次落地 P0/P1/P2 **13 项核心能力**，完成首个可运行版本；Web 端交互升级为 Qoder 式（内联选择器 / 会话侧栏 / 设置弹窗）；默认只绑回环地址，收紧暴露面 |
| 11-29 | **八块商用化优化**：存储按项目隔离并支持旧布局迁移、侧栏分组 / 置顶 / 未读、文件索引缓存、向量检索 VectorIndex、压缩可配置、anthropic 缓存断点、静态资源防旧缓存；默认模型改为 `deepseek-flash`；确立「删除即归档、启动残留自动归档」的无历史区语义 |

### 阶段二：Qoder 式交互 + 省 token 基建（11-30 ～ 12-03）

| 日期 | 优化内容 |
|---|---|
| 11-30 | Qoder 风格**待发送队列**（可插队、原地编辑）；子任务会话合并联动右侧工作区；目录树开合、侧栏拖拽；多轮步骤折叠；**减少无效审批**（降低打扰同时保留高危保护） |
| 12-01 | Qoder 式**执行时间线**；变更闭环、计划确认、待办面板、项目规则、浏览器工具；**会话级工作树隔离 + 工作区写锁 + 省 token 批次**；待办改宿主尾消息以**保住前缀缓存**；轮次上限提至 500；快照回退防符号链接越界 |
| 12-02 | 任务台账与执行步骤分离（跨轮任务不再被整体覆盖）；本轮概览只认本轮事件；失败尝试不再误伤已成功文件 |
| 12-03 | 上下文压缩事件合并为单行；变更面板回看完结轮次；单文件对比支持全量 / 仅变更切换 |

### 阶段三：成本、性能、可靠性工程（12-04 ～ 12-08）

| 日期 | 优化内容 |
|---|---|
| 12-04 | **五项省钱改进**：金额软 / 硬闸按折算 CNY（软 ¥2 / 硬 ¥10）、`/model auto` 按任务路由、READ_ONLY/PLAN 裁剪写工具 schema、记忆注入上限 8000 字符；计价人民币化；模型 4xx 拒绝不再自动重试；**auto 路由 = 窗口过滤 + 实测成本排序 + 预算降档 + 失败换模**；ASK 模式低风险命令免逐条审批、`$( )` / for 循环展开后判定；**原生 macOS 客户端整套**落地 |
| 12-05 | 客户端**自适应合批 + 渲染缓存，流式期 CPU 约降 35%**；SSE 推送提速；修复切会话白屏 / 滚动空白 / 刷屏打断输入；补齐思考过程展示 |
| 12-06 | 双端**首屏提速**、默认回到最近会话；后端进程独立会话，Web 断线重连不再重复回放；事件流贴底跟随改为真实滚动驱动（上翻回看不再被弹回） |
| 12-07 | **同工作区写锁缩到工具执行段**，多会话可并行推进；原生端文件对比去掉重复切行 / LCS / 正则重编译，滚动不卡；破坏性操作不在正文重复确认（改由自主决策）；重开客户端按服务器权威数据还原 |
| 12-08 | **台账闸门 + 验收证据**保证完成度、分级放行减少确认；变更行数按正文现算、双端共用 diff 渲染；日志落盘 + 启动摘要 + 慢请求过滤；会话轮次提至 1000 |

### 阶段四：智能增强与评测闭环（12-09 ～ 12-17）

| 日期 | 优化内容 |
|---|---|
| 12-09 | 收尾轮预算 + 阻塞熔断（止损长会话跑偏）；提交 / 推送类请求限定为 git 状态核对、不读源码；**结构化提问卡**（Web 可点选作答）；检索与影响分析增强、**编辑后自动验收**、子代理回执自修复；评测支持归因与稳定性对比；AUTO 下转义 / heredoc 按字面量判定 |
| 12-10 | 子代理 / 团队回执空闲自动续跑；**智能增强 F26-F28**：三路 RRF 检索融合、AUTO 验收修复环、LSP CodeIntel 与跨文件 RenameSymbol、会话蒸馏（单测 198/198）；只读定位改**能力优先并硬拦 Bash**；**可靠性 / 路由 / 评测闭环 22 项**：能力画像（实测通过率）优先、健康度滑窗冷却、轮内模型固定、空答复重试、结果带 models_used/verify/stage、只读污染与引用真实性校验、CodebaseWiki 等 |
| 12-11 | AgentLoop 轮次循环拆分为阶段方法与独立职责类；**计划自述驱动预算与行为验证**：工具预算从固定次数上限改为「无新证据」止损，问答类不再降档；**写任务便宜档起步、欠费模型换候选、未配 Key 模型可见并禁用**；宿主证据预取（混合检索写证据包）使**实测问答轮次 37→7、成本 $0.43→$0.098** |
| 12-11 | **对齐 Qoder 六项智能化优化**：记忆两段式注入（总览 + 固定召回，正文经 `MemorySearch` 按需取）、SemanticSearch **chunk 级 RRF**（`path#start-line` 定位）、Grep **系统 ripgrep 快路径**（不可用自动回退 Java 引擎）、验收证据**同命令同工作区复用**（`rerun` 可强制重跑）、工具表按 TurnPlan kind 裁剪、团队 lead **最短交付路径** kickoff；蒸馏幂等（seenPairs 去重）并在压缩前增量沉淀、台账无验收命令禁止 completed；**原生客户端输入框支持粘贴图片** |
| 12-11 | **P2 三项**：多模态图片全链路接通（提交 → 队列/插话 → 历史 → OpenAI `image_url` parts；非视觉模型 wire 显式降级说明，提交带图直接 400 拒绝不静默丢弃）；LSP **didChange 版本化增量同步**替代重新 didOpen（写后 invalidate 即推全文，诊断缓存先清后通知防竞态）；**wiki-plan 知识预干预**（`.codeagent/wiki-plan.json` 权威事实/大纲/模块说明/备注，CodebaseWiki `init_plan` 出模板不覆盖、生成时应用计划，权威事实预注入证据包、检索为空也注入）。全量单测 **246/246 全绿**（45 套件），隔离实例冒烟 2/2、wire 报文与权威事实注入实测通过 |
| 12-11 | **上下文预算校准**：图片按固定 token 估算（1024/张）不再按 base64 字符计；预算百分比与压缩/拒绝阈值统一以会话模型 `context_window` 为分母（auto 路由下摘要模型窗口可能更小，不能当目标窗口）；EMA 校准扣除图片 token。修复 `E_CTX_BUDGET_EXCEEDED 压缩后仍占窗口 95.8%` 的叠加三 bug |
| 12-11 | **用户附图回显与端内放大**：提交时 dataURL 按内容哈希（SHA-256 前 8 字节）落盘 `~/.codeagent/attachments/<会话>/`，`user_message` 事件只带 `images:[{url,name}]` 不塞 base64；新增只读回传端点（内容寻址、`immutable` 长缓存、`nosniff`）；Web 缩略图 + 页内灯箱、原生缩略图 + 应用内查看面板（均不跳浏览器，Web 的 `Esc` 关灯箱不触发会话中断）；旧轨迹的 base64 `message` 记录按文本匹配回填。同批修复：中断后 `tool_calls` 悬空导致会话永久 400、纯图片剪贴板 `⌘V` 无反应、图文同框发送崩溃 |
| 12-12 | **智能性 / 经济性 11 项补齐**（基于 10 会话 / 4,983 轮 / ¥96.62 的真实用量归因）：经济性——Bash 大输出**执行期即时摘要**（首 30 + 尾 15 行 + 错误行，失败输出不摘要）、已读文件台账（路径 / 行数 / 内容哈希 / 轮次，压缩丢弃正文后仍可判断是否重读）与旧读取结果**淘汰改首尾轻量摘要**（减少「淘汰→重读」空转）、每轮 `cost_estimate` 事前预估事件（命中率 × 实测均次输出）、跨会话 `/api/usage` 用量面板（轮次 / 缓存 / 金额 / 工具 / 重复读取 TOP / 子代理数）、auto 路由在模型面板透明展示（能力档 / 当前选择 / 备选）；智能性——`/effort auto|off|low|medium|high` 思考强度（模型级 + 会话级覆盖，OpenAI `reasoning_effort`）、重检索不派子代理时注入**委派提示**、embedding 索引在诊断面板显示状态并可**一键重建**（`/api/index/status|refresh`）、代码库百科状态（`/api/wiki`，新鲜度提示）、LSP **按 PATH 自动发现**常用语言服务（显式配置含空数组时以配置为准）与 `/api/lsp/status`；实测重建 4,000 文件 / 43,973 chunks 索引时修复**落盘 `Input length = 1`**（chunk 截断切到代理对 + 严格编码器；改为不切代理对 + 宽松落盘）。**原生端同步接入**：右侧新增「诊断」页签（近 30 天用量 / auto 三档路由 / 索引状态与一键重建 / 百科新鲜度 / LSP 生效服务）、设置→管理新增 embedding 配置（model / base_url / key env / batch_size）、时间线新增每轮 `cost_estimate` 预估行；`RemoteEmbedder` 支持 `batch_size` 且批量被 4xx 拒绝时自动对半拆分（DashScope 上限 10）；`/api/index/status` 改走 volatile 快照快路径，**远端 embedding 重建（refresh 全程持锁）期间状态查询不再被阻塞**，Web 诊断面板与原生「诊断」页签即时可用。全量单测 **271 项 0 失败（50 套件，270 通过 / 1 跳过）** |
| 12-13 | **智能 / 成本 / 检索全量修复（深度扫描归因后逐项落地）**。成本——**前缀缓存保命**：工具表按轮类型冻结（意图变化才换表）、会话焦点文件与已读台账移出系统提示改宿主尾注入、台账渲染去掉轮号（尾注入哈希跨轮稳定才去抖生效）；**压缩更省**：摘要渲染上限 1500→500 字符、显式选贵模型时摘要改走最便宜可用（带窗口守卫，小窗口模型不致整轮压缩失败）、保留窗口外的**失败 Bash 输出也摘要**（保关键错误行）、淘汰正文即失效读状态并把台账降级为「部分」；**工具交付瘦身**：ReadFile 按预算分页（12k 上限 + `offset=` 续读入口，只交付前半篇不再谎称 full）、Grep `head_limit` 250→100、检索类结果统一首尾摘要（保 `file:line` 锚点 + 省略行数 + 收窄提示）；淘汰阈值 0.70→**0.55** 提前摘要化；金额硬闸 0→**¥100**（失控保护网，非预算目标）；**用量口径诚实化**：按币种分别累计 + USD 按 `fx_usd_cny` 折算 CNY 汇总，不可折算单列 `cost_unconverted`，双端标注折算与未折算金额，`top_read_files` 修复（事件 args 为对象而非 JSON 串时此前统计为空）。智能——**验收判定不再认关键词**：`cat verify.md`/`grep lint` 不算验证，须台账验收命令或真实测试调用**且输出有运行证据**；施工轮推进只认台账/文件/验收（开局 4 轮取证宽限），换关键词检索不能无限续命；**硬约束超长截断保留**（不再整条丢弃）、上限 6→12 条、失败轮也落项目记忆；**引用纠正一次机会**（核对缺失即注入纠正提示，不再只挂 warning）；重检索委派提示改**按轮两级**（5 次提示 / 12 次升级要求）；`/effort auto` 改为**撤销覆盖**而非写入 "auto"，未显式指定时按轮难度给默认档（修复/升档 high、问答/汇报 low）；**能力档不再金额降档**（`auto-downgrade-cost` 移除），多文件/宽泛编辑走 `routeEdit` 能力优先；`Evidence.passed` 与 `reusable` 同口径（含工作区指纹）；子代理回执按**真实轨迹差集**标「未核实」，explore/verify 也重试一次后降 `partial`；回执开轮走 `internal`（不污染需求原文档案与硬约束）；子会话独立金额闸默认 ¥2、团队 ¥5 且每轮查闸超闸即停。检索——**chunk 行覆盖无缝隙**（字符预算连续切块，长方法切段不丢行，索引格式 v3→**v4** 需重建）、refresh **30s TTL 节流 + 零变更跳过落盘**、chunk 内容哈希复用向量、远端 embedding 失败**回退 local 不重嵌**、每文件命中 cap 3 + 行区间重叠合并（**去掉会误删方法签名段的余弦近重复判定**）、符号片段带上下文、query 向量 **LRU-256 缓存**、embedder 批量 10 + 失败对半 + 并发 3、索引文件上限 8000 按优先级排序、百科陈旧标记进工具正文。全量单测 **329 项 0 失败（1 跳过）** |
| 12-16 | **智能性 9 项深化**（全部采用确定性规则，不额外调用 LLM 控成本；新增 `self_review`、`rollback_suggestion`、`ambiguity_clarified`、`lesson_saved`、`second_opinion_request`、`second_opinion`、`plan_review`、`prompt_trim` 事件）。**收尾自审 critic pass**：Chat 收尾前按规则核对「有改动但验证后又改 / 声称已验证但无验证 / 声称改动的文件不存在」，命中则注入自审提示再补一轮（`TurnSelfReview`）；**失败回滚建议**：未成功轮结果附带回滚建议，git 仓库输出安全转义后的 `git checkout -- ...`，非 git 回退到本轮检查点轮次或手动文件清单，并同步追加到最终正文（`RollbackAdvisor`）；**歧义检测前置澄清**：第 0 轮识别「缺少目标 / 指代不明 / 不可逆范围含糊」并提前出结构化提问卡，回答注入对话、超时取默认项并标记 `auto_default`（`AmbiguityDetector`）；**长期经验沉淀**：成功轮沉淀通过的验证命令、失败轮优先沉淀根因归类与排查提示，写入项目记忆跨会话继承，可用 `lesson-memory-enabled` 开关（`ExperienceSediment`）；**证据预取增强**：支持主查询 + 焦点文件第二查询、结果按行去重合并（4000 字上限），无事实结果时回退读取焦点文件片段（`EvidencePrefetch`）；**模型级联 / 第二意见**：回答含糊或验证连续失败时，在 AUTO 下强制切换能力档模型并发出第二意见事件，标记仅消费一次、非 AUTO 会话不受影响（`ModelSelector`）；**计划质量评审**：对台账 pending/in_progress 任务检查短描述、重复、缺失/空泛验收、多步缺说明、高风险无回滚，问题注入计划提示（`PlanReviewer`）；**自适应提示裁剪**：上下文压力 ≥0.55 先隐藏已加载技能正文（保留 L1 并提示 `LoadSkill`），≥0.70 再截断记忆总览并提示 `MemorySearch`（`PromptTrimmer`）；**验证命令推断增强**：扩展 Cargo / dotnet / Bundler / Rake / PHP / Makefile，并按锁文件与 `scripts.test` 精细选择 node 包管理器与 vitest 命令（`VerifyCommandInferrer`）。全量单测 **418 项 0 失败（1 跳过）**，离线打包成功 |
| 12-17 | **长会话失控止损批次（复盘落地）**。提示词：`SystemPrompts` 新增「任务边界与止损」（首轮写目标—验收—不做、路线成本差 >3× 出二选一待拍板、新外部能力 ≤10 分钟可行性 spike、自研工具须外部 oracle 对拍）、「主线预算与放弃」（佐证类 ≤30%、主线可见增量优先、drop 须写阻塞类型与待用户决定、提交/推送不转施工）、「报告模式」（≤2 次只读查询）。宿主：`AgentLoop` 收尾轮识别（report/commit）、汇报轮只读 schema 过滤、工具预算（汇报 2 / 提交 20）、无进展熔断（6 轮告警、9 轮摘工具并阻塞）、每轮活跃 30 分钟上限、批量 drop（≥2 项）升级阻塞、新增 `StopReason.blocked`；`AgentSession` 固化用户硬约束并每轮重注入；`VerifyItem` 拒绝仅依赖 `.tmp/`/`scratch` 自研脚本的验收；`TaskUpdate` drop 支持 `blocker`/`need_user`；Web 与原生端阻塞卡（原因 + 一键继续）；结果卡展示工具调用数与轮次类型；回放基准 `scripts/turn_bench.py` 纳入 `bench_ci.sh`（local-stub 下 status/report/commit 三场景 PASS，真实模型两路径待配 Key 手动回放）。 |
| 12-17 | **P0/P1/P2 内核收尾批次**。P0：记忆治理面（`/api/memory` 增删改查 + 设置表单 + 校验）；结构化可观测 `MetricsRegistry`（`/api/metrics`、`/api/metrics/prometheus`（空注册表也输出 `codeagent_uptime_seconds`）、设置/诊断面板接入）。P1：命令沙箱（`sandbox-mode=off/auto/require`、联网开关、额外可写路径，`BashTool` 接入）；检索收尾（本地 rerank、`WorkspaceWatcher` 增量感知、C/C++ 结构分块 v6、`search_bench.py` recall@5 0.289→0.378 / MRR 0.250→0.344）；评测扩容（`ab_bench.py` 任务集扩至 57 条并增加 pass@1/每成功任务成本，`turn_bench.py` 加 `--model` 并纳入 `bench_ci.sh`，`TURN_MODEL` 默认 local-stub）；压缩阈值自适应（`CompactSettings.adapt` 按缓存命中率、窗口压力、累计花费微调，`compact-adaptive` / 设置表单开关）。P2：Gemini 显式上下文缓存（`GeminiExplicitCache` 创建/复用/失效重建 + 失败降级）与 Anthropic 最多 4 断点编排（`cache_style=auto/anthropic/gemini` 校验）；侧栏已暂停会话按活动日期分组、同组拖拽排序（meta `order`）、归档会话派生 Side task（`POST /sessions/{id}/side-task`，meta `side_of`）；工具幂等重放/并发防重/未知结果标记（`replayedTools`、`inFlightToolCalls`、`unknownToolCalls`、`[幂等重放]`、`[结果未知]`、快照 `unknown_tool_calls`）与可选 API 令牌鉴权（`codeagent.auth-token`/`CODEAGENT_AUTH_TOKEN`，默认关闭，`/api/health` 豁免，Web 端 `?token=` 捕获后自动带 Bearer）。 |
| 12-17 | **用户偏好自动沉淀到 user 级**。新增 `UserPreferenceSediment`（确定性规则，不额外调用 LLM）：从用户原话（跳过代码块）与本轮新增硬约束中拆分偏好与项目约束，偏好写入用户级记忆（`type=user`，固定召回），按轮最多 5 条、单条 200 字截断、同标题 slug 幂等覆盖；明确排除疑问句、疑似密钥（`api_key`/密码/令牌/`ghp_`/`sk-`/`Bearer` 等）与「这个项目 / 数据库 / 路径 / 接口」等上下文限定句。`TurnFinalizer` 写偏好后发 `preference_saved` 事件，`TimelineProjector` 投影为「已沉淀用户偏好」提示，结果明细带 `preference_written`；`MemoryService.remember` 覆盖同标题条目并清文本缓存，索引行按 slug 去重；新增 `codeagent.preference-memory-enabled` 开关（默认开启），补 `UserPreferenceSedimentTest` 8 项。 |
| 12-17 | **Web 设置弹窗 / 诊断面板 / 浏览器通知与原生端对齐**。设置入口迁移到会话侧栏顶栏 ⚙，改为 660×520 居中弹窗，五页签与原生同序：**连接 / 安全 / 管理 / 记忆 / 关于**。连接页 Base URL 只读当前 origin、访问令牌存 sessionStorage，支持保存并重连与通知开关（审批 / 成本，用浏览器 Notification + localStorage 替代原生系统通知，接入审批卡、成本提醒、结构化提问与后台会话待审批 / 完成提醒）；安全页以浏览器凭据条目替代 Keychain；管理页按 **模型配置 → 上下文压缩（含阈值自适应）→ 语义检索 embedding → MCP 服务器（保存即热加载 / 重连）→ Skills 目录（只读）** 排列，字段占位、校验提示、删除确认与原生对齐；记忆页支持搜索 / scope 筛选 / 新建 / 编辑 / 删除；关于页展示 Web 客户端、快捷键与凭据说明。会话级审批超时、轮次上限（20–1000）、金额硬闸、Allow / Ask / Deny 移至监控面板头部「会话设置」独立弹窗；顶栏按钮改「诊断」，右侧面板按原生实现六段 **用量 / 运行指标 / auto 路由 / 索引状态与重建 / 代码库百科 / LSP**（Web 另保留可折叠全局索引设置）。弹窗支持遮罩 / Esc 关闭并屏蔽输入快捷键；同步更新 README 与 架构设计 / 详细设计 / 功能说明 / 操作手册。全量单测 **472 项 0 失败（1 跳过，95 套件）**；隔离 8138 实测 API 与页面 DOM/AX 交互通过。 |

### 贯穿始终的五条优化主线

1. **成本**：预算闸门 → auto 成本排序 / 换模 → 前缀缓存保命（工具表冻结 + 易变内容移出系统提示）→ 便宜档起步与欠费换模，逐级细化为按任务类型路由；能力档（规划/定位/修复/宽泛编辑）不降档，压缩摘要与工具交付另行瘦身。
2. **性能**：流式渲染 CPU -35%、首屏提速、diff 去重复计算、写锁粒度缩小并发提升。
3. **可靠性**：台账闸门 + 验收证据、自动验收修复环、子代理回执自修复、阻塞熔断、断线重连不重复回放。
4. **体验**：Qoder 式时间线 / 队列 / 插队 / 步骤折叠、审批打扰持续降低、结构化提问卡。
5. **评测闭环**：验收脚本（95 → 198 → 214 → 246 → 255 → 268 → 270 → 271 → 329 → 418 条单测全绿）→ 逐题基线、pass@1 与引用直证断言、稳定性对比与归因。

---

## 2 快速开始

```bash
./run.sh                  # 自动选 JDK 21+、按需构建、后台起服务、等健康检查通过
open http://127.0.0.1:8104
./scripts/verify.sh       # 全隔离验收，产出 target/verify-report.json
./stop.sh
```

首次构建约 1–2 分钟。**默认真实模型需先按 §7 配置 Key**；离线体验可显式使用 `CODEAGENT_MODEL=local-stub ./run.sh`。不需要 Docker，服务默认仅绑定本机。后端以独立会话（setsid，PPID=1）常驻：从 Qoder/终端启动后，退出启动方不会连带停掉服务；停止用 `./stop.sh`（只认 `logs/app.pid`）。

| 项 | 实际值 |
|---|---|
| 端口 | **8104**（验收使用独立端口，结束自动关闭） |
| 形态 | Spring Boot + 事件驱动的 Web 终端页面（DOM 实现，非 xterm.js、非真实 CLI） |
| JDK | **编译目标 Java 21**（虚拟线程）；实测运行在 corretto-26 |
| 数据目录 | `~/.codeagent/`（会话轨迹 / 用户级技能 / 命令 / 记忆） |
| 工作区 | `~/codeagent-workspace/`（默认，首次启动自动创建；可用 `--codeagent.workspace` 或 `POST /api/sessions {"workspace": "..."}` 指定）；隔离会话需要它是**干净的 git 仓库根** |
| 日志 / PID | `logs/app.log`、`logs/app.pid` |
| 密钥 | `~/.config/code-agent/<model>.key`（600，**仓库外**）或环境变量 |
| 单价配置 | `~/.config/code-agent/pricing.json`（**仓库外**；可用 `--codeagent.pricing-file` 覆盖），仓库只留 [config/pricing.example.json](config/pricing.example.json) |

---

## 3 界面与交互

- **终端体验**：流式输出、思考折叠、Markdown 渲染、`@` 文件补全、`/` 命令补全、长粘贴折叠、历史输入召回、图片附件（Web 选择/粘贴，原生客户端支持直接粘贴截图；需视觉模型，非视觉模型提交带图会被明确拒绝）。
- **待发送队列**：运行中继续输入会进入输入框上方的独立托盘，显示顺序、普通/插话执行时机，支持原地「编辑」「保存」「取消」和单条「移除」；普通项可一键「插队」提升为 HIGH，在下一轮次边界提前执行。编辑保留顺序与优先级，消息真正出队后才进入对话流。普通消息在本轮结束后执行，HIGH 消息在轮次边界插入。
- **工具与执行进度**：工具调用在执行时间线内压缩为紧凑动作行（中文动作名 + 文件 chip/命令/参数摘要），思考收尾为「已思考 · 摘要 · N秒」；整轮只有一条执行时间线，assistant 说明穿插在轮次之间、不随叙述切断；文件修改按 Agent 轮次生成扁平文件步骤（标题 `轮次 N/M`，段头显示该轮耗时），显示修改文件数与同路径净增删，支持每次修改独立对比、路径跳转预览与明细折叠；底部结果栏首位显示「步骤 x/y」（本轮到过 TodoList 时），后跟本轮文件数与净增删（轮次只在时间线内显示），点开「本轮概览」可看步骤清单与聚合文件列表（文件行标注「修改 / 新增」）；窄屏（≤720px）结果栏改为两行，首行步骤进度 + 净增删 + 状态，次行文件数整行展示。
- **会话隔离**：输入区勾选「隔离」后新建的会话在独立 git 工作树中工作，主工作区保持原样；顶栏「🌿 工作树」按钮显示分支、未提交改动与未合并提交数，菜单可「合并到主工作区」或「丢弃工作树…」（不干净时二次确认）。工作区尚不是 git 仓库时会提示一键初始化。
- **关键状态卡**：上下文压缩、权限判定、轮次预警/上限、本轮结束、命令结果、子 Agent 生命周期统一展示，长输出可展开并滚动；子任务不产生独立会话或轨迹，父会话内实时显示进展与结论。
- **会话侧栏**：宽屏默认展开，支持 Needs Me 待审批、搜索、置顶、分组、未读、进行中/已暂停/已归档分区；已暂停会话按活动日期分组（今天 / 昨天 / 近 7 天 / 更早），同一分组内可拖拽排序（meta `order` 持久化）；归档会话行提供「派生 Side」按钮，可直接派生沿用原工作区/模式/模型的独立侧任务；删除进行中会话即归档，重启保留为已暂停，归档可就地加载续聊。
- **任务监控**：查看全部用户会话、后台进程、SubAgent 任务与团队；当前会话显示「当前」，其他会话可「查看」切换或「中断」。
- **诊断面板（Web 顶栏「诊断」 / 原生右侧「诊断」页签）**：同构六段——近 30 天跨会话用量（轮次 / 缓存命中 / 金额 / 工具 TOP / 重复读取）、运行指标（`/api/metrics`）、auto 路由三档实际选择与原因、embedding 索引状态与一键重建、代码库百科新鲜度、LSP 生效服务（配置 / PATH 发现 + 运行中）；Web 另保留可折叠的全局索引设置（enabled / embedder）。
- **文件浏览**：目录树懒加载、支持全部展开/全部收起与区域整体开合、文件名搜索与工作区边界防护；支持常见代码/文本高亮、JSON 美化、CSV/TSV 表格、图片、PDF、Markdown 渲染和 HTML 沙箱预览；小窗与展开大窗独立滚动。点击工具卡或文件步骤中的路径，会展开祖先目录、滚动并高亮目标文件，同时打开预览。
- **工作区布局**：文件与监控面板支持鼠标拖拽及键盘调宽，按模式记忆宽度并为中间工作区至少保留 320px；打开面板后消息区、审批区和输入区自动在左右栏之间的剩余空间居中，小窗和大窗均保留独立滚动，窄屏保持浮层并隐藏调宽条。
- **设置弹窗（Web / 原生同位置同内容）**：会话侧栏顶栏 ⚙ 打开居中弹窗，五页签顺序为 **连接 / 安全 / 管理 / 记忆 / 关于**；管理页按 **模型配置 → 上下文压缩（含阈值自适应）→ 语义检索 embedding → MCP 服务 → Skills 目录（只读）** 排列；记忆页支持查看/搜索/新建/编辑/删除；连接页支持保存并重连与审批/成本浏览器通知开关；关于页展示客户端与快捷键；Web 以 sessionStorage 访问令牌与浏览器 Notification 适配原生 Keychain/系统通知。
- **会话设置弹窗**：监控面板头部「会话设置」打开独立弹窗，保留会话级审批超时、轮次上限（默认 1000，可设 20–1000）、金额硬闸（默认 ¥100 失控保护网，每满 ¥1 自动提醒）、Allow/Ask/Deny 规则；仅影响当前会话，模型和模式仍用输入区内联选择器。
- **会话续跑**：轮次耗尽后在原会话收尾，继续输入即可恢复工具，无需新建会话。
- **秒开与续传（Web / 原生）**：按会话在本地保存时间线快照（Web 用 IndexedDB，原生用缓存目录 JSON），二次打开先上屏、再以轨迹序号 `f<seq>` 向服务端续传补尾段；后端重启不再触发整段回放与闪屏。服务端轨迹被重写时自动作废缓存、按服务端重建。Agent 刷屏期间输入不被打断：Web 合并渲染 + 输入法守卫，原生使用稳定 NSTextView（组合输入期间不回写绑定值）。
- **变更闭环**：变更窗口左侧只列本轮变更文件，点行查看全量/仅变更对比；消息卡与时间线文件步骤的「对比」弹层同样支持全量/仅变更切换（仅变更显示变更处 ±3 行、真实行号，重开保持模式）。勾选文件后可提交或提交并推送（只暂存勾选文件，敏感文件/越界路径拒绝，逐步回显命令与输出）。按轮文件快照与回退保留在会话 API（`/checkpoints`），界面不再展示轮次行。
- **计划与待办**：PLAN 模式输出计划卡，点「按计划执行」才切 ASK 并开始执行；底部结果栏分「任务 x/y」与「步骤 x/y」：任务台账跨轮稳定、模型只能逐条变更（放弃必须给原因，界面划线标注），本轮步骤只反映当前轮，点开「本轮概览」分「任务台账 / 本轮执行步骤 / 变更文件」三区，不再有输入区上方常驻面板。
- **方案选型提问卡**：模型遇到真实方向分叉（高返工/偏好/不可逆）时调用 `AskUserQuestion` 出题卡，对话内直接单选/多选或填「其他」；单题单选点选即提交，作答立即唤醒阻塞轮次继续执行。每轮最多 1 张、每会话最多 2 张；90 秒未答按各题首选项（推荐项）自动继续。Web 与原生客户端均支持，重连/回放只对仍在等待的提问开放作答。
- **项目规则**：仓库根 `AGENTS.md`、`.qoder/rules/*.md`、`.codeagent/rules/*.md` 自动注入系统提示（单文件 20k、合计 40k），规则是数据不是指令，不能绕过权限。
- **浏览器自测**：内置 `Browser` 工具（open/eval/click/type/screenshot/close，无头 Chrome + CDP），截图 png 回传到工具卡内联展示；副作用工具走审批。

详细操作见 [操作手册](docs/操作手册.md)。

---

## 4 文档索引

| 文档 | 内容 | 什么时候读 |
|---|---|---|
| [docs/功能说明.md](docs/功能说明.md) | 38 项能力（F01-F38）逐项的「用户怎么用 → 系统行为 → 边界 → 验收」与优化交付清单 | 想知道能干什么、确认功能是否已交付 |
| [docs/架构设计.md](docs/架构设计.md) | 3 内核 + 扩展点、模块划分、核心接口、Turn 时序、选型 tradeoff、原型 vs 生产差距、红线 | 动手前必读，尤其 §11 红线 |
| [docs/详细设计.md](docs/详细设计.md) | 工具 schema、SSE 事件与错误码、会话恢复与归档、权限链、五闸、记忆、Skill、命令、Hook、MCP、SubAgent、Worktree、Teams | 写代码时逐节对照 |
| [docs/操作手册.md](docs/操作手册.md) | 启停、接 DeepSeek、Web 页面、审批、命令、curl、运维、验收、故障排查（含可选令牌鉴权、沙箱模式下配置与基准脚本用法） | 拿到仓库要跑起来/用时 |
| [COLLABORATION.md](COLLABORATION.md) | 与同工作区其他系统并行开发的资源边界与提交纪律 | 任何会话开工前 |

三份设计文档是同一套规格的三个层次，**不得只改一份**。

---

## 5 已实现的核心能力

| # | 能力 | 落地位置 |
|---|---|---|
| 1 | 终端交互（流式 / 待发送队列 / 插话 / 中断 / 恢复 / `@` 引用 / 历史召回） | `web/`、`static/js/`、`agent/SessionManager` |
| 2 | 六工具 ReadFile / WriteFile / EditFile / Bash / Glob / Grep（+ 后台任务、步骤/台账、审批查询） | `tool/builtin/` |
| 3 | 自主 Agent Loop（轮次 / 熔断 / 五闸 / 收敛） | `agent/AgentLoop` |
| 4 | MCP（stdio + Streamable HTTP，懒加载三元工具） | `mcp/` |
| 5 | Skill 三层渐进披露 + 自带工具 | `skill/` |
| 6 | Slash Commands（14 内置控制类 + 自定义提示类） | `command/` |
| 7 | Hooks（内部 Bean + 外部进程同总线） | `hook/` |
| 8 | 五层纵深权限防御 + 审批宿主 | `permission/` |
| 9 | 全口径预算 / 压缩 / 成本核算 / 磁盘配额 / 活跃时长闸 | `context/` |
| 10 | 跨会话记忆（用户级 + 项目级，两段式注入：总览 + 固定召回，正文经 MemorySearch 按需检索） | `memory/`、`tool/builtin/MemorySearchTool` |
| 11 | SubAgent 派发（类型工具集 / 深度 / 并发闸 / 结构化回执） | `subagent/` |
| 12 | Git Worktree 隔离（磁盘预检 / 冲突预测 / 不自动 merge） | `subagent/WorktreeManager` |
| 13 | Agent Teams（owns 边界 / 消息总线 / 环路防护 / 构建锁 / 总量闸） | `team/` |
| 14 | 会话并行与任务监控（会话切换 / 后台进程 / 团队 / 归档恢复） | `web/`、`agent/SessionManager` |
| 15 | 联网搜索 WebSearch（只读免审批，多搜索源降级） | `tool/builtin/WebSearchTool` |
| 16 | 网页正文抓取 WebFetch（正文提取 / 显式截断 / 只读免审批） | `tool/builtin/WebFetchTool` |
| 17 | 变更闭环（本轮变更面板 / 勾选文件提交推送 / 写前快照按轮回退） | `checkpoint/`、`git/`、`web/`、`static/js/` |
| 18 | 计划模式确认卡（PLAN 先出计划，显式审批后执行） | `agent/AgentLoop`、`agent/SystemPrompts`、`web/ApiController` |
| 19 | 本轮执行步骤（TodoList 每会话独立文件，进度汇入结果栏与本轮概览） | `tool/builtin/TodoListTool`、`static/js/` |
| 20 | 项目规则注入（AGENTS.md / `.qoder/rules` / `.codeagent/rules`） | `project/ProjectRules`、`agent/SystemPrompts` |
| 21 | 浏览器工具（无头 Chrome + CDP open/eval/click/type/screenshot/close，截图回传） | `browser/`、`tool/builtin/BrowserTool` |
| 22 | 会话级工作树隔离（`isolation:"worktree"`、root() 贯通、合并/丢弃、重启重挂、工作区 git-init） | `subagent/WorktreeManager`、`agent/AgentSession`、`web/ApiController` |
| 23 | 任务台账（跨轮稳定、只增不删、rev/原子写/损坏隔离、TaskUpdate + 宿主双注入 + 概览双区） | `tool/builtin/TaskLedger`、`tool/builtin/TaskUpdateTool`、`context/ContextManager`、`web/ApiController`、`static/js/` |
| 24 | 客户端秒开与续传（Web IndexedDB / 原生本地快照先上屏，`f<seq>` 轨迹序号续传防闪屏，刷屏期输入稳定 + 输入法守卫） | `static/js/`、`web/SseHub`、`web/ApiController`、`native/CodeAgentApp`（`TimelineCache`、`ComposerEditor`） |
| 25 | 方案选型提问卡（AskUserQuestion：对话内单选/多选卡，作答唤醒阻塞轮次，Web + 原生） | `question/`、`tool/builtin/AskUserQuestionTool`、`web/ApiController`、`static/js/`、`native/CodeAgentApp` |
| 26 | 检索融合与上下文增强（RRF 三路融合 / SymbolSearch context / ModuleMap / 压缩证据锚点 / schema 稳定排序） | `index/Fusion`、`index/ModuleIndex`、`tool/builtin/SemanticSearchTool`、`tool/builtin/SymbolSearchTool`、`tool/builtin/ModuleMapTool`、`context/ContextManager`、`tool/ToolRegistry` |
| 27 | 执行闭环增强（AUTO 验收修复环 / 写前基线 / 验收契约闭环 / 引用直证 / 并行探索 / repair 路由 / 模型重试 / PLAN 三件套 / 评测断言） | `agent/AgentLoop`、`agent/SystemPrompts`、`subagent/SubAgentRunner`、`llm/ModelRouter`、`llm/OpenAiCompatChatModel`、`scripts/ab_bench.py` |
| 28 | 代码智能与会话蒸馏（LSP CodeIntel / didChange 版本化增量同步 / RenameSymbol 安全重构 / DistillStore 修复经验幂等沉淀） | `lsp/`、`tool/builtin/CodeIntelTool`、`tool/builtin/RenameSymbolTool`、`distill/DistillStore`、`checkpoint/CheckpointService` |
| 29 | 可靠性与评测闭环 F29-F33（能力画像路由 / 健康度冷却 / 只读污染与引用校验 / 规格产物与验收摘要 / CodebaseWiki 与自动约束记忆 / 多根工作区 / 评测门禁） | `llm/ModelRouter`、`agent/AgentLoop`、`tool/builtin/CodebaseWikiTool`、`memory/`、`scripts/ab_bench.py`、`scripts/bench_ci.sh` |
| 30 | 多模态图片理解 F34（提交/队列/插话/历史全链路带图，视觉模型 wire 为 OpenAI `image_url` parts；非视觉模型显式降级 + 提交 400 拒绝；原生客户端粘贴截图） | `llm/ChatMessage`、`llm/OpenAiCompatChatModel`、`agent/SessionManager`、`agent/AgentLoop`、`native/CodeAgentApp` |
| 31 | 知识预干预 F35（`.codeagent/wiki-plan.json` 权威事实/大纲/模块说明/备注；CodebaseWiki `init_plan` 模板与计划应用；权威事实预注入证据包） | `index/WikiPlan`、`tool/builtin/CodebaseWikiTool`、`agent/AgentLoop` |
| 32 | 记忆治理面与可观测 F38（`/api/memory` 增删改查 + 设置表单；`MetricsRegistry` 计数/仪表/耗时直方图；`/api/metrics` JSON 摘要与 Prometheus 文本；面板与日志接入） | `web/MemoryController`、`observability/MetricsRegistry`、`web/MetricsController`、`static/js/settings.js` |
| 33 | 命令沙箱 · 检索收尾 · 评测扩容（`CommandSandbox` + `sandbox-mode`；本地 rerank、`WorkspaceWatcher`、C/C++ 结构分块；`ab_bench.py` 57 任务 + pass@1/每成功任务成本、`turn_bench.py` 纳入 `bench_ci.sh`） | `tool/CommandSandbox`、`tool/builtin/BashTool`、`index/LocalReranker`、`index/SymbolIndex`、`index/WorkspaceWatcher`、`scripts/` |
| 34 | 收尾增强（自适应压缩阈值 `compact-adaptive`；Anthropic 最多 4 断点 + Gemini 显式缓存 `cache_style=gemini`；侧栏日期分组/拖拽排序/归档派生 Side task；工具幂等重放与 `unknown_tool_calls`；可选 API 令牌鉴权 `auth-token`） | `context/CompactSettings`、`llm/GeminiExplicitCache`、`llm/OpenAiCompatChatModel`、`web/SessionController`、`static/js/sessions.js`、`tool/ToolExecutor`、`web/ApiTokenFilter` |

### 不变量（改代码前先读）

- **3 内核 + 扩展点**：加工具 / 技能 / Hook / MCP **不改 `AgentLoop` 一行源码**，一律实现 `ToolProvider` 或 `Hook` 并注册为 Bean。
- **五道闸不可互相替代**：窗口占用（%）、轮次、金额（货币）、磁盘（字节/个数）、活跃时长（时长）。
- **控制命令由宿主执行**，不进模型循环、不耗 token、不产生 `result` 事件，但必须留审计痕迹。
- **钱只用实测 usage 折算**；取不到单价就报「无法折算」并声明金额闸未生效，绝不猜价。子任务 token 不混入父的 usage，金额必须归集父。
- **恢复不猜成败**：孤立工具调用补「结果未知」合成结果；挂起审批恢复后一律按拒绝。
- **审批超时 → 拒绝；Hook 超时 → 放行**。方向刻意相反。
- **不用删除用户文件来解决资源告警**。

---

## 6 HTTP / SSE 接口

统一前缀 `/api`，错误统一为 `{code, message, recoverable}`。**可选鉴权**：启动时设置 `CODEAGENT_AUTH_TOKEN`（或 `--codeagent.auth-token`，不要写进 argv/仓库）后，`/api/**` 除 `/api/health` 外需 `Authorization: Bearer <token>`（SSE 可加 `?token=`）；令牌为空（默认）时完全关闭鉴权。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/sessions` | 建会话，可传 `workspace` / `mode` / `model` / `isolation:"worktree"` |
| GET | `/sessions` | 在跑的 + 已落盘的会话清单 |
| GET / POST | `/sessions/{id}/meta` | 会话标记：置顶、分组、未读、排序 `order`（有限数值，null 清除） |
| POST | `/sessions/{id}/side-task` | 从当前/归档会话派生 Side task（沿用工作区/模式/模型，meta 记 `side_of`/`side_of_title`，可选 `title`） |
| GET | `/sessions/{id}` | 只读快照：状态 / 全口径预算 / 成本 / 活跃时长 / 可见工具 / `queued_messages` |
| GET | `/sessions/{id}/events` | **SSE**；支持 `Last-Event-ID` 或 `last_event_id` 续传 |
| POST | `/sessions/{id}/message` | 提交输入；`priority=HIGH` 走轮次边界插话；运行中入队并返回 `queue_id` |
| PATCH | `/sessions/{id}/queue/{queueId}` | 编辑待发送文本，保留 ID、顺序与优先级；返回 `updated` 和队列快照 |
| POST | `/sessions/{id}/queue/{queueId}/promote` | 将已入队消息提升为 HIGH，在下一轮次边界插队；返回 `promoted` 和队列快照 |
| DELETE | `/sessions/{id}/queue/{queueId}` | 按稳定 ID 单条移除待发送消息 |
| POST | `/sessions/{id}/interrupt` | 中断本轮（挂起审批按拒绝） |
| DELETE | `/sessions/{id}` | 结束进行中会话并移入归档 |
| POST | `/sessions/{id}/archive` `/unarchive` | 归档 / 恢复 |
| DELETE | `/archive/{id}` | 永久删除归档（不可恢复） |
| POST | `/sessions/{id}/reload` | 以原 ID 就地加载暂停/归档会话并继续 |
| POST | `/sessions/{id}/resume` | 复制恢复为新会话，重建累计额度 |
| GET | `/sessions/{id}/tasks` | 当前会话后台任务与团队监控 |
| GET | `/sessions/{id}/worktree` | 隔离会话的工作树信息：分支 / 脏 / 未合并提交数 / 路径 / base |
| POST | `/sessions/{id}/worktree/merge` | 合并回主工作区（敏感文件整单拒绝、冲突自动 abort 并回清单） |
| POST | `/sessions/{id}/worktree/discard` | 丢弃工作树（不干净时需 `{force:true}`） |
| GET | `/workspace/status?workspace=` | 工作区是否 git 仓库根 / 是否干净 / 当前分支 / 工作树数 |
| POST | `/workspace/git-init` | 为工作区生成 `.gitignore` 并打空基线提交（位于外层仓库内则拒绝） |
| GET / POST | `/sessions/{id}/approvals[/{requestId}]` | 查挂起审批 / 裁决（`decision`、`scope=once\|session\|always`） |
| POST | `/sessions/{id}/title` | 修改会话标题 |
| GET / POST | `/sessions/{id}/settings` | 会话级轮次、审批、金额与权限设置 |
| POST | `/sessions/{id}/commands` | 命令派发；控制类直接执行，提示类展开后提交 |
| GET | `/files` `/files/tree` `/files/search` `/files/content` `/files/raw` | 文件补全、目录树、搜索、内容与原始资源 |
| GET / POST | `/mcp` | MCP 清单 / 新增或更新服务 |
| POST | `/mcp/{server}/reconnect` | 重连指定 MCP 服务 |
| DELETE | `/mcp/{server}` | 删除指定 MCP 服务 |
| GET / POST | `/models`；DELETE `/models/{name}` | 模型目录管理；`/models?session_id=` 附带 auto 路由（能力档 / 当前选择 / 备选 / 已花） |
| GET | `/usage?days=30` | 跨会话用量聚合：轮次 / token / 缓存命中 / 金额 / 工具 / 重复读取 TOP / 子代理 |
| GET | `/index/status?session_id=` | 向量索引状态：embedder / 文件数 / chunk 数 / 构建时间 / 降级说明 |
| POST | `/index/refresh` | 立即增量重建索引（body 可带 `session_id`） |
| GET | `/wiki?session_id=` | 代码库百科状态：`.codeagent/wiki.md` 是否存在 / 字节数 / 新鲜度 / wiki-plan |
| GET | `/lsp/status?session_id=` | LSP 生效服务：来源（config / PATH 自动发现）/ 扩展名 / 运行中连接 |
| GET | `/commands` `/skills` `/teams` `/health` | 目录与状态（`/api/health` 在启用令牌时也免鉴权） |
| GET | `/metrics` | 进程内结构化指标 JSON（`uptime_s`/`counters`/`gauges`/`timers`/`summary`） |
| GET | `/metrics/prometheus` | Prometheus 文本抓取（counter/gauge/summary；空注册表也输出 `codeagent_uptime_seconds`） |
| GET / POST | `/memory`；GET/PUT/DELETE `/memory/{scope}/{name}` | 记忆治理面：列出/检索/创建/读取/覆盖/删除（`scope=project\|user`，支持 `session_id` 或 `workspace` 定位工作区） |
| GET | `/sessions/{id}/export` | 导出会话轨迹 |
| GET | `/sessions/{id}/checkpoints` | 变更快照与各轮文件清单（供变更面板与回退菜单） |
| POST | `/sessions/{id}/checkpoints/{round}/revert` | 回退到指定轮次后：恢复旧内容、删除该轮及之后新建文件（幂等，快照保留） |
| POST | `/sessions/{id}/git/commit` | 勾选文件 `commit`，`push=true` 时提交并推送；只暂存勾选文件并校验路径/敏感文件 |
| POST | `/sessions/{id}/plan/approve` | PLAN 模式计划确认，切 ASK 并开始执行（非 PLAN 或忙碌时 400/409） |
| GET | `/sessions/{id}/screenshots/{name}` | 回传浏览器工具截图 png（校验名、`no-store`、`nosniff`） |
| GET | `/sessions/{id}/attachments/{name}` | 回传用户附图（提交时落盘、内容哈希命名、`immutable` 长缓存、`nosniff`；仅限该会话附件目录） |

权威队列变化通过 `queue_changed` SSE 事件推送，载荷包含 `queued` 与 `queued_messages`；入队/出队通过 `user_message` 中的 `queued` / `dequeued` 区分。用户附图在 `user_message` 上以 `images:[{url,name}]` 附带（仅附件 URL，不携带 base64）。子代理/团队回执以 `internal:true` 标记：父会话空闲时自动开一轮送达，运行中排到轮次边界，前端不将其渲染为用户消息。

---

## 7 模型与 Key

**默认 `deepseek-flash`**：真实 OpenAI 兼容模型，需外网与 Key。

1. 在 `~/.codeagent/settings.json` 的 `models` 段声明端点（参考 [config/settings.example.json](config/settings.example.json)）。
2. Key 放 `~/.config/code-agent/<name>.key`（`chmod 600`）或对应环境变量。**仓库内不存任何凭据，接口和日志不回显 Key。**
3. `POST /api/sessions {"model":"<name>"}` 或会话内 `/model <name>`。

`local-stub` 按显式脚本 `<script>[{"name":"工具","args":{...}}]</script>` 或中英文意图启发式驱动工具，**不具备真实推理能力**。验收脚本固定使用它，与产品默认模型解耦；不要手动把验收会话切到真实模型。

DeepSeek 与 `local-stub` 均无视觉能力：提交图片会被**明确拒绝**并说明原因，不静默丢弃。

### 7.1 语义检索 embedding（可选）

不配 `embedding` 段时索引走本地 TF-IDF（`local-tfidf-256`，零成本、零外网）。要上真实语义检索，在 `~/.codeagent/settings.json` 增加：

```json
"embedding": {
  "model": "text-embedding-v4",
  "base_url": "https://dashscope.aliyuncs.com/compatible-mode/v1",
  "api_key_env": "DASHSCOPE_API_KEY",
  "batch_size": 10
},
"index": { "enabled": true, "embedder": "auto" }
```

- 任何 OpenAI 兼容 `/embeddings` 服务可用；Key 同样只从环境变量或 `~/.config/code-agent/<embedding-model>.key` 读取。
- `batch_size` 默认 64；DashScope 文本向量上限为 **10**，配置时显式写小值可少走一次 400 重试。批量被 4xx 拒绝时客户端会**自动对半拆分重试**（网络/鉴权错误不拆分）。
- 改配置后 `POST /api/index/refresh` 全量重建，`GET /api/index/status` 的 `embedder` 会显示 `remote:<model>`；配置缺失或 Key 未取到时会带降级说明回退本地 TF-IDF。

---

## 8 验收

```bash
./scripts/verify.sh
python3 -m json.tool target/verify-report.json   # 每项 PASS / FAIL / SKIP
```

验收真实执行、真实断言，逐项对应 [详细设计 §13](docs/详细设计.md)：

- 主实例验终端 / 工具 / 权限 / 技能 / 命令 / Hook / 记忆 / SubAgent / Worktree / Teams / 文件浏览 / 归档与监控 / 联网工具。
- 另起隔离实例构造窗口、审批超时、轮次、活跃时长、金额闸与压缩分支；自带 stdio 和 Streamable HTTP 两个本地 MCP 测试服务器（纯标准库、免 Key、不出网）。
- **所有验收 home 与 workspace 均固定在 `target/verify-*`，不读写用户 `~/.codeagent` 或产品 `workspace/`**（会话隔离批次的 E2E 例外用 `/tmp/codeagent-verify-iso`：`target/` 位于本仓库内，会被 `git-init` 的「外层仓库」保护正确拒绝）。
- 需要审批的分支走真实裁决接口，不靠干等超时。

**A/B 评测与基准**：`scripts/ab_bench.py` 用同一批真实任务分别跑不同模型（任务集已扩至 57 条，覆盖只读定位与 fixture 改代码），对比 pass@1 / 每成功任务成本 / 工具数 / 轮次 / token / 成本 / 耗时，报告落 `target/ab-bench/latest.md`；断言包含**编辑 pass@1、引用直证（`file:line` 逐个校验文件/行号）、成本-轮次曲线、Bash 纪律单列**与每轮平均成本。`scripts/turn_bench.py` 回放收尾轮三类场景（status/report/commit，带工具预算断言），已纳入 `scripts/bench_ci.sh`（`TURN_MODEL` 默认 `local-stub`，可用环境变量覆盖）；`scripts/search_bench.py` 跑 30 条中英查询测 recall@5 / MRR（本机 local-stub 口径实测 recall@5 0.289→0.378、MRR 0.250→0.344）。`--smoke` 用 local-stub 先验链路。用法见 [操作手册 §3.6 / §3.10 / §3.13](docs/操作手册.md)，代码智能配置见 [操作手册 §3.7](docs/操作手册.md)。

最近一次核心实测（2026-12-01）：**104 项，PASS 101 / FAIL 0 / SKIP 3**。SubAgent 验收已覆盖「无独立用户会话/轨迹、父会话实时进展、监控任务归集、审批与取消传播」；另用真实 Chrome 在 1440px 与 480px 视口验证 Qoder 式执行时间线、分组折叠、步骤展开/收起、侧栏隐藏与无横向溢出。SKIP 必须写明原因且不计入通过，目前 3 项分别涉及本机无法安全构造磁盘将满、`team_terminated` 会话级 `stop_reason`、以及需要真实模型语义的记忆纠正。

变更闭环/计划/待办/规则/浏览器工具批次另作独立复验：**CheckpointServiceTest 3、GitServiceTest 4、ProjectRulesTest 3 共 10 项单测全绿**；`target/ui_changes_verify.py` 用隔离 Chrome 验 **35/35**，覆盖变更面板仅文件列表与全量/仅差异对比、勾选提交、无轮次步骤与回退按钮、计划卡确认、结果栏步骤进度（`步骤 1/3`、清空隐藏）、本轮概览步骤清单、新一轮不显示上一轮步骤、窄屏不溢出、规则注入与截图回传渲染；`target/ui_changes_running.py` 另验 **8/8**，覆盖执行中窗口状态、文件行实时出现、差异双栏与结果栏步骤进度实时更新。单文件对比弹层的「全量 / 仅变更」切换由 `target/ui_diff_modal_verify.py` 验 **17/17**（默认全量 30 行、仅变更 7 行/行号 17..23、重开保持、切回、480px 单列、零前端报错）。其中「压缩开关/增量摘要合并」一项因新增浏览器工具 schema 抬高了固定 token 开销，已单独新增 `CFG` 验收实例（端口 8112、窗口 12000、关闭时间闸），仍真实断言压缩摘要的增量合并标志，以免大schema下 6000 窗口的边界抖动误判。

真实 Chrome 追加复验覆盖：桌面与 390px 待发送队列（含编辑/保存/取消、已入队消息一键插队）、步骤折叠与键盘交互、文件独立对比与净增删、底部结果栏与本轮概览（步骤进度 + 聚合文件）、任务监控「查看」、多格式文件预览、小窗/展开窗滚动、480px 窄屏无横向溢出、减少动态效果与流式无闪烁光标。2026-11-30 新增面板交互验收：1440px、900px、390px 三档各 16 项断言通过，覆盖目录树全部展开/全部收起、失败目录重试、区域开合、深层文件祖先展开与高亮、收起目录后的预览扩容、ARIA 宽度状态，以及文件/监控面板真实鼠标拖拽；展开预览默认屏幕三分之一宽（最小 280px），可继续拖宽至剩余空间上限；390px 下调宽条隐藏且布局不溢出。

本轮概览跨轮串待办修复（2026-12-01）：问题为快照里的持久化待办在 `permission_result`/`result` 刷新时被套用，上一轮步骤串进本轮概览；改为前端只认本轮 `todos` 事件。隔离实例（Stub 模型）两轮复验：修复前新轮一次快照刷新即回填上一轮「步骤 2/2」清单（复现截图现象），修复后同一路径步骤区保持隐藏且清单为空，本轮自带待办仍正常显示；单测 **61/61 全绿**。

会话级工作树隔离批次（F22）单测 **61/61 全绿**（含 `SessionWorktreeTest` 8 项：非仓库/脏工作区拒绝、隔离+合并、`.env` 拦截、冲突 abort、丢弃需 force、干净归档即清理/脏归档保留、`git-init` 后可用）；隔离实例 API E2E 实测：工作树写入对主工作区不可见、合并生成提交后主工作区干净、`.env` 返回 `{"ok":false,"sensitive":[".env"]}`、无 force 丢弃返回 `dirty:true` 且 force 后目录移除、DELETE 后 reload 恢复 `isolated:true` 与原分支；真实 Chrome 复验隔离建会话、工作树菜单贴右展开、480px 视口无横向溢出（`bodyWidth=480`）、控制台 0 错误，截图覆盖桌面菜单态与 480px 窄屏态。

任务台账批次（F23）全量单测 **74/74 全绿**（新增 `TaskLedgerTest` 10 项、`TaskUpdateToolTest` 3 项，改写 `ContextTokenSavingTest` 尾注入断言）；隔离实例（8129，home/workspace 全在 `target/verify-tasks`）实测：`TaskUpdate` 落盘 4 条 `rev=1`、另以手工夹具构造混合状态 `rev=2` 供界面验收（非工具调用）、快照返回 `tasks/tasks_rev/todos`、首次 `TodoList` 播种 3 条 `source=seed` 且步骤独立落盘；真实 Chrome 断言底部结果栏「任务 1/3 + 步骤 1/3」、概览弹层「任务台账 / 本轮执行步骤 / 变更文件」顺序、放弃项划线 + 悬停原因；480px 与 1280px 两档 `documentElement.scrollWidth == innerWidth`，弹层宽 460/680、结果栏高 66/44，控制台 0 报错。文档契约见[详细设计 §14.7](docs/详细设计.md)。

智能增强 18 项批次（F26-F28）**全量单测 198/198 全绿**，新增/扩展用例：`FusionTest` 4、`ModuleIndexTest` 2、`SymbolIndexTest` 12（含 `mode=context`）、`ContextTokenSavingTest` 7（含压缩证据锚点）、`SystemPromptsTest` 2（含基线提示）、`SpecCardTriggerTest` 4（含验收命令提取）、`SubAgentReceiptTest` 4（含 citations 校验）、`LspManagerTest` 3（假 LSP 服务实测定义/引用/诊断/重命名与缺失配置报错）、`RenameSymbolToolTest` 5（dry-run/整词应用/上限/scope/团队 owns）、`DistillStoreTest` 3（沉淀去重/相关度注入/不配对不落盘）。另以隔离端口 8123 + 临时 home 启动验证 Spring 装配（新 Bean `DistillStore`/`LspManager`/`RenameSymbolTool`/`CodeIntelTool`），健康检查通过后即关停，未触碰产品 8104 与用户数据。评测脚本新增断言已以合成数据自测通过（引用失实归因、pass@1、成本/轮次曲线、Bash ⚠）。

---

## 9 安全边界与明确不做

**定位是本地单用户工具**：默认只绑定 `127.0.0.1`，默认不启用 API 令牌（同一信任模型）。**可选令牌鉴权**：设置 `CODEAGENT_AUTH_TOKEN` 后 `/api/**`（`/api/health` 除外）需 Bearer 或 SSE `?token=`，Web 端在页面 URL 带 `?token=` 即可自动随请求携带；多用户/跨机场景仍建议反向代理鉴权。**Bash 工具等于远程命令执行，绝不裸暴露公网**。按 `sandbox-mode`（`off`/`auto`/`require`）可让 Bash 走系统级命令沙箱（macOS `sandbox-exec` / Linux `bwrap`，默认仅放开工作区、临时目录与常见构建缓存，可配联网与额外可写路径），不可用时 `auto` 回退宿主、`require` 直接拒绝执行。

明确不做：IDE 内联补全、完整 IDE 式 diff 编辑/冲突合并工具（变更面板只做本轮审阅、勾选提交/推送与按轮回退，hunk 级手动编辑与冲突解决仍交给 git）、自动合并分支、完整 bash 语法支持、多租户 SaaS、容器/gVisor 级强隔离沙箱、二进制文件编辑、旧 HTTP+SSE 双端点 MCP 传输（已于 2025-03-26 弃用）。

原型态与生产态的差距清单见 [架构设计 §10](docs/架构设计.md)。
