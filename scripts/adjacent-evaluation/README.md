# 邻片、超长回读与模型关系建议的固定证据对照

`compare.py` 提供可执行的独立远端模型诊断，不需要数据库或 Embedding。输入已冻结为相同种子和邻片，不测新一轮检索排名；分页采用组件重放，不调用 Java V87 或真实 Graph capability。**这不等于真实 Java + LangGraph 端到端验收，也不等于生产零模型关系规则的效果。**

运行三种条件：

| 条件 | 行为 |
| --- | --- |
| direct | 按预算整组交付邻片，超限组省略并标记未完成 |
| readback | 同一超限组经目录和文本页读取，完整恢复后交付；页预算不足时不冒充完整 |
| readback_relation | 同 readback，再用真实模型给出关系建议；默认观察不删，实验 apply 才应用合法的明确无关建议 |

源码来源、问题、顺序、输入窗口、输出预算、生成总预算和读取预算三组一致。关系调用计入生成预算，不免费追加。评分在所有回答/关系判断结束后才读取独立金标，使用单独 judge 配置；评分预算与生成预算分列。缺少身份绑定或配置时失败，不使用 fixture 模型替代真实结果。

使用方法见[远端执行说明](../../docs/operations/remote-adjacent-evaluation.md)。离线测试：

```sh
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/adjacent-evaluation -p 'test_*.py' -v
```

`fixtures/boundary-v1/` 有 10 个作者编写的 DRAFT 场景，包括低词面相关例外、前提、否定、范围、版本、冲突、阈值、Unicode、跨页和正文注入。`sources.jsonl` 只有问题/来源/位置；`gold.jsonl` 单独存必要来源、无关来源和参考事实。两者均由 identity.json 哈希绑定，生成脚本是 `build_fixture.py`。这些是公开的合成诊断数据，未完成独立人工审查，不应估计生产准确率。

原文位置使用 Python Unicode code point，目录每组一页、文本默认 1024 code points。完整页范围及摘要写入结果，不能将这些本地重放页称为数据库实际保存的游标。运行脚本不读取金标选择证据，也不把 `requiredIds` 或参考答案交给关系模型。

真实 Graph 桥接按首个意图的输入预算冻结不超过2048 code points的页大小，目录JSON也按文本分页；它与本诊断的一组目录/固定1024正文重放不相同。生产 required 组的覆盖门禁、重复内联读取成本须在真实 B 单独验收。

新冻结真实证据可按同一 source schema 导出到独立目录，分别准备独立 scorer 金标和身份文件，通过 `--dataset` 指定。必须先由独立人员核查位置、种子和邻片，不把模型关系判断当金标。重复运行按 scenarioGroupId 聚类；所有失败保留分母。任何必要信息误删建议均阻断启用实际模型过滤，即使其他样本平均指标更好。


2026-12-07：角色输出额度、摘要字符约束、回答预算预留及真实 Java＋LangGraph 验收见[固定说明](../../docs/operations/remote-budget-and-e2e-validation.md)。两个脚本依赖仓库 `scripts/evaluation_budget.py`，不要仅复制单个入口；manifest 记录共享实现哈希。旧参数 `--output-tokens` 仍作为未指定角色的回退，新比较使用独立新批次。
