# 输出预算修复与 Java＋LangGraph 完整链路验收

维护日期：2026-12-07。本机只执行无模型回归。远端负责真实 Provider 验收；本次没有新的数据库迁移、没有新增 Embedding 调用，也不覆盖旧评测。

2026-12-13 执行反馈见[真实模型复评](../quality/budget-memory-remote-review-20261213.md)：摘要/评分截断消除，但摘要质量仍未放行；B 因首次启动时 Flowable 建表先于 Flyway 而阻塞。该记录不改变下列验收门禁。

## 1. 先区分失败原因

前轮邻片诊断的 6 次评分失败均为 `finish_reason=length`：4096 completion tokens 全用于 reasoning，正文为空。旧 A 压缩诊断的 127 次摘要失败也是输出截断，其中 30 次无正文、97 次有不完整正文。这些不能称为输入上下文超限，也不能通过放宽 JSON 校验变成成功。

本版将 answer、summary、relation、judge 输出额度分离，兼容保留 `--output-tokens` 作为未指定角色的回退。记录 requestedOutputTokens、finishReason、reasoningTokens、visibleCharacters、outputLimitKind。`BUDGET_DENIED` 再区分 CONTEXT_LIMIT、TOTAL_LIMIT、ANSWER_RESERVE、CALL_LIMIT；格式或摘要字符不合约仍失败，不截断后当成成功。所有失败保留在分母，不自动扩额度重试。

摘要默认笔记上限为 2048 UTF-16 单元，`--summary-characters` 可显式修改；提示词同步写入上限、来源与未解决问题约束。Java policy 2 使用相同约束的独立摘要指令，不再叠加业务回答格式或互相冲突的“仅文本”要求。policy 1 不变。字符额度控制工作笔记体积，输出 Token 额度覆盖实际生成（部分端点包含 reasoning），两者不能等同。

## 2. 远端配置和运行顺序

从产品根仓库拉取并执行 `git submodule update --init --recursive`，记录根仓库及后端 SHA；后续命令在后端目录执行。先按[接手手册](local-development.md)安装锁定依赖。配置和所有运行输出放仓库外。

