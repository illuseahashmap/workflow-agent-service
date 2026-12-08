# 远端邻片与上下文压缩验证

2026-12-07：重跑前先读[输出预算修复与 Java＋LangGraph 完整链路验收](remote-budget-and-e2e-validation.md)。新批次采用独立角色输出上限，历史结果保留。

2026-12-04 新增：[超长邻片与关系建议三组可执行诊断](remote-adjacent-evaluation.md)。该入口提供冻结边界数据、模型观察/实验过滤、独立后置评分；它不代替本文真实 B，也不把模型建议当成生产 Java 保守规则效果。

维护日期：2026-12-03。本文接续[四组 RAG 固定入口](remote-rag-evaluation.md)。本轮本机只运行无模型测试；真实回答、评分和 Java + LangGraph 业务链路验证交由远端执行。以下分为检索邻片对照、A-primary 压缩诊断、B 真实运行三项，结果必须分别报告，不能把 A 当成 B，也不能由组件测试推出“RAG 准确率”。

## 准备与停止条件

按固定入口准备干净的集成分支、锁定依赖、专用 PostgreSQL/pgvector 或 Docker，以及仓库外 `../config/answer.json`、`judge.json` 和必要的数据库配置。paired 要求显式提供 judge 文件；可以使用同一模型，但报告应声明同模型评分。聊天配置包含实际 HTTPS baseUrl、model、apiKey，可选经端点核验的 requestOptions 见新手册；配置、密钥、checkpoint DSN 不入 Git、不打包。

复用仓库现有冻结扩展和 `ark-vision-251215-expanded` 向量缓存，不重新生成向量，不需要新的 Embedding Key。缓存缺失、身份校验不符、pgvector 不可用时停止并列明缺项，不能回退为随机向量或合成模型。B 若采用额外文档或新检索问题，必须先确认现有缓存覆盖；本轮不授权为补覆盖重新生成向量。

先核对当前提交支持的参数：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --help
uv run --project agent-runtime-langgraph python scripts/memory-evaluation/paired.py --help
uv run --project agent-runtime-langgraph python -m workflow_agent_runtime.artifact --help
```

输出目录必须在仓库外且使用新批次名。真实调用前记录提交、Python/JDK/PostgreSQL 版本、模型实际上下文窗口和允许输出上限。后两项必须由部署配置或供应商资料核对，不从模型名称猜测。

## 1. 四组检索的邻片开关对照

先运行两份无回答/评分预检：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../memory-neighbors-off-preflight-001
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../memory-neighbors-on-preflight-001 --adjacent
```

