# 检索质量基线（2026-12-09）

`scripts/search_bench.py` 首次基线。实例：隔离 8114 + `local-stub` 模型 + 临时 `codeagent.home`，只读会话，每条查询仅调一次 `SemanticSearch(max_results=5)`。

## 口径

- 语料：仓库复制到 `target/search-bench/corpus`，排除 `scripts/`、`docs/ab-baselines/`、`docs/search-baselines/`、`target/`、`.git/` 等。排除测量脚本与历史基准产物，避免脚本内嵌的 query 原文/期望路径形成"作弊命中"（未排除时 recall@5 仅 0.722、MRR 0.445，且 `scripts/search_bench.py` 频繁挤占 Top5）。
- Embedder：离线 `local-tfidf-256`（256 维 hashing + IDF），**不代表远程 embedding 的上限**。
- 指标：recall@5（期望文件集合在前 5 条命中的比例）与 MRR（首个命中位次倒数）；期望含多文件时按集合算。

## 结果

| 版本 | 平均 recall@5 | 平均 MRR |
|---|---|---|
| 干净语料 + 32 对同义词 | 0.822 | 0.593 |
| 干净语料 + 38 对同义词（新增 派发/并发/汇总/成员/终止/启动） | **0.889** | **0.659** |

同义词扩展后 `subagent`、`team`、`mcp`、`budget`、`hooks` 由 MISS 转为命中；剩余 PART 基本都是"多期望文件只命中其一"的语料粒度问题（如 `ModelCatalog`、`PricingTable`）。

明细：[run-clean-corpus.json](run-clean-corpus.json)（38 对版本）· [report.md](report.md)

## 复现

```bash
python3 scripts/search_bench.py --base http://127.0.0.1:8114 --min-recall 0.85
```

可用 `--in-place` 直接检索当前仓库（含测量脚本），仅用于对比。
