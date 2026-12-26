# 主子 Agent 整组 Token 和费用上限

## 启用条件

V95 保存版本双上限，V96 保存根任务价格快照、每次派发的预占和计量争议。两项默认均关闭，旧版任务不补扣，已有调用次数、工具次数、上下文窗口和截止时间仍生效。一次主任务及其历次委派、改派、重试、路由、规划、摘要、修复和证据核验模型共享一份账本。只计算经过受控图 v2 模型 HTTP 链路的 Token。外部工具、Embedding、按请求固定收费等不计入。

1. 在隔离环境按[主子部署说明](remote-agent-delegation.md)准备 PostgreSQL、Worker、模型和物理账号映射。所有提交端、执行端升级到 V96 并部署相同价格和信任配置后再开启版本限额。避免混跑旧进程，数据库会拒绝缺少快照的受限根以及没有对应预占的模型派发。
2. 按[V94 签名核销](version-runtime-and-call-reconciliation.md#v94-签名核销)配置 `WORKFLOW_GRAPH_RECEIPT_AUDIENCE` 和 `WORKFLOW_GRAPH_RECEIPT_KEYS`。受信公钥须在有效期内，且覆盖该 Provider 和物理资源。签名私钥只保存在网关。
3. 要求网关对每个模型强制执行单次**可计费**输入上界和请求指定的输出上限，含供应商追加提示、隐藏推理等。每个绑定号只允许一笔物理计费，不得在网关重试后重复计费。需核实模型名称、用量字段、单价、计价与舍入规则。若不能承诺上界或计价依据不可靠，保持关闭并报告缺项。平台无法撤销超出网关承诺的实际账单。
4. 同一 Provider ID、资源和 URL 下可轮换的密钥必须对应同一计费主体、费率和限额。更换计费账户应另建 Provider 和资源。应用不读取凭据来推断计费主体。
5. 使用 `OPENAI_COMPATIBLE` Provider 和支持 V94 单次发送的 HTTP 适配器。根版本显式填写模型名，主子沿用同一个 Provider 和主模型。单独配置核验模型时，同一张卡也要列出它的实际模型名和价格。

## 配置价格和版本

环境变量 `WORKFLOW_GRAPH_PRICE_CARDS` 接受 JSON 数组。下面是**虚构的测试数值**，请替换所有标识、上界和单价。`baseUrl` 须与 Provider 配置逐字匹配，包括末尾斜杠。远端用 HTTPS。请通过部署环境注入，不要提交真实环境配置。

```json
[
  {
    "tenantCode": "pilot",
    "providerId": 1,
    "resourceKey": "account:pilot",
    "baseUrl": "https://gateway.example.invalid/v1",
    "audience": "pilot",
    "version": "pilot-v1",
    "rates": [
      {"model": "primary", "inputCeiling": 20000, "outputCeiling": 1000, "inputMicrosPerMillion": 1000000, "outputMicrosPerMillion": 2000000},
      {"model": "verifier", "inputCeiling": 3000, "outputCeiling": 200, "inputMicrosPerMillion": 100000, "outputMicrosPerMillion": 500000}
    ]
  }
]
```

- 关闭时环境变量留空。最多 128 张卡，按租户、Provider ID 和资源唯一匹配。每卡 1 至 64 个模型。每方向 Token 上界 1 至 10,000,000。费率是每百万 Token 人民币微元数，取 0 至 10^12 的整数，两方向不能同时为零。1 元等于 1,000,000 微元。费率 2,000,000 表示每百万 Token 2 元。
- 同一物理尝试的输入费和输出费各自向上取整至微元后相加。示例主模型最坏一轮为 21,000 Token、22,000 微元。实际输入 20、输出 4 时结算 24 Token、28 微元。核验模型输入 11、输出 3 时分别向上取整，合计 4 微元。
- 预占按完整输入上界加请求中实际输出上限，后者取价格卡和原有有效上限中较小者。子任务还须给根任务留足**完整的一轮**主模型预算。收尾空间只参与准入比较，不额外计费，也不保证后续每次核验均能执行。示例中第一次父调用结算 24 Token、28 微元后，子按完整输出上限派发时，两项起始上限至少为 42,024 Token、44,028 微元。
- 根运行提交时冻结整张卡。调整费率前应先排空在途任务，修改卡内容或顺序、撤销有效公钥、改变网关或资源映射可能阻止存量受限任务继续发送。不要靠修改数据库记录解除冻结。

在 Agent 版本草稿的“运行引擎”中选 LangGraph v2，启用整组预算并输入 Token 上限和人民币金额。发布后不可编辑，新草稿继承。也可以 GET `/api/agents/versions/{versionId}/runtime`，保留现有制品摘要和次数配置，在原对象上增加以下字段再 PUT 回同一地址。

```json
{"familyBudget":{"enabled":true,"maxTokens":500000,"maxCostMicros":2000000}}
```

两个上限均须为 1 至 10^12 之间的整数，示例金额为 2 元。旧客户端省略 `familyBudget` 会保留草稿原值。明确关闭用 `{"familyBudget":{"enabled":false}}` 合并到完整对象。显式 null、浮点值、缺项、开启后切换为 Native 都会被拒绝。子版本自身上限只在该版本成为根任务时生效。若父版本没有配置上限，不会因为子版本启用了上限而自动开启。

## 离线复验

在后端根目录按[隔离测试环境](remote-agent-delegation.md#1-检出确定版本)准备 JDK 25、uv、测试专用 PostgreSQL 18 + pgvector 以及单独的检查点库。配置 `WORKFLOW_LANGGRAPH_JDBC_URL`、`WORKFLOW_LANGGRAPH_JDBC_USER`、`WORKFLOW_LANGGRAPH_JDBC_PASSWORD` 和 `WORKFLOW_LANGGRAPH_CHECKPOINT_DSN`。完整命令需 Docker，首次运行只对可丢弃的空检查点库初始化。不要使用业务库。

```sh
uv sync --project agent-runtime-langgraph --frozen --group dev
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-evidence-verification.py --with-delegation --init-test-checkpoints
```

没有 Docker 时可以先用本地测试专用 PostgreSQL 做定向回归，仍需前三项数据库变量。Windows 可用 `.\mvnw.cmd` 替代 `sh mvnw`。检查测试报告中确实执行了 `GraphPersistenceIntegrationTest` 的 `family` 用例，无跳过。这个命令不覆盖完整跨进程交接。

```sh
sh mvnw -pl agent-engine -am test '-Dtest=GraphPersistenceIntegrationTest#family*,GraphFamilyPricesTest,GraphCallScopeTest,ModelProviderWireTest,AgentRuntimeBindingFamilyBudgetTest' -Dsurefire.failIfNoSpecifiedTests=false
```
## 远端真实网关和模型专项

**仅在远端执行**。先检查上文的承诺和隔离条件，缺少签发能力、可信用量、真实价格或硬上界时停止，报告缺项。按[主子验收说明](remote-agent-delegation.md)设置 `CFG` 和管理员口令环境变量，使用服务端已有的 Provider 凭据。每种限额使用独立的状态文件。示例 500,000 Token 和 2 元只用于说明参数，请按真实价格和可承受费用修改。

```sh
GROUP_STATE="$HOME/workflow-uat/family-normal/state.json"
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-delegation.py \
  --config "$CFG" --state "$GROUP_STATE" --bind-results \
  --group-max-tokens 500000 --group-max-cost-micros 2000000
```

该命令创建并发布独立的主子验收版本，只有主版本设置整组上限。应输出 `PUBLISHED`、两个版本 ID 和与参数一致的 `familyBudget`。首次发布不调用模型，也不证明提交时能找到可信价格。下列命令会启动**可能付费**的真实任务，须使用相同配置和状态文件。单次正常路径通常是父选人、专家作答、父收尾三次模型调用。重试或额外核验会增加用量。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-delegation.py \
  --config "$CFG" --state "$GROUP_STATE" --bind-results \
  --group-max-tokens 500000 --group-max-cost-micros 2000000 \
  --start-case --wait-seconds 300
```

脚本要求主子任务成功、结果绑定正确、两个详情的 `graphTrace.familyBudget` 一致、结算用量大于零、没有预占或争议，且每种余额均能对平。上限不同会使用不同 Agent 编码。遇到提交结果未知，应先按主子验收说明核查现存任务，不要删除状态文件后重跑。后面的故障、核验与改派场景需要独立用例或受控网关配合，脚本的普通成功路径不覆盖它们。

| 专项 | 怎么做 | 通过条件 |
| --- | --- | --- |
| 正常与恢复 | 对照网关每个请求号、模型名、单价、双向用量和账单。在父等待时重启隔离 Worker，恢复同一 Run | 同一根 ID 和价版。恢复不重扣，业务结果只提交一次。按每次输入和输出分别向上取整，合计与投影一致 |
| 两个维度分别不足 | 分别创建新组，仅将某一维限制为一轮主模型完整预占，另一维给足。第一轮有实际非零消耗且需委派 | 能提交根任务，子请求未到网关。父出现 `GRAPH_FAMILY_TOKEN_LIMIT` 或 `GRAPH_FAMILY_COST_LIMIT`，未另派，走无模型收尾。失败场景请从运行详情和网关日志取证，脚本成功断言会返回非零 |
| 单位边界 | 在能稳定复现相同首轮计量的隔离环境中，按“首轮实耗 + 子预占 + 父一轮”计算阈值，分别精确到达、减 1 Token、减 1 微元 | 到达时允许派发，减一时拒绝。真实模型用量浮动时按当次真实记录复算，不能用固定示例数字宣称通过 |
| 改派与独立核验 | 选用配置了不适用改派的业务样例，再启用同一 Provider 下有独立价格的核验模型 | 前一个专家的实际消耗仍计入，另一次物理发送单独计量。核验模型使用自己的费率和输出上限 |
| 断连与未知 | 受控网关接收后断开响应，按 V94 在满足核销前提后导入签名终态。分别检查缺用量和完整用量，重复导入同一文件 | 未知用量保留冻结。完整用量只结算一次。只确认终态未提供用量时，物理名额释放与金额解冻分开。重复核销不恢复已结束任务 |
| 异常与升级 | 独立测试实例上撤掉公钥作用域、变更费率或模拟超界计量。另跑未启用的旧版本 | 缺价格或根连一轮都容纳不下时提交回滚。运行中价格失配报 `GRAPH_FAMILY_PRICE_INVALID`。计量冲突或超出上界时保留观测值、阻断继续支出，检查 `GRAPH_FAMILY_USAGE_CONFLICT` 和 `blocked`。旧版保持原有调用次数规则 |

## 排查与回传

`usedTokens` 和 `usedCostMicros` 是已计量值，`heldTokens` 和 `heldCostMicros` 是仍冻结的差额。`pendingCalls` 统计缺少用量或有争议的尝试。正常时两种余额各等于上限减实耗再减冻结。`blocked=true` 时两种可用余额均显示为零，需先核查计量，不代表账单恰好等于上限。额度不足停止时也可能有余额，因为余额已不足以覆盖下一次预占。

回传后端、前端和 Worker 的版本、测试环境、费率版本、调用数、每次请求的脱敏编号和计量、父子预算投影、终态、网关账单差异与失败原因。明确列出未执行项。不要上传密钥、Cookie、完整签名文件、请求正文、状态文件或含凭据的部署配置。