1. 核验每个端点实际上下文窗口、支持的输出上限、是否启用推理以及参数名称。将所有参与角色都支持的保守窗口设为 `CONTEXT_TOKENS`。
2. 设置 `JUDGE_OUTPUT_TOKENS`、`SUMMARY_OUTPUT_TOKENS`、`RELATION_OUTPUT_TOKENS`。可将 8192 作为**待验证的起点**，不是模型规格或成功保证；端点不支持时不要照抄。回答先保持 4096，以减少比较变量。每次请求连同输入必须能通过上下文与总预算准入。
3. 可用独立非推理评分/摘要端点：`--summary-config ../config/summary.json`、`--relation-config ../config/relation.json`；judge 使用已有 `--judge-config`。未提供则摘要/关系复用 answer 配置。不要把评测脚本角色配置误当成生产 Agent 的角色路由。
4. 配置必填 `baseUrl`（HTTPS）、`model`、`apiKey`。可选 `requestOptions` 仅支持一个已核验控制：`{"thinking":{"type":"disabled"}}` 或 `{"reasoning_effort":"low"}`（也接受 none/minimal/medium/high）。端点是否支持必须实际核验；默认不发送、不按模型名称猜测。未知字段或同时配置两种控制直接拒绝。密钥不提交。
5. 先执行离线测试和两个脚本的准备模式，再分别运行[邻片三组](remote-adjacent-evaluation.md)与[A 配对压缩](remote-memory-evaluation.md#2-a-primary固定证据的配对压缩诊断)。旧文档命令已接入角色环境变量；PowerShell 使用 `$env:NAME` 代替 `${NAME}`。A 可先 `--limit 6 --repeats 1`（去掉固定 60 题名单）做独立冒烟批次。
6. 冒烟核对实际发送额度、端点是否接受、可解析正文、usage 和费用，再开全量新批次。不同模型/推理设置需分别标记，不能将提示词、模型和额度同时变化的效果全部归因于额度。新旧批次按同题配对、按独立 scenarioGroupId 聚类，不能把重复次数算成独立题。

生成侧每题每条件默认总额度 131072，摘要/关系必须留下 8192 的回答预算和最后一次调用。输入使用 UTF-8 字节加 512 的保守估算，预扣最大输出，不退款以维持确定上界；usage 超出预扣则追加扣减。它不是精确 tokenizer，不是账单上限保证，端点隐藏开销仍需核验。评分另有单次预算，不挤占回答额度。不得为避免失败无限扩大窗口或预算。

```sh
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/tests
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/memory-evaluation
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/adjacent-evaluation
```

## 3. Java＋LangGraph 实际链路：部署步骤

组件诊断不包含 Java 授权、真实持久化、Worker 恢复或 Flowable。以下必须单独执行、独立出具 B 报告；没有条件执行写 BLOCKED/NOT_RUN。

1. 使用独立业务测试库和 checkpoint 库，按[本地开发](local-development.md)启动依赖和 Java；检查 Flyway 至少完成 V88。只使用既有缓存覆盖的数据，不补算 Embedding，不把测试账本导入日常业务库。
2. 按[运行记忆 v2](run-memory-v2.md#1-发布顺序)生成受信 manifest：

   ```sh
   uv sync --project agent-runtime-langgraph --frozen --group dev
   uv run --project agent-runtime-langgraph python -m workflow_agent_runtime.artifact --models ../config/reviewed-model-budgets.json --output ../config/graph-memory-manifest.json
   ```

   保存输出 digest，Java `WORKFLOW_GRAPH_ARTIFACT_DIGEST` 和 Worker `GRAPH_ARTIFACT_DIGEST` 同值，两端 `GRAPH_MEMORY_MANIFEST` 指向同内容文件。`verified_configuration` 仅在运维核实实际端点后设置。生产 `output_tokens` 仍是该模型受信统一额度，本次没有新增生产分角色额度接口。调整必须生成新 manifest、发布新版本，不改旧 Run。
3. 按[图派发宿主](graph-dispatch-host.md#配置与启动)配置 WORKFLOW_GRAPH_ENABLED、共享 Worker 凭据、网关地址、checkpoint DSN 并启动 Python Worker；模型凭据仅留在 Java。按[检查点历史](langgraph-checkpoint-history.md)启动只读历史服务，确认详情页能分页读完整历史。
4. 核对现有真实 Provider ID/模型、资源绑定、固定负责人、测试账号授权、已发布知识 profile。保留原生演示。已有原生演示 state 时可用仓库安装器创建图演示：

   ```sh
   uv run --project agent-runtime-langgraph python scripts/demo/install-support-graph-demo.py --config ../config/graph-demo.json --source-state ../config/native-demo-state.json --state ../config/new-graph-demo-state.json
   ```

   配置格式见[图演示](support-langgraph-demo.md)。安装器复用源输出 Schema，**不会自动把旧源版本升级为 memory policy 2**。因此还需创建新的测试 AgentVersion，按 run-memory-v2 的 `x-graph-memory` 配置 v2、核对 manifest 预算并发布，更新测试流程绑定。确认 backend=LANGGRAPH、新 digest、policy=2，不能只凭流程名称判断。
5. 在前端启动该独立图流程，变量名 `ticket`、类型 JSON，值为 `docs/fixtures/demos/support-escalation-v1/cases.json` 对应 ticket 对象。分别运行 ready、missing、scope；应得到 L2_ACCEPT、L1_SUPPLEMENT、SERVICE_REVIEW，并由配置的固定人员接手。记录实例 ID 与 Run ID，不把“Agent 成功”单独当作流程成功。

## 4. B 验收矩阵与证据

每行必须记录输入、测试版本/预算、Run/实例、实际行为、PASS/FAIL/BLOCKED/NOT_RUN、脱敏回执与检查点。先运行普通场景，再使用独立测试版本和固定长输入触发边界；没有触发目标事件就是 NOT_RUN，不能强行判 PASS。

| 场景 | 操作与必须核对的结果 |
| --- | --- |
| 三个业务分支 | 上述 ready/missing/scope 均实际调用现有模型，正确引用且 Flowable 到达对应固定负责人任务；异常转人工不冒充正常业务通过 |
| 不压缩、一次、连续压缩 | 固定同一业务事实，用测试版本 inline/summary 配额和连续工具结果形成三条件；按实际摘要回执数量认定。核对条件、否定、例外、未解决问题、引用与交接；摘要符合 note 上限、来源与 JSON envelope 约束 |
| 评分/摘要输出截断 | 独立小额度诊断确认 length 被明确记录，空正文不伪装 JSON/输入超限；生产摘要失败必须留模型 usage 和失败原因，不接受残缺摘要为有效记忆 |
| 超长邻片 | 测试部署开启 adjacent，在合理小的 MAX_BYTES 下让 required 邻片组放不下；实际保存 continuation，模型可见入口，graph_read_page 有稳定游标及跨页交付范围；读取不足不得声称证据完整 |
| 历史搜索与跨页否定 | 使用缓存覆盖的固定原文、Unicode 和跨页否定，确认 graph_search_history / graph_read_page 实际发生；来源关联不等于语义核验，答案仍核对原文 |
| 检查点后重启 | 在页回执/摘要持久化后正常停止并重启测试 Worker，恢复同一 Run；保存前后 generation/checkpoint/receipt，旧代次不可提交，已完成工具无重复副作用 |
| 总预算耗尽 | 独立低预算版本执行，不能借分页、摘要或最终校验绕过硬上限；保存未解决项、终态及人工交接，不能无限续租或重复调用 |
| 撤权与硬停止 | 独立 Run 执行期间撤销测试知识授权，另一个 Run 调用取消；后续读取/调用拒绝，已发出的外部请求不伪装撤销，旧结果不变成成功；核对持久停止和 Flowable 收尾 |

暂停/恢复/取消使用[图演示运维 API](support-langgraph-demo.md#运维与验证)：`POST /agent-runs/operations/{id}/pause`、`resume`，`POST /agent-runs/{id}/cancel`。使用现有认证/CSRF 机制，不复制 Worker 凭据到浏览器。恢复不延长原截止时间。禁止直接改数据库状态、删除 checkpoint 或自动重试已知外呼不明的执行。

若自然流程无法触发连续压缩或历史搜索，应在独立测试 Agent 中安排合法的连续检索与后续比较任务；所用数据、配置和输入须随报告冻结，不临时导入金标作为模型提示。缺少这套测试配置就明确写缺项，而非用 Python 组件模拟替代 B。

## 5. 回传与放行

回传完整新 manifest、generation/answers、scored、report、命令/退出码、版本身份；B 另附实际发布配置（脱敏）、Run/实例映射、全部检查点历史、模型 usage/截断详情、工具/分页回执、交付范围、停止/恢复决策、Flowable 任务与人工裁决表。敏感原文按既有授权处理，不提交密钥、DSN、Token。

保存到 `docs/quality/artifacts/<新批次>/` 并推送，同步一份效果说明：各角色输出截断率、摘要非法率、三条件配对通过率、例外遗漏、引用可靠性、Token/延迟和 B 矩阵。历史报告不改写。任何越权、硬停止后新调用、重复副作用或未读完却宣称已核验都阻断放行。仅额度机制测试通过，不代表真实模型可靠性已提升；等远端结果后判断。

独立核验流程的部署、离线检查与五例真实验收见[远端原文核验](remote-evidence-verification.md)。
