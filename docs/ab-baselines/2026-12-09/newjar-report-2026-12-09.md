# 新 jar A/B 评测报告（2026-12-09 23:12 轮）

## 运行信息

| 项 | 值 |
| --- | --- |
| 被测实例 | `127.0.0.1:8114`，fat jar 构建于 23:10，含本批全部改动 |
| 任务集 | 24 locate + 4 edit，`--repeat 1` |
| 模型 | `deepseek-flash`、`deepseek-v4-pro` |
| 完成度 | 54/56 行；进程被后台任务 10 分钟上限终止，未生成 JSON |
| 缺失 | v4-pro 的 `python-area`、`java-rename` 两个编辑任务 |
| 原始日志 | [raw-newjar-20261209-2312.log](raw-newjar-20261209-2312.log) |
| 对照基线 | [run-all.log](run-all.log)（22:45，旧 jar） |

## 有效性判定

1. **v4-pro 的 24 条 locate 全部不可用**：统一被判「仓库工作区在只读任务后被改动」。污染源是运行期间的一次 `git commit`——旧版脚本整轮只取一次 `git status` 基线（run 开始时），提交后所有后续任务与陈旧快照比对必然不一致。该消息**不代表模型违规**。
2. **旧基线也受同一缺陷影响**：22:45 轮 v4-pro 有 8 条 locate 仅因此消息判负（`slash`、`file-index`、`symbol-index`、`team`、`prompts`、`hooks`、`checkpoint`、`api`），旧基线的 pro 数据同样不完整。
3. **已修复**：`scripts/ab_bench.py` 改为每题开始时自取基线、任务结束后再比对，外部并发改动不再污染后续任务。
4. **剔除污染后仍然真实的失败**：
   - v4-pro：`persistence`、`memory` 在只读任务中使用了 Bash；`session-state` 未定位到 `AgentSession.java`。
   - deepseek-flash：8 条失败全部为「只读任务出现写/执行工具：Bash」，与旧基线同口径（评测预算规则：locate 任务禁止 Bash）。

## deepseek-flash：新旧 jar 对比（数据有效）

| 指标 | 旧 jar（22:45） | 新 jar（23:12） |
| --- | --- | --- |
| locate 通过 | 18/28 | 20/28 |
| 中位工具数 | 6 | 6 |
| 中位轮次 | 5 | 4.5 |
| 平均耗时 | 8.6s | 8.4s |
| 总耗时 | 240s | 236s |
| 编辑任务 | 4/4 | 4/4 |

逐项变化（含采样抖动，单项翻转不构成因果证据）：

- 新增通过：`agent-loop`、`persistence`、`budget`、`symbol-index`
- 新增失败：`cost`、`hooks`（均为只读任务用了 Bash）
- 编辑任务耗时：23.5/5.6/7.9/8.6s → 14.9/12.7/11.3/18.4s（全过；`java-rename` 增加含规格卡确认与调用点同步）

## deepseek-v4-pro：只能部分评估

| 数据 | 结论 |
| --- | --- |
| 旧 jar 有效子集 | 12/24 locate 通过（另 8 条不可知、4 条真实失败）、4/4 edit 通过 |
| 新 jar | 2/2 已跑编辑任务通过（`java-off-by-one` 12.3s、`java-null-guard` 10.7s，工具 6/5 次） |
| locate | 24 条全部被污染，无法对比 |

结论：pro 的新旧对比本轮无法给出，需在**无提交、无落盘的静默窗口**用修复后的脚本重跑（建议 `--models deepseek-v4-pro --repeat 2` 同时看稳定性）。

## 交互修复验证

- **规格确认卡**：首轮实测 `java-rename` 触发 `question_ask` 后无人作答，卡满 30 分钟默认超时；评测客户端补自动作答（每题取第一个选项）后，同一任务 18.4s 完成并通过。
- **失败归因**：新 jar flash 的 8 条失败 100% 为「只读任务用 Bash」，无「未收到 result」「工具超预算」「提前中止」「只读污染」。
- **稳定性表**：`--repeat 1` 不适用。

## 运行层发现

- 后台 Bash 任务默认 10 分钟上限会截断 `--suite all`（本机两模型全量约需 12–15 分钟）。下次用 `nohup` 或显式调大 background timeout。
- 进程被截断时不写 `target/ab-bench/<ts>.json`，只能从行日志出数，缺 token/cost；本次因此没有新 jar 的成本对比数据。

## 建议

1. pro 重跑安排在静默窗口，之后把新 JSON 与旧 JSON 一起归档，补全 token/cost 对比。
2. 本报告基于只读行日志生成，`target/ab-bench` 无对应 JSON，请勿把本报告当作完整基线。
