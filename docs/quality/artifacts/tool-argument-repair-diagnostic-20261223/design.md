# 固定输入的真实模型工具参数修复诊断设计

日期：2026-12-23。工作树：`<local-user>\Documents\workorder\local-deploy\workflow-agent\worktree-ds20261223133147`（基线 `origin/main` c8f56d6755b82f3d726c36dd32f949062b8fb470）。本文是实现与验收设计说明，不含密钥、内网地址或完整业务配置。

## 1. 目标与边界

历史两轮 v4 中，`knowledge_search.auxiliaryQueries` 被模型返回为字符串，而冻结工具输入 Schema 要求最多 1 元素的数组。旧流程在 `AGENT_INPUT_SCHEMA_INVALID` 后可靠失败；之后实现了受控修复：

- Java `GraphCognitionGateway` 在失败响应持久化后，对显式启用 `x-graph-tool-argument-repair:{"version":1}` 的已发布版本发放 Run 级唯一修复授权，返回 `CORRECTION_REQUIRED`。
- LangGraph 用 `tool:repair:<fingerprint>` 发起新的受预算约束模型调用；Java 复用原模型调用、上下文、输出与预算链路。
- `GraphToolArgumentRepair` 只允许数组/标量结构修复：工具、顺序、字段、标量类型与值、计划元数据必须保持；修复后仍必须通过原 Schema。
- 与其它纠错共享 Run 级一次授权；不增加模型/工具/输出/时限预算。

上次五例批次没有触发修复，真实模型修复效果未知。本诊断只回答一个问题：**给定历史 ready、scope 两条被拒原始提案，把它们作为固定首轮输入，当前生产修复路径的 prompt/context 构造、真实 `deepseek/deepseek-v4-flash` 单次修复调用（120 秒、输出上限 8192）、保值检查与原 Schema 校验的结果如何。**

它不恢复历史 Run，不读写生产账本/业务库，不重新生成首轮候选，不修改历史证据，也不进入自然五例评测。离线 prepare 不调用真实模型。

## 2. 关键设计决策

### 2.1 当前生产模板 + 历史固定输入，不是历史 prompt 回放

历史两轮（v4-live `9020e52`、v4-stop-live）的首轮 prompt 是旧模板；`98966f1` 才加入：

- `Available tools` 中 `inputSchema` 作为 JSON 对象（不是转义字符串）；
- v2 文本说明补充 “An array must be a JSON array even for one item...”；
- `tool:repair:` 修复说明与 `Untrusted rejected tool proposal` 上下文；
- `GraphToolArgumentRepair` 与错误分支。

因此历史 `agent_graph_memory_delivery.manifest_json.request_content_digest` 不能作为当前修复 prompt 的锚点（已验证不匹配）。本诊断固定的是：

- **固定首轮输入**：历史 ready/scope 的输入快照（合成工单 ticket）、冻结工具快照、历史被拒原始响应与其请求标识；
- **当前生产模板**：`c8f56d6` 的 `GraphCognitionGateway.prepare()` 纯组装逻辑（已抽取为 `GraphModelPrompt`，见 2.2）+ 启用 `x-graph-tool-argument-repair` 的 repair 批次版本字段（systemPrompt、outputSchema、memory v2 policy、工具快照）。

修复 prompt 是“当前生产模板重建”，不是历史 Run 或旧 prompt 原样重放。模型、原预算、工具 Schema、业务输入保持原值。

### 2.2 复用生产 prompt/context 组装，不复制规则

`GraphCognitionGateway.prepare()` 中约 608-870 行的纯组装逻辑抽取为公共类：

`agent-engine/src/main/java/io/github/illuseahashmap/agent/runtime/application/graph/GraphModelPrompt.java`

