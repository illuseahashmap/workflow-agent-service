# 固定输入工具参数修复诊断（离线准备与覆盖说明）

## 结论

2026-12-23 完成“固定历史被拒提案 + 当前生产修复路径”的隔离诊断实现与离线验证。真实模型修复调用 **尚未执行**，需 lead 单独授权；本文只记录离线准备、确定性测试与边界，不声称真实修复成功率。

- 历史两轮 v4 中 ready（v4-live run 1）与 scope（v4-stop-live run 3）的 `knowledge_search.auxiliaryQueries` 原提案均被冻结工具 Schema 拒绝；当前源码 Schema 同样拒绝。两者仅 `auxiliaryQueries.description` 文本不同，结构约束一致。
- 两条原提案在冻结/当前 Schema 下均为 `AGENT_INPUT_SCHEMA_INVALID`；把该字段仅包成单元素数组后，`GraphToolArgumentRepair.requirePreserved` 与两个 Schema 均通过。
- 离线 prepare 成功构造两条修复请求；与 evidence 独立重建的 repair-path 对比：context 逐字节一致，prompt 仅 `Map.of` 工具定义 key 顺序不同（key 顺序经规范化后逐字节一致）。该差异是生产模板的 JVM-salted `Map.of` 序列化风险，不是修复规则差异；诊断记录实际请求哈希并显式报告差异原因。
- 真实模型修复效果（形状、Schema、单次外呼上限）由 live 诊断覆盖；系统约束（工具只执行一次、Run 级唯一授权、改值/预算/未知响应接管、故障恢复）由确定性离线测试覆盖，不由本诊断替代。

## 实现与夹具

- 生产 prompt/context 组装抽取为 `agent-engine/src/main/java/.../graph/GraphModelPrompt.java`，`GraphCognitionGateway.prepare()` 只保留 provider/model/tool 解析并调用同一实现；修复开关与 input 提取也共享（`GraphToolArgumentRepair.enabled`、`GraphModelPrompt.input`）。抽取不改变文本/条件/顺序；`toolRepair` 与 memory 模型检查以 lambda 在原本位置执行。
- 独立诊断 `scripts/demo/DiagnoseToolArgumentRepair.java`：默认包 main，参数 `fixed-input.json output-dir sourceCommit [provider.json --live]`；离线 prepare 不读 provider 配置、不连数据库；live 先写 `started`、单次调用、超时/未知不重发、不执行第二次修复。
- 夹具 `docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json`：
  - 版本/工具快照/memory policy/图制品来自 repair 批次（`agent_definition_version id=2`，含 `x-graph-tool-argument-repair:{"version":1}`，artifact `40ec7390…`）；ready/scope 输入、被拒原响应、历史请求标识来自历史库；
  - binding 的 `run_id/input_ref/artifactDigest` 引用 repair 批次（run 1/3；输入与历史 ready/scope 相同），`subject_ref/processInstanceId/deadline_epoch_ms` 为合成值；`provenance` 明确“不是恢复历史 Run”。诊断不从 run_id 重算 input_ref；
  - 脱敏：`originalResponse` 移除 `provider_request_id`；原响应哈希按脱敏对象计算（ready `fe5cbfad…`、scope `753a65e4…`），raw DB `response_json` 哈希另记（ready `b430d2d6…`、scope `812af7ef…`）；`originalContentSha256` 不变；
  - `currentInputSchema` 为 Java 文本块有效值（634 字符）；冻结快照仍是生产权威；差异仅为 `auxiliaryQueries.description`；
  - `offlineExpectedRepair` 仅离线单测使用；live 诊断代码不读取。

## 离线验证结果

环境：JDK `runtime/jdk25.0.5_1`；Java 测试使用 15433 专用测试 PostgreSQL 的临时 schema；离线 prepare 不连库。

1. 全类基线 `GraphPersistenceIntegrationTest`（140 用例）因每个用例重建 schema 极慢，按 lead 决定在完成前终止（记录 `baseline-terminated.txt`；**不是测试通过**，无 surefire 报告）。改用官方门禁同款定向方法。
2. 定向回归（抽取后）：`GraphPersistenceIntegrationTest` 8 个门禁方法（`isolatedVerification`、`memoryV2SearchPageReplayAndIndependentValidationBudget`、`acknowledgedCandidateSurvivesRestartAndCommitsExactlyOneCompletion`、`invalidToolArgumentsPersistStopWithoutWaitingForDeadline`、`toolArgumentRepairIsSingleDurableAndBudgeted`、`v2PermanentProviderRejectionPersistsStopAndCompletesWithoutAnotherModel`、`v1PermanentProviderRejectionPreservesLegacyWireBehavior`、`v2TransientProviderFailureDoesNotBecomeAPermanentStop`）+ `GraphToolArgumentRepairTest`（11）+ `GraphToolArgumentRepairFixedInputTest`（3）+ `GraphModelPromptTest`（1）：**Tests run: 44, Failures: 0, Errors: 0, Skipped: 0；BUILD SUCCESS**。
3. 夹具修订后复跑三个单测类：`GraphToolArgumentRepairFixedInputTest` 3、`GraphModelPromptTest` 1、`GraphToolArgumentRepairTest` 11：**15/15 通过，BUILD SUCCESS**。
4. 离线 prepare（`DiagnoseToolArgumentRepair`，输出目录全新，不调用模型）：ready/scope 均 `PREPARED_NOT_EXECUTED`、`physicalCalls=0`、`repairCallsStarted=0`、exit 0；原提案在冻结/当前 Schema 下均为 `AGENT_INPUT_SCHEMA_INVALID`；`toolSchemaDifferences=["/properties/auxiliaryQueries/description"]`；fixture SHA-256 `1e8e1910…`。
5. 与 evidence 独立重建对比（`summary.cases[].evidenceRepairPathComparison`）：
   - context 哈希 ready `ce8dd4ce…`、scope `a1b586a1…` 完全一致；
   - prompt 在工具定义 key 规范化后哈希 `8cd652d0…` 与 evidence 一致；
   - 实际 `requestFingerprint` 因 `Map.of` key 顺序（JVM salt）与 evidence 期望（ready `6bd3d6b5…`、scope `19feb72e…`）不同，`difference=ONLY_TOOL_DEFINITION_KEY_ORDER_MAP_OF_JVM_SALT`；不得把该差异视为配置/内容不一致。
   - 说明：evidence 逐字节重建旧/当前首轮 prompt 的 `request_content_digest`、`configuration_digest`、`estimated_input_tokens` 均与历史 manifest 精确匹配；本诊断使用当前生产代码重建修复请求，因此不声称是旧 prompt 回放。`Map.of` key 顺序对生产 `configuration_digest` 的可复现性是一个独立风险，建议后续单独评估硬编码 key 顺序；本次抽取未改变该行为。