均通过后运行正式对照；两个批次除邻片开关外保持模型、题库、权限、缓存和源提交一致：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../memory-neighbors-off-live-001 --live
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../memory-neighbors-on-live-001 --adjacent --live
```

每个批次包括 DEV、CALIBRATION 的 keyword/vector/hybrid/hybrid-expansion 四组。两批合计最多 2240 次回答及 2240 次评分，回答失败不会继续评分。按固定入口规则使用 `--resume`；不能在同一目录切换开关。邻片返回不改变已入库分片，不重切题库、不改金标。

报告按 split × mode × adjacent 分组：完整交付证据覆盖、严格自动通过、例外遗漏、引用不支持、拒答、上下文成本、延迟、邻片因预算或不可定位而未交付的数量。展开后的文本位置不是原始种子的相关性排名；不得将展开列表前 10 条直接称为“原始检索 Top10 改善”。保留原始排名指标，并使用实际交付全量覆盖核对模型收到的证据。重复标题、重叠正文、标题位于例外正文前一片、同一来源多次命中应逐项抽查。

## 2. A-primary：固定证据的配对压缩诊断

本脚本直接调用聊天模型，不运行生产 Agent、历史检索、分页或 Flowable。它只衡量相同固定证据经过工作笔记后产生的损失：uncompressed 不压缩，single 汇总一次，repeated 将同一证据集按顺序分成三批并连续合并三次。`--repeats 3` 表示整个对照重复三遍，不是三次压缩的开关。

固定名单 `scripts/memory-evaluation/selection-dev-60-v1.json` 从现有 DEV metadata 离线选择 60 个不同 scenarioGroupId，10 个业务域各 6 题，其中 21 题带已有 EXCEPTION 标签。名单包含 ID、分层及身份哈希，没有金标答案或证据文本；运行时只按 ID 选择问题，不按金标筛选模型来源。名单仍为 DRAFT、已暴露题库、待独立人工审查，EXCEPTION 标签不等于独立核验了例外场景。名单严格绑定 split、querySha256 和 snapshotSha256；不匹配须重新审查名单，不能修改 hash 强行续跑。指定 `--case-ids` 时完整使用名单，`--limit` 不再截断。

选择一份完整且非 fixture 的真实检索产物，下面固定使用开启邻片的 DEV/hybrid；其他模式或无邻片必须另建批次，不能混合 raw 文件。先将 `CONTEXT_TOKENS` 环境变量设置成已核对的实际模型窗口（下例为 POSIX shell；PowerShell 使用 `$env:CONTEXT_TOKENS` 代替 `${CONTEXT_TOKENS}`）。缺少该值不要继续。

```sh
uv run --project agent-runtime-langgraph python scripts/memory-evaluation/paired.py --retrieval ../memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl --output ../memory-a-dev-preflight-001 --split dev --case-ids scripts/memory-evaluation/selection-dev-60-v1.json --repeats 3 --context-tokens ${CONTEXT_TOKENS} --output-tokens 4096 --judge-output-tokens ${JUDGE_OUTPUT_TOKENS} --summary-output-tokens ${SUMMARY_OUTPUT_TOKENS} --summary-characters 2048 --total-tokens 131072 --answer-reserve-tokens 8192
uv run --project agent-runtime-langgraph python scripts/memory-evaluation/paired.py --retrieval ../memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl --output ../memory-a-dev-live-001 --split dev --case-ids scripts/memory-evaluation/selection-dev-60-v1.json --repeats 3 --context-tokens ${CONTEXT_TOKENS} --output-tokens 4096 --judge-output-tokens ${JUDGE_OUTPUT_TOKENS} --summary-output-tokens ${SUMMARY_OUTPUT_TOKENS} --summary-characters 2048 --total-tokens 131072 --answer-reserve-tokens 8192 --config ../config/answer.json --judge-config ../config/judge.json --live
```

预检只冻结清单，不调用模型；正式执行必须新目录。paired 当前没有 `--resume`，中断后保存原目录，使用新批次重新执行并报告额外费用，不能拼接成功题。默认 60 题 × 3 次重复，每个题次最多 10 次调用（4 次摘要、3 次回答、3 次评分），最多 1800 次聊天请求；可先去掉 `--case-ids`，用 `--limit 6 --repeats 1` 新建冒烟批次，不能把冒烟结果冒充完整样本。确认容量/额度后再跑正式批次。

输入估算使用 UTF-8 字节加固定开销，明确不是模型精确 tokenizer。`--output-tokens` 是回答额度及未指定角色的兼容回退；摘要和评分按命令中的独立额度执行。摘要字符上限与输出 Token 上限不是同一单位。基线已超出输入预算的题被列为 LONG_CONTEXT，不纳入 A-primary 配对质量比较，也不以“未压缩失败、压缩成功”虚报增益；其长上下文可用性需要在 B 单独验证。主要样本的预算失败、格式失败、拒答不因失败而从分母删掉。

金标仅在全部回答完成后用于评分；摘要每轮只能引用新交付及上一轮保留来源，最终引用必须来自最终笔记保留来源。评分规则、金标和 review 的身份写入 manifest。按 scenarioGroupId 聚类，重复调用不是新增独立题；报告配对差异、聚类区间、LONG_CONTEXT 数量，以及每种条件/角色的 usage 和耗时。自动评分争议保留人工复核，不宣称独立盲测准确率。

## 3. B：真实 Java + LangGraph 端到端，必须单列

**B 当前状态为待远端执行，不是 A 脚本的另一个参数。** 仓库暂不提供一个能够自动建立全部生产配置并完成 B 的 CLI。远端必须实际部署并保存链路证据；配置不齐就记录 BLOCKED 和缺项，不手工把状态改成 VERIFIED。

部署沿用[本地开发](local-development.md)、[图派发宿主](graph-dispatch-host.md)、[并行图演示](support-langgraph-demo.md)、[检查点历史](langgraph-checkpoint-history.md)。使用独立测试业务库和检查点库，应用当前 Flyway 迁移（包含 memory 表），保留旧演示和旧策略版本。确认以下配置：

| 配置 | 远端必须提供/核验的事实 |
| --- | --- |
| Java 服务和 Python Worker | 同一已推送提交及 artifact digest；实际后端为 LANGGRAPH |
| 模型 | Java 已配置真实 Provider、实际 model ID、资源绑定与账户额度；凭据不交给 Worker |
| 知识与流程 | 已发布 profile、缓存命中范围、固定负责人和测试账号权限；采用同一批固定输入 |
| 模型预算 | context_tokens、output_tokens 与 Agent memory policy 限制完全一致，有配置核验依据 |
| 持久化 | 独立 checkpoint schema 已初始化、只读历史服务可访问；失败恢复后能追溯原始回执 |
| 策略准入 | 新发布的 AgentVersion 使用 memory policy 2，宿主和 Worker 读取同一受信 manifest；旧 Run 不改绑 |

模型预算文件放在仓库外，以真实 model ID 为键，值包含 `context_tokens`、`output_tokens`、`verified_configuration`。最后一个字段只能由部署人员核实实际配置后设为 true；生成器不会验证供应商能力，不能复制测试 fixture 数字后宣称已核验。配置核实后生成：

```sh
uv run --project agent-runtime-langgraph python -m workflow_agent_runtime.artifact --models ../config/reviewed-model-budgets.json --output ../config/graph-memory-manifest.json
```

将打印的 digest 分别用于 Java `WORKFLOW_GRAPH_ARTIFACT_DIGEST`、Python `GRAPH_ARTIFACT_DIGEST` 和新 AgentVersion 的发布绑定；两端设置 `GRAPH_MEMORY_MANIFEST` 为受控文件路径。按宿主手册配置 Worker token、网关和 checkpoint DSN，再启动 Worker。不能仅生成 manifest 就认为业务版本已经启用 policy 2。

实际验收步骤与判断：

1. 同一测试数据分别运行不触发压缩、触发一次压缩、连续压缩的新 Run；核对真实摘要事件次数，不能仅凭版本名认定触发成功。回答动作、必要条件/例外、引用支持和实际 Flowable 交接一起验收。
2. 输入中布置须从历史结果恢复的事实、长单条及跨页证据；检查 `graph_search_history`、`graph_read_page` 回执、稳定游标、交付范围与最终引用。仅 direct RAG 结果不算完成这些路径。
3. 在已持久化检查点后重启 Worker 并恢复同一 Run，检查意图/页游标重放、代次隔离、无重复工具副作用；保留前后 generation、checkpoint ID 和回执 ID。
4. 分别触发总预算耗尽、执行期间撤权和硬停止；应持久停止/拒绝新调用或转人工，不继续借回读透支预算，不把未验证结果当成功。记录最终业务状态、未解决核查项和恢复决策。
5. 用相邻例外、重复标题、重叠片段和远处例外分别测试。邻片方案只保证有界邻域交付；远处无显式关联的例外仍可能漏召回，不将其计为已解决。缺预算不能悄悄去掉限制条件后宣称核查完整。

每项记录 PASS/FAIL/BLOCKED/NOT_RUN、预期与实际、失败原因；没有完整 trace 的用例不能判 PASS。B 没有预先承诺的准确率阈值；安全越权、硬停止后继续调用、伪造引用/重复副作用是阻断项，语义退化须带失败题人工复核。

## 回传清单

保留两个四组批次的完整产物；A 保存 manifest.json、answers.jsonl、scored.jsonl、report.json；B 保存脱敏配置身份、发布版本、Run/实例 ID 映射、模型/工具回执、全部检查点历史、交付范围、usage、恢复过程及人工裁决表。附命令、源提交、退出码、时区与时间、环境版本和未完成配置清单。

将无密钥的结果提交至 `docs/quality/artifacts/<唯一批次名>/`，说明邻片效果、A 压缩损失和 B 实际链路结果三个独立结论。未执行写 NOT_RUN，配置缺失写 BLOCKED，不填 0% 或伪造通过率。不覆盖历史批次，不强制推送分叉代码。
