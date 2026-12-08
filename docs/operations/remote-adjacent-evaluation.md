# 超长邻片与关系建议：远端可执行诊断

2026-12-07：重跑前先读[输出预算修复与 Java＋LangGraph 完整链路验收](remote-budget-and-e2e-validation.md)。新批次采用独立角色输出上限，历史结果保留。

日期：2026-12-04。接续[统一验收入口](remote-memory-evaluation.md)和[下一步方案](../architecture/adjacent-evidence-followup-20261204.md)。本机仅执行无网络 mock 测试与准备模式，不调用真实模型。远端之前观察到邻片改善交付覆盖，但回答收益较小；本诊断不预先认定原因是噪声，也不掩盖前轮摘要预算失败。

## 对照边界

新脚本运行 direct、readback、readback_relation 三条件。固定同一批问题、种子/邻片原文和顺序，前两组不调用关系模型；第三组真实调用模型做关系建议。它是**固定证据组件诊断**，不是新检索准确率评测；页读取在本地组件重放，不能证明 V87 鉴权、数据库容量、失租或恢复正确。

生产第一阶段采用 Java 零模型保守规则，默认观察；本脚本第三组是另一个**模型关系建议实验**，两者不能混报。`--relation-mode observe` 不实际删片，只记录会删什么、是否误删必要条件；`--relation-mode apply` 仅在本实验中应用合法的明确无关建议，绝不修改线上配置。默认先观察，任何必要例外/条件误删建议都会使报告 `filterEnablement=BLOCKED`。零误删也只得到 `NOT_AUTHORIZED_BY_DIAGNOSTIC`，不能自动批准生产启用。

## 配置与准备

更新并记录集成分支提交，运行 `uv sync --project agent-runtime-langgraph --frozen`。无需 PostgreSQL、向量模型或新向量，本脚本使用已冻结来源。配置延续[四组手册](remote-rag-evaluation.md)，必须提供仓库外 `../config/answer.json` 和 `../config/judge.json`，字段为 HTTPS baseUrl、实际 model、apiKey。两份可使用同一 Provider，但需明确同模型裁判，不称独立人工评分。

将 `CONTEXT_TOKENS` 设置为实际核对过、同时适合生成与评分模型的窗口；不能从模型名称猜测。下列命令为 POSIX shell；PowerShell 用 `$env:CONTEXT_TOKENS` 代替 `${CONTEXT_TOKENS}`。所有输出在仓库外，用未使用的新目录：

```sh
uv run --project agent-runtime-langgraph python scripts/adjacent-evaluation/compare.py --help
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/adjacent-evaluation -p 'test_*.py' -v
uv run --project agent-runtime-langgraph python scripts/adjacent-evaluation/compare.py --output ../adjacent-followup-preflight-001 --context-tokens ${CONTEXT_TOKENS} --output-tokens 4096 --judge-output-tokens ${JUDGE_OUTPUT_TOKENS} --relation-output-tokens ${RELATION_OUTPUT_TOKENS} --answer-reserve-tokens 8192 --total-tokens 131072 --max-calls 4 --direct-bytes 4096 --page-chars 1024 --max-pages 32 --repeats 3
```

准备模式只核对来源身份并生成 manifest，不调用模型、不产生分数。默认数据为 10 个 DRAFT 边界场景，独立人审尚未完成。它有意包含超长邻片，4096 字节交付门槛用于触发边界，不是线上默认大小；这次不能与旧 RAG400 通过率拼接。

## 真实观察与实验过滤

先运行观察三组：

```sh
uv run --project agent-runtime-langgraph python scripts/adjacent-evaluation/compare.py --output ../adjacent-followup-observe-001 --context-tokens ${CONTEXT_TOKENS} --output-tokens 4096 --judge-output-tokens ${JUDGE_OUTPUT_TOKENS} --relation-output-tokens ${RELATION_OUTPUT_TOKENS} --answer-reserve-tokens 8192 --total-tokens 131072 --max-calls 4 --direct-bytes 4096 --page-chars 1024 --max-pages 32 --repeats 3 --relation-mode observe --config ../config/answer.json --judge-config ../config/judge.json --live
```

10 题 × 3 重复 × 3 条件共 90 条记录；默认每题只有一组，因此正常最多 30 次关系、90 次回答及 90 次评分，共 210 次请求。格式失败、预算失败、拒答留在分母；401/402/403/429 后停止后续请求，不自动重试。仅靠退出码 0 不代表通过。

复核观察结果后，若需测“应用模型建议”的效益，使用全新目录，保持所有参数和源提交一致：

```sh
uv run --project agent-runtime-langgraph python scripts/adjacent-evaluation/compare.py --output ../adjacent-followup-apply-001 --context-tokens ${CONTEXT_TOKENS} --output-tokens 4096 --judge-output-tokens ${JUDGE_OUTPUT_TOKENS} --relation-output-tokens ${RELATION_OUTPUT_TOKENS} --answer-reserve-tokens 8192 --total-tokens 131072 --max-calls 4 --direct-bytes 4096 --page-chars 1024 --max-pages 32 --repeats 3 --relation-mode apply --config ../config/answer.json --judge-config ../config/judge.json --live
```