- `GraphModelPrompt.render(Inputs)` 返回 `prompt / context / manifest`；`GraphCognitionGateway.prepare()` 只保留 provider/model/definitions 解析并调用同一实现。
- 逐字保留原文本、条件与顺序；`toolArgumentRepair` 与 memory 模型前置检查以 lambda 传入，保持在原调用位置执行。
- `GraphModelPrompt.input(codec, snapshot)` 抽出 `input` 提取规则，gateway 与诊断共用。
- `GraphToolArgumentRepair.enabled(codec, schema)` 抽出修复开关检查，gateway 与诊断共用。
- 诊断用固定夹具构造合成 `AgentDefinitionVersion`、`ToolDefinition`、`GraphMemory.Context`、`AuthorizedRun`、`History`，调用同一 `render`。不依赖 Spring/DB；memory v2 的 `GraphMemoryDeployment.requireModel` 通过夹具中的脱敏 manifest 与系统属性在进程内执行，保持生产检查。

等价性证据：现有 `GraphPersistenceIntegrationTest` 全套在抽取前后运行对比；另新增 `GraphModelPromptTest` 直接断言修复说明、对象化 `inputSchema`、rejected proposal 上下文、memory source count 与 `request_content_digest`。

### 2.3 版本/工具/绑定选择

- 历史 v4/v4-stop 的 `agent_definition_version id=2` 的 `output_schema` **不含** `x-graph-tool-argument-repair`；repair 批次（`evidence_business_20261223repair`）的版本 id=2 含该开关，且 `system_prompt`、`agent_version_tool_snapshot`、`memory_policy`、输入快照与历史 ready/scope 一致（已核对）。
- 因此夹具版本字段取 repair 批次真实值；ready/scope 的被拒原始提案取历史库；输入快照取历史库（与 repair 批次 run 1/3 相同）。
- **绑定引用 repair 批次但不恢复 Run**：`runId=1/3`、`input_ref`、`graphArtifactDigest=40ec739051b6da9280a0bc134d27dd069951b2005ae375bf5d6d9f040d435ee8` 引用 repair 批次（run 1/3 输入与历史 ready/scope 相同）；`subject_ref`、`processInstanceId`、`deadline_epoch_ms` 为合成值；诊断不恢复历史 Run，不写入任何账本；summary 标记 `bindingReference=REPAIR_BATCH_RUN_1_OR_3_NOT_RESTORED`、`historicalRunRestored=false`、`historicalRunsModified=false`，`provenance` 说明非恢复。诊断不从 run_id 重算 input_ref。
- `repairOperationId` 由夹具 binding 与历史 `Invocation` 按生产公式 `tool:repair:` + fingerprint 计算；生产 prompt 不依赖其具体值，仅用于稳定身份与报告。

### 2.4 确定性缺陷与修复（本轮新增，commit da16342）

抽取后的离线对照发现：`GraphModelPrompt` 中 `Available tools` 的工具定义用 `Map.of(...)` 组装，JDK 的不可变 Map 迭代顺序按 JVM 运行随机化（同一 JDK 25 连续启动实测得到不同 key 顺序）。因此同一逻辑请求的 prompt 字节、`request_content_digest`、`configuration_digest` 在重启后会变化；当已有模型调用记录但响应尚未保存时，恢复会在 `beginModel` 先因 `configuration_digest` 不一致抛 `BINDING_MISMATCH`，修复结果未知时可能到不了既定的 `GRAPH_TOOL_ARGUMENT_REPAIR_UNKNOWN` 停止。另使修复诊断无法与独立重建逐字节对照。

处理（先失败用例后修复）：`GraphModelPromptTest` 增加工具定义 key 顺序断言，修复前在当前 JVM 实际顺序为 `inputSchema, description, name, capabilityType`，断言失败（日志 `prompt-order-failing-test.log`）；改为 `LinkedHashMap` 按 `name, description, inputSchema, capabilityType` 写入（与 repair 批次记录的顺序一致），不改变字段/值/条件。修复后三个单测类 15/15、Checkstyle 0 violations；离线 prepare 的 prompt/context/`requestFingerprint` 与 evidence 独立重建**逐字节一致**（ready `6bd3d6b5…`、scope `19feb72e…`，`difference=EXACT`）。该顺序参与 `configuration_digest`；历史批次均已终态，原证据不追改，发布说明需提示旧随机顺序在途记录（如有）不再可比。

