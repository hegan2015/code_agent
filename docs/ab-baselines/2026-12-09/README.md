# A/B 基线 2026-12-09（全量 28 任务 × 2 模型）

- 入口：`python3 scripts/ab_bench.py --suite all`（隔离实例 http://127.0.0.1:8114）
- 模型：deepseek-flash / deepseek-v4-pro
- 原始结果：run-20261209-224518.json；摘要：latest.md；运行日志：run-all.log

## 结果摘要

| 指标 | deepseek-flash | deepseek-v4-pro |
|---|---|---|
| 通过率 | 18/28 | 16/28 |
| 平均工具数 | 6.9 | 5.2 |
| 平均轮次 | 5.4 | 4.1 |
| 平均输入 token | 51,157 | 40,079 |
| 平均输出 token | 1,183 | 1,105 |
| 平均成本 | 0.0280 | 0.1156 |
| 平均耗时(s) | 8.6 | 14.5 |

## 口径说明（重要）

本次运行期间正在并行修改源码，导致 v4-pro 后半段 8 个 locate 任务的
「仓库工作区在只读任务后被改动」检查被污染（slash/file-index/symbol-index/
team/prompts/hooks/checkpoint/api）。这些任务仅因此项失败，mentions 命中
检查已通过，可作为质量口径下的有效样本：v4-pro 调整后为 24/28。

另一类失败「只读任务出现写/执行工具：Bash」是模型在 locate 任务中主动调
Bash（如 git/gradle 查询），属于行为口径失败，真实反映两个模型的收敛差异。

后续改动对比应以「mentions 命中 + 工具数/轮次/token」为主，工作区不变
检查需在代码树静止时重跑。
