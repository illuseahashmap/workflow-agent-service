# 固定证据压缩诊断

`paired.py` 是远端 A-primary 诊断入口：在相同证据上比较不压缩、一次摘要、连续三次摘要。它不运行生产 Java/LangGraph，不代表端到端验收。

完整执行顺序、配置、邻片四组对照、预算及真实 B 验收见 [远端执行手册](../../docs/operations/remote-memory-evaluation.md)。默认不调用模型；只有显式 `--live` 才调用外部配置的回答和评分模型。当前不支持断点续跑。

```sh
uv run --project agent-runtime-langgraph python scripts/memory-evaluation/paired.py --help
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/memory-evaluation -p 'test_*.py' -v
```

离线测试使用 mock，不发送网络请求。真实模型返回的合法来源 ID 仍不等于语义受支持，必须检查评分结果与人工复核。LONG_CONTEXT 分层、聚类区间、失败分母和已报告 token 用量均须原样回传。

固定正式名单为 `selection-dev-60-v1.json`：60 个独立场景、10 域各 6 题、21 个既有 EXCEPTION 标签。通过 `--case-ids` 使用；此时 `--limit` 不截断。名单严格绑定 split、问题文件及知识快照，其 hash 写入 manifest。名单只含 ID/分层/身份，不含答案或证据；仍为 DRAFT、非盲测，独立人工复核待完成。


2026-12-07：角色输出额度、摘要字符约束、回答预算预留及真实 Java＋LangGraph 验收见[固定说明](../../docs/operations/remote-budget-and-e2e-validation.md)。两个脚本依赖仓库 `scripts/evaluation_budget.py`，不要仅复制单个入口；manifest 记录共享实现哈希。旧参数 `--output-tokens` 仍作为未指定角色的回退，新比较使用独立新批次。