### 2.5 工具 Schema 冻结权威与当前源码的差异

夹具 `tool.inputSchema` 是 repair 批次版本的**冻结工具快照**，是生产 `prepare()` / `availableToolDefinitions()` / Schema 校验实际使用的权威。`tool.currentInputSchema` 是当前 HEAD `KnowledgeSearchAgentTool.INPUT_SCHEMA` 源码值。

已确认两者**结构约束一致、文本不完全相同**：当前源码的 `properties.auxiliaryQueries.description` 更短；`type=array, maxItems=1` 等关键约束相同。两者都拒绝原始字符串 `auxiliaryQueries`，都接受单元素数组。诊断记录冻结/当前 Schema 的 canonical 哈希与差异指针（`/properties/auxiliaryQueries/description`），并分别验证原提案被拒、修复结果通过；**验收以冻结 Schema 为准**（生产权威），当前 Schema 作为一致性对照。

## 3. 夹具结构

仓库路径：`docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json`

顶层：`fixtureVersion`、`baseSourceCommit`、`purpose`、`model`、`budget`（8/4/8192/120）、`contextCharacters`、`principalId`、`versionToolSetJson`、`nodeToolSetJson`、`agentVersion`（repair 版本冻结字段）、`tool`（冻结/当前 Schema、描述、能力类型）、`memoryPolicy`、`memoryManifest`（脱敏，仅生产 `GraphMemoryDeployment.requireModel` 所需字段）、`provenance`（来源库与重建说明）、`cases`。

每个 case（ready/scope）：

- `historicalRunId`、`historicalOperationId`、`historicalRequest`：历史来源标识；
- `originalResponse`：历史被拒原始响应，**已移除 `provider_request_id`**；运行时只读此字段送修复校验；
- `originalResponseSha256` / `originalContentSha256`：脱敏对象 canonical 排序紧凑 JSON SHA-256 / content 字符串 SHA-256；另记 `sourceRawResponseJsonSha256` 与 `historicalCanonicalWithProviderRequestIdSha256` 于 provenance（ready 脱敏 `fe5cbfad…`、scope `753a65e4…`；raw DB `b430d2d6…` / `812af7ef…`）；
- `historicalRejection`：`AGENT_INPUT_SCHEMA_INVALID`、工具与 Schema 权威说明；
- `binding`、`processInstanceId`：runId/input_ref/artifact 引用 repair 批次，subject/processInstanceId/deadline 合成；不是恢复 Run；
- `inputSnapshot`、`inputSnapshotSha256`：固定首轮输入；
- `offlineExpectedRepair`：**仅离线单测使用**，由历史 proposal 仅把 `auxiliaryQueries` 字符串包成单元素数组得到，不改其它字段。**live 诊断不读取该字段。**
- `expectedRepairPath`：evidence 独立重建的 repair-path prompt/context/request 摘要与 key 顺序，用于诊断内逐字节对比（missing 时跳过）。

夹具 `tool.currentInputSchema` 使用 Java 文本块有效值（634 字符），并保留 raw 文本于 `currentInputSchemaRawTextBlock`。原材料生成脚本（只读查库）保存于部署根目录 `harness-build-fixture.py`，不随仓库提交。

## 4. 诊断程序

仓库路径：`scripts/demo/DiagnoseToolArgumentRepair.java`（默认包独立 main，模式参考 `DiagnoseFixedVerifier.java`）。

命令行：

```
java -cp "$CP" scripts/demo/DiagnoseToolArgumentRepair.java <fixture.json> <new-output-dir> <sourceCommit> [provider.json --live]
```

`<sourceCommit>` 必须是执行时真实源码提交的 40 位十六进制；不要求等于夹具 `baseSourceCommit`。`provider.json` 在仓库和输出目录之外，包含 `baseUrl`、`apiKey`、`model`（diagnostic 不打印）。

### 4.1 通用前置检查