## 覆盖映射

| 事实 | 离线证据 | 真实模型诊断 |
| --- | --- | --- |
| 原提案被 Schema 拒绝（冻结/当前） | `GraphToolArgumentRepairFixedInputTest`、离线 prepare | 同一夹具固定输入 |
| 仅改形状且通过 Schema | `GraphToolArgumentRepairFixedInputTest`（期望形状） | live：`shapeOnly` 与 `schemaPassed` 分别记录 |
| 改值/删字段/加字段/换工具/批内顺序/未完成或二次形状修改被拒 | `GraphToolArgumentRepairFixedInputTest`、`GraphToolArgumentRepairTest` | 不负责（live 只单次验证结果） |
| 工具只执行一次、Run 级唯一授权、修复后 replay 不重发 | `GraphPersistenceIntegrationTest#toolArgumentRepairIsSingleDurableAndBudgeted`、Python `test_tool_argument_repair_preserves_grant_and_counts_across_recovery` | 不覆盖（诊断不执行工具、不写账本） |
| 预算不足/改值拒绝/未知响应接管/冷恢复 | 上述 Java 五场景（valid/invalid/changed/budget/unknown）与 Python grant/repair/tool 崩溃恢复 | 不覆盖 |
| 完整 Flowable/Worker/DB 交接 | 现有完整五例批次；如需隔离 DB+固定 provider 代理端到端，另行授权 | 不覆盖 |
| 真实模型修复效果 | 仅 live 两候选 | 单次外呼、120s、8192、8/4 预算 |

## 命令

```powershell
# 定向测试（测试库变量来自 config/evaluation-v2-database.json，不打印）
$env:JAVA_HOME = '...\runtime\jdk25.0.5_1'
mvnw.cmd -pl agent-engine -am test '-Dtest=GraphPersistenceIntegrationTest#isolatedVerification+memoryV2SearchPageReplayAndIndependentValidationBudget+acknowledgedCandidateSurvivesRestartAndCommitsExactlyOneCompletion+invalidToolArgumentsPersistStopWithoutWaitingForDeadline+toolArgumentRepairIsSingleDurableAndBudgeted+v2PermanentProviderRejectionPersistsStopAndCompletesWithoutAnotherModel+v1PermanentProviderRejectionPreservesLegacyWireBehavior+v2TransientProviderFailureDoesNotBecomeAPermanentStop,GraphToolArgumentRepairTest,GraphToolArgumentRepairFixedInputTest,GraphModelPromptTest' '-Dsurefire.failIfNoSpecifiedTests=false'
# 离线 prepare（CP 取 workflow-boot Surefire java.class.path）
java -cp "$CP" scripts/demo/DiagnoseToolArgumentRepair.java docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json <new-output-dir> <sourceCommit>
```

离线门禁 `scripts/demo/check-evidence-verification.py` 已加入 `GraphToolArgumentRepairFixedInputTest` 与 `GraphModelPromptTest`，无跳过；实际执行结果见部署根目录门禁记录。

## 未决与限制

- 真实模型只会在 lead 授权的 live 运行中调用；live 前须重编译 `local-diag-permit` 的 `ProviderEndpointValidator` 覆盖类并置于 classpath 最前，且确保 `DIAG_APPROVED_HOST/IP` 仅在本机授权环境设置；不得关闭 TLS/私网检查。
- 本诊断不恢复历史 Run、不修改历史证据/旧批次、不进入自然五例。
- `Map.of` key 顺序导致同内容不同字节，属于生产可复现性风险；not fixed in this change to keep extraction behavior-equivalent.
- 完整类基线被终止；完整回归由 CI/离线门禁执行。本文不把终止写成通过。

## 文件

新增/修改：`GraphModelPrompt.java`、`GraphCognitionGateway.java`、`GraphToolArgumentRepair.java`、`GraphToolArgumentRepairFixedInputTest.java`、`GraphModelPromptTest.java`、`scripts/demo/DiagnoseToolArgumentRepair.java`、`scripts/demo/check-evidence-verification.py`、本夹具、本文、`docs/operations/remote-evidence-verification.md`。部署根目录设计说明：`tool-repair-diagnostic-20261223/design.md`。