若观察已发现关键误删，可以保留 BLOCKED 结论，不为追求平均分继续实验。apply 批次也只是诊断，不能解除生产门禁。两个批次模型输出有随机性，跨批比较不得伪称“同一次调用只改开关”。同批三条件轮换顺序，重复按 scenarioGroupId 聚类。

输入使用 UTF-8 字节加固定开销作保守 token 估算，完整请求输出预留计入预算，费用以 Provider 实际 usage 为准；缺 usage 不视为零费用。relation 与 answer 共享每题次的 `total-tokens`、`max-calls`，关系调用必须保留 `answer-reserve-tokens` 和最后一次调用；预留不保证任意大输入都能完成回答，仍需通过实际请求准入。judge 是独立后置评分，调用和延迟另列。参数、语义门槛和金标应在正式运行前冻结，不能看完结果改标提高分数。

当前没有 `--resume`。中断时保存原目录，用新目录重跑并报告额外费用，不拼接成功样本。配置或哈希不符先报告缺项；不要改身份文件假装原样运行。新数据集使用 `--dataset <外部冻结目录>`，格式及约束见[脚本说明](../../scripts/adjacent-evaluation/README.md)。固定真实检索结果可以导出为同样分组，但不得用金标挑选“模型会看到哪些邻片”。

## 判定与回传

必须回传 manifest.json、generation.jsonl、scored.jsonl、report.json，附命令、退出码、源提交、环境和模型身份。检查不含密钥后放入 `docs/quality/artifacts/<唯一批次名>/`，不覆盖旧结果。

报告包括完整交付覆盖、必要证据缺失、模型建议误删/实际误删、无关信息保留、关系判断失败、回答与引用支持、拒答、预算失败、目录/文本读取数、Token 和延迟，以及按独立场景聚类的配对差异。必要证据 ID 统计是确定性诊断；自然语言回答正确性仍依赖 DRAFT 金标和模型裁判，需独立人工复核，不叫生产准确率。正文注入、任何关键例外误删、安全边界失败都是阻断项。

真实 B 必须另验：启动同提交 Java + LangGraph、新 policy 2 AgentVersion、受信 manifest 和 V87/V88 数据库迁移，实际保存 continuation，驱动 `graph_read_page`，检查目录与正文分页回执、跨页 Unicode/否定、重放、撤权、预算耗尽和换代恢复。使用[统一入口的 B 清单](remote-memory-evaluation.md#3-b真实-java--langgraph-端到端必须单列)记录实际 Run、checkpoint 和回执；本脚本不具备这些副作用，报告固定写 `productionE2E=NOT_RUN`。

生产 continuation 仅在存在省略组时出现。该路径保守要求 required 组经分页完整覆盖后才认可相应证据，即使部分原文也出现在工具回执中；原因是后续模型上下文装配可能已裁剪该回执，工具保存过原文不证明模型实际收到。普通全部内联成功路径不因此改变。重复读取会消耗现有页数、字节和上下文预算，真实 B 必须单列这部分成本，不能认为恢复是免费的；组件脚本的完整内联交付假设不能替代这个生产门禁。

真实 Graph 桥接复用已有分页协议：首个意图依据模型输入预算冻结页大小，上限 2048 code points；后续游标沿用该固定大小，JSON 转义还可能缩小实际页内容。目录是完整目录 JSON 文本经 Graph 分页，不保证一组恰好一页。存储端独立 `read` API 的“一目录组/1024正文 code points”与 Graph 实际交付路径不同，不应混写。组件诊断默认目录一组、正文1024只是显式实验设置；真实 B 报告必须以已持久化意图、页回执实际范围及预算为准。

分页导航独立于可裁剪的正文预览，仍计入模型固定输入预算；整份固定输入超限时明确失败，不默默省略入口。目录和页码是定位信息，不是已经理解或核验全文的证明。


## 远端开跑前需明确的缺项

- 实际可调用的回答/关系建议模型与评分模型、HTTPS地址、仓库外密钥；未提供则停在准备模式。
- 经核对的上下文窗口、输出限制与费用预算。现有脚本不会根据模型名猜测，也不无限重试。
- 真实B另需同提交Java/Python服务、独立checkpoint PostgreSQL、V88、memory policy2发布版本及受信manifest、可信固定负责人/授权知识范围。缺任何项须标明具体缺项，不能以组件模拟替代。
- 10个DRAFT案例需独立人工核对必要事实和例外。任何已知关键误删或安全失败继续阻断实际过滤。

建议先跑准备模式和10题观察批次，确认未误删、引用和分页行为后，再在新目录跑实验apply；无须重新切片或补算Embedding。真实B与组件分开回传，保留失败、拒答与预算耗尽的分母。