- 输出目录必须全新（`Files.createDirectory`，`CREATE_NEW` 写 started/request/response）。
- 固定 `deepseek/deepseek-v4-flash`、120 秒、输出上限 8192、模型预算 8、工具预算 4；版本/绑定/memory policy 任一漂移即拒绝。
- 版本 `output_schema` 必须经生产 `GraphToolArgumentRepair.enabled` 判定为已启用修复。
- 先校验 fixture 与 `originalResponse`：`DefaultAgentResultPolicy.responseSignal(...).accepted()` 为真，`GraphToolArgumentRepair.envelope` 可解析，原 proposal 在冻结 Schema 下为 `AGENT_INPUT_SCHEMA_INVALID`；当前 Schema 同样拒绝（若存在）。
- 使用 `GraphModelPrompt.render` 生成修复请求；检查 `MemoryContextAssembler` manifest 的 `request_content_digest` 与 prompt/context fingerprint 一致；用生产 `CheckpointContextPolicy.requireFits` 复核上下文预算（与 gateway `checkContext` 相同的字符估算公式）。
- 复用 `ProviderEndpointValidator`（禁止放开私网/HTTP；本机授权端点需按 `local-diag-permit` 方式前置覆盖类，且 `DIAG_APPROVED_HOST/IP` 由授权环境提供）与 `LangChain4jOpenAiModelProviderAdapter`（与生产相同的适配器）。

### 4.2 离线 prepare（不调用真实模型）

对每个候选输出 `<case>-request.json`（systemPrompt、context、model、输出上限、超时、哈希、repairOperationId、历史请求摘要）与 `summary.json`；`physicalCalls=0`、`repairCallsStarted=0`、`reason=PREPARED_NOT_EXECUTED`。仍验证原 proposal Schema 拒绝、prompt/context 哈希与 memory 预算。不读取 `offlineExpectedRepair`。

### 4.3 live（仅 lead 明确授权后）

1. 校验 provider 配置 `model` 与固定模型一致；先写 `<case>-started.json`（`CREATE_NEW`，含开始时间、最大外呼=1、prompt/context 哈希）。
2. 端点校验通过后**单次**调用适配器；写 `<case>-response.json`。无论结果如何都不重发；异常时 `CALL_FAILED_OR_UNKNOWN`/`PREFLIGHT_BLOCKED`，`physicalCallsUnknown=true`（不填 0）。
3. 验收（彼此独立记录）：
   - `resultSignalAccepted`：生产结果信号；
   - `envelopeValid`：`GraphToolArgumentRepair.envelope`；
   - `shapeOnly`：生产 `GraphToolArgumentRepair.requirePreserved(original, repaired)` 是否通过（仅改结构）；
   - `schemaPassed`：修复后各工具调用在原冻结 Schema 下通过（生产 `AgentOutputSchemaValidator`）；
   - `currentSchemaPassed`：当前源码 Schema 对照；
   - `reason`：`REPAIRED_SCHEMA_VALID` / `REPAIR_SCHEMA_INVALID` / `REPAIR_NOT_SHAPE_ONLY` / `REPAIR_ENVELOPE_INVALID` / `REPAIR_RESULT_REJECTED` / `CALL_FAILED_OR_UNKNOWN` / `PREFLIGHT_BLOCKED`。
4. 每候选 `repairCallsStarted<=1`，`secondRepairAttempted=false`；不使用任何重试循环。退出码：正常完成（包括模型返回非法）为 0；预检/调用失败为 1。

输出字段（summary 每 case）：模型、输出/超时/预算、`repairOperationId`、原响应/content/arguments 哈希、冻结/当前 Schema 哈希与差异、prompt/context/request 哈希、`physicalCalls`/`repairCallsStarted`/`maxRepairCalls`、`shapeOnly`、`schemaPassed`、`currentSchemaPassed`、`reason`、`schemaResult`、`inputTokens`/`outputTokens`/`reasoningTokens`/`latencyMillis`、`finishReason`、`evidenceRepairPathComparison` 等；请求与响应全文分文件保存。

`evidenceRepairPathComparison` 将本诊断输出与 evidence 独立重建的 repair-path 摘要对比：context 应与期望完全一致；prompt 若因 `Map.of` 工具定义 key 顺序（JVM salt）与期望不同，`promptMatchesAfterToolKeyOrderNormalization=true` 且 `difference=ONLY_TOOL_DEFINITION_KEY_ORDER_MAP_OF_JVM_SALT`，不得误判为内容差异。诊断不修改生产 key 顺序（保持抽取行为等价），该可复现性风险单列。

## 5. 验证分层与覆盖边界

| 需要证明的事实 | 由什么证明 | 说明 |
| --- | --- | --- |
| 真实模型能否在单次修复中把字符串改为合法单元素数组（且仅改形状） | 本诊断 live 两候选 | 固定历史 proposal；不代表五例总体成功率，也不能证明模型在其它错误类型上的表现 |
| 原提案在当前/冻结 Schema 下确实被拒；期望单元素数组形状通过 requirePreserved + Schema | `GraphToolArgumentRepairFixedInputTest`（离线） | 只用夹具，不连库/网络；覆盖改值、删字段、加字段、换工具、批内顺序、未完成/二次形状修改仍被拒 |
| 修复说明/对象化 Schema/memory 组装与生产一致 | `GraphModelPromptTest` + 现有 gateway 测试 + 抽取前后回归 | 不依赖真实模型 |
| 工具只执行一次、Run 级唯一授权、修复后 replay 不重发、预算不足、改值拒绝、未知响应接管 | `GraphPersistenceIntegrationTest#toolArgumentRepairIsSingleDurableAndBudgeted`（valid/invalid/changed/budget/unknown）、`GraphToolArgumentRepairTest`、`agent-runtime-langgraph/tests/test_graph.py`（grant/repair/tool 崩溃恢复） | 确定性离线覆盖；本诊断不能替代 |
| 完整 Flowable/Worker/DB 端到端交接 | 现有完整五例批次/如另行授权的隔离 DB+代理端到端 | 本诊断明确不覆盖 |

### 5.1 另一路径评估：隔离 DB/进程 + 固定 provider 代理

方案：隔离数据库（迁移含 V90）、Java gateway + LangGraph worker，provider 代理在首轮返回固定历史被拒不合法响应，在 `tool:repair:` 阶段转发真实模型；验证工具只执行一次、Run 级唯一修复授权、预算不足、改值拒绝、未知响应接管、Flowable 交接。

判断：

- **只能由该路径覆盖**：真实 HTTP gateway/Worker/数据库账本/JDBC 持久化与真实 Flowable 交接的联动；跨进程/重启/租约接管；`tool:repair:` 在 Java 账本中的物理调用与 `agent_graph_correction` 唯一性；真实 provider 适配器发出的实际请求形状（HTTP 层）。
- **现有离线测试已覆盖等价机制**：`GraphPersistenceIntegrationTest` 用真实 PostgreSQL（临时 schema）覆盖五类修复结果、冷恢复、预算、未知响应与 replay；Python `test_graph.py` 用持久化 SQLite 账本覆盖 grant/repair/tool 崩溃恢复与单授权；`GraphToolArgumentRepairTest` 覆盖保值规则。因此若只问“系统约束是否成立”，现有离线测试已足够；端到端代理路径的增量价值主要是**HTTP/Worker/Flowable 真实装配**，而不是上述规则本身。
- 该路径成本/风险更高（需新建库、迁移、服务进程、代理夹具、Flowable 交接），且仍需避免把真实模型结果与代理首轮混淆；建议仅在需要归档完整链路证据时另行授权实施。本诊断不在该路径中伪造 Run 或改动账本。

## 6. 离线命令与结果

（基线/回归/离线 prepare 结果在实现完成后补入；命令使用 JDK25、专用测试库环境变量仅用于 Java 集成测试；离线 prepare 不连库、不读 provider 配置。）

计划命令：

```powershell
# Java 定向测试（基线/回归；测试库 15433，临时 schema）
mvnw.cmd -pl agent-engine -am test '-Dtest=GraphPersistenceIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvnw.cmd -pl agent-engine -am test '-Dtest=GraphToolArgumentRepairTest+GraphToolArgumentRepairFixedInputTest+GraphModelPromptTest' '-Dsurefire.failIfNoSpecifiedTests=false'

# 编译诊断（使用 workflow-boot surefire 的 java.class.path；需先 test-compile）
java -cp "$CP" scripts/demo/DiagnoseToolArgumentRepair.java <fixture.json> <new-output-dir> <sourceCommit>
```

结果（2026-12-23）：

- 全类 `GraphPersistenceIntegrationTest`（140 用例）过慢，按 lead 决定在完成前终止，记录于 `baseline-terminated.txt`，无 surefire 报告，**不是通过**。
- 定向回归（抽取后）：`GraphPersistenceIntegrationTest` 8 个门禁方法 + `GraphToolArgumentRepairTest` 11 + `GraphToolArgumentRepairFixedInputTest` 3 + `GraphModelPromptTest` 1 = **44 tests, 0 failures/errors/skips, BUILD SUCCESS**。
- 夹具脱敏/绑定修订后复跑三个单测类：**15 tests, 0 failures/errors/skips, BUILD SUCCESS**。
- 离线 prepare（`offline-prepare-2/`，placeholder sourceCommit）：两候选 `PREPARED_NOT_EXECUTED`、exit 0；context 与 evidence 独立重建完全一致；规范化工具 key 顺序后 prompt 一致；实际 requestFingerprint 因 `Map.of` key 顺序与 evidence 期望不同（`difference=ONLY_TOOL_DEFINITION_KEY_ORDER_MAP_OF_JVM_SALT`）。最终带真实 commit 的输出目录见交付消息。
- 具体命令与覆盖映射见仓库 `docs/quality/tool-argument-repair-diagnostic-20261223.md`。
- 提交：分支 `harness/ds20261223133147`，commit `62d3e2544fe355475d908312b0ad11731fa36bf7`，tree `456873e5ac7d784e7a6a37e8843ba7cf56ea7597`（作者 illuseahashmap；基线 c8f56d6）。最终离线 prepare 输出：`tool-repair-diagnostic-20261223/offline-prepare-62d3e25/`（sourceCommit=上述 commit，exit 0）；ready `requestFingerprint=8bbd82b3…`、scope `3f6513d9…`（因 `Map.of` key 顺序与 evidence 期望不同；context 完全一致、规范化 key 顺序后 prompt 完全一致，详见 `summary.cases[].evidenceRepairPathComparison`）。
- checkstyle（agent-engine -am）0 violations；新单测 15/15、定向回归 44/44 通过；全类基线终止不算通过。

## 7. 文件清单

仓库内（后续提交）：

- `agent-engine/src/main/java/.../GraphModelPrompt.java`（新增，共享生产 prompt 组装）
- `agent-engine/src/main/java/.../GraphCognitionGateway.java`（最小改造：调用共享组装；等价行为）
- `agent-engine/src/main/java/.../GraphToolArgumentRepair.java`（新增共享 `enabled` 检查）
- `agent-engine/src/test/java/.../GraphToolArgumentRepairFixedInputTest.java`（新增）
- `agent-engine/src/test/java/.../GraphModelPromptTest.java`（新增）
- `scripts/demo/DiagnoseToolArgumentRepair.java`（新增）
- `scripts/demo/check-evidence-verification.py`（测试清单加入两个新测试类）
- `docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json`（新增脱敏夹具）
- `docs/quality/tool-argument-repair-diagnostic-20261223.md`（新增说明/结果）
- `docs/operations/remote-evidence-verification.md`（补充诊断小节）
- `docs/architecture/graph-evidence-verification.md`（如有必要补充诊断引用）

部署根目录（不入库）：本 `design.md`、离线 prepare 输出、基线/回归日志、证据导出脚本与 environment-report.md（由 envops/evidence 各自维护）。
