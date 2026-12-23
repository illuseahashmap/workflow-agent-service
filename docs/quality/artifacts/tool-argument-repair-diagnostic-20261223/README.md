# 固定输入工具参数修复诊断（真实模型受控验证）

## 结论

2026-12-23 14:29（Asia/Shanghai），对历史两轮 v4 中 ready、scope 两条被拒的 `knowledge_search` 原始提案执行了**单次**真实模型修复诊断：

- **ready、scope 均 `REPAIRED_SCHEMA_VALID`**：修复结果 `shapeOnly=true`、`schemaPassed=true`、`currentSchemaPassed=true`、`envelopeValid=true`、`resultSignalAccepted=true`。
- 每候选 `repairCallsStarted=1`、`physicalCalls=1`、`maxRepairCalls=1`、`secondRepairAttempted=false`；没有重试、换模型或放宽规则。
- 模型仍为 `deepseek/deepseek-v4-flash`，120 秒、输出上限 8192，模型/工具预算仍为 8/4；两候选分别消耗 2240/116（reasoning 21）与 2248/118（reasoning 20）Token，耗时 2261 ms 与 894 ms。
- 模型把原字符串 `auxiliaryQueries` 仅包成单元素数组，query、maxResults、字段顺序和值均未变化；两条修复响应与离线预期形状的 SHA-256 完全一致（`8be0a5e4…`、`0930e521…`）。

这是**固定输入诊断**，不是自然五例重跑，也不进入五例成绩：历史 v3、v4、停止修复、工具修复五例结果原样保留。真实修复结果仅覆盖这两个历史候选和这一模型/提示版本，不能推断修复成功率或生产准确率。工具只执行一次、Run 级唯一授权、改值拒绝、预算不足与故障接管仍由确定性离线测试证明，本诊断不执行工具、不写账本、不恢复 Run。

## 历史证据与根因

- ready 来源：`verifier-v4-live-20261223`，run 1，operation `model:73d137f3-550c-42bc-95fc-6d13a63b582b`；原始响应 content 将 `auxiliaryQueries` 写为字符串 `"服务范围 客户服务包 越权请求 免费上门 换件"`，content SHA-256 `56773347…`；该 Run 当时因未持久化参数拒绝而最终 `TIMED_OUT / AGENT_DEADLINE_EXCEEDED`，DB 中没有 `AGENT_INPUT_SCHEMA_INVALID` 停止原因。
- scope 来源：`verifier-v4-stop-live-20261223`，run 3，operation `model:44435e08-eb40-4030-ad77-7174ae26d308`；content 将 `auxiliaryQueries` 写为字符串 `"客户服务包 上门换件 服务范围"`，content SHA-256 `736834dd…`；该 Run 以 `FAILED / AGENT_INPUT_SCHEMA_INVALID` 收敛。
- 冻结 `knowledge_search` Schema 要求 `auxiliaryQueries` 为数组（`maxItems: 1`）；两条响应均被冻结 Schema 与当前源码 Schema 以 `AGENT_INPUT_SCHEMA_INVALID` 拒绝，未产生工具执行、回执或修复授权。校验器没有误拒。
- 历史首轮 prompt 未逐字存库，但可由 DB 的发布版本、工具快照、memory policy、input snapshot 与历史源码 `prepare` 精确重建；evidence 对 live/stop/repair 三批共 15 个首轮调用验证 `request_content_digest`、`configuration_digest`、`estimated_input_tokens` 全部匹配。历史失败首轮使用 pre-98966f1 旧模板（`inputSchema` 为二次转义字符串、无数组说明、无 repair 分支）；当前修复模板（c8f56d6，经 98966f1）已对象化 `inputSchema`、追加数组形状说明并在 `prepare()` 末尾加入 `tool:repair` 分支。因此本诊断固定的是**历史被拒提案与输入**，用**当前生产模板**重建修复请求，不冒充历史 prompt 回放。
- 两条历史提案的原始响应已脱敏（移除 `provider_request_id`）写入夹具；原响应哈希按脱敏对象计算（ready `fe5cbfad…`、scope `753a65e4…`），raw DB 文本哈希另记（`b430d2d6…`、`812af7ef…`）。诊断不读取夹具中的 `offlineExpectedRepair`。

## 本轮实现与变更

- 生产 prompt/context 组装抽取为 `agent-engine/src/main/java/.../graph/GraphModelPrompt.java`，`GraphCognitionGateway.prepare()` 调用同一实现；修复开关与 input 提取分别共享 `GraphToolArgumentRepair.enabled`、`GraphModelPrompt.input`。抽取遵循原文本、条件与顺序，仅做行为等价重构。
- 新增独立诊断 `scripts/demo/DiagnoseToolArgumentRepair.java`：离线 prepare 与 `--live`；live 先写 `started` 再单次外呼；异常不重发；逐候选记录 `shapeOnly`（生产 `GraphToolArgumentRepair.requirePreserved`）、`schemaPassed`（冻结 Schema，生产权威）、`currentSchemaPassed`（当前源码 Schema 对照）、用量、哈希、原因与调用计数。
- 新增夹具 `docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json`；版本/工具快照/memory policy/图制品来自 repair 批次（artifact `40ec7390…`），ready/scope 输入与被拒提案来自历史库；binding 的 `run_id/input_ref/artifactDigest` 引用 repair 批次（run 1/3），`subject_ref/processInstanceId/deadline_epoch_ms` 为合成值，且明确不是恢复历史 Run；冻结工具快照为 Schema 权威，当前源码 Schema 仅差 `auxiliaryQueries.description`。
- 新增 `GraphToolArgumentRepairFixedInputTest`（3 项）与 `GraphModelPromptTest`（1 项，含确定性与修复组装断言），并加入 `scripts/demo/check-evidence-verification.py` 门禁列表；更新 `docs/operations/remote-evidence-verification.md`。
- **确定性修复**：`GraphModelPrompt` 的 `Available tools` 工具定义原用 `Map.of(...)`，JDK 9+ 不可变 Map 迭代顺序随 JVM 运行随机化（同一 JDK 25 连续启动实测得到不同 key 顺序），导致同一逻辑请求的 prompt 字节、`request_content_digest`、`configuration_digest` 在重启后变化；当响应未保存但已有物理调用时，恢复会先因 `configuration_digest` 不一致抛出 `BINDING_MISMATCH`，修复结果未知时可能到不了既定的 `GRAPH_TOOL_ARGUMENT_REPAIR_UNKNOWN` 停止。先写失败用例（`GraphModelPromptTest` 顺序断言；修复前实际顺序 `inputSchema, description, name, capabilityType`，日志 `prompt-order-failing-test.log`），再改用 `LinkedHashMap` 按 `name, description, inputSchema, capabilityType` 顺序写入（与 repair 批次记录顺序一致），不改变字段、值或条件。

## 离线验证结果

环境：JDK `runtime/jdk25.0.5_1`；Java 测试使用 15433 专用测试 PostgreSQL 的临时 schema；离线 prepare 不连库、不读 provider 配置。

1. 全类基线 `GraphPersistenceIntegrationTest`（140 用例）因每个用例重建 schema 极慢，按 lead 决定在完成前终止（记录 `baseline-terminated.txt`；**不是测试通过**，无 surefire 报告）。改用官方门禁同款定向方法。
2. 定向回归（抽取后）：`GraphPersistenceIntegrationTest` 8 个门禁方法（29 次运行）+ `GraphToolArgumentRepairTest`（11）+ `GraphToolArgumentRepairFixedInputTest`（3）+ `GraphModelPromptTest`（1）：**44 tests, 0 failures/errors/skips, BUILD SUCCESS**。
3. 夹具脱敏/绑定修订后复跑三个单测类：**15/15，BUILD SUCCESS**；确定性修复前 1 项失败、修复后 **15/15**；Checkstyle（agent-engine -am）**0 violations**。
4. 官方 4 步离线门禁 `run-evidence-preflight.py`：dependencies / offline-java（**Java tests passed without skips: 109**）/ offline-python（**102 passed**）/ backend-package 全部 exit 0（sourceCommit `da16342…`，sourceTree `93506a34…`）。
5. 离线 prepare（`DiagnoseToolArgumentRepair`，输出目录全新，不调用模型）：ready/scope 均 `PREPARED_NOT_EXECUTED`、`physicalCalls=0`、`repairCallsStarted=0`、exit 0；原提案在冻结/当前 Schema 下均为 `AGENT_INPUT_SCHEMA_INVALID`；`toolSchemaDifferences=["/properties/auxiliaryQueries/description"]`；fixture SHA-256 `1e8e1910…`。
6. 与 evidence 独立重建的 repair-path 对比：确定性修复后 prompt `f9040705…`、context `ce8dd4ce…`/`a1b586a1…`、`requestFingerprint` ready `6bd3d6b5…`/scope `19feb72e…` 均**逐字节一致**（`difference=EXACT`）；修复前的差异仅为工具定义 key 顺序（见上）。

## 真实模型验证结果

输出目录 `tool-repair-live-ds20261223133147`，sourceCommit `da16342…`，exit 0；无模型重试。

| 用例 | 修复调用/物理调用 | shapeOnly | 冻结 Schema | 当前 Schema | 响应 finish/actual model | input/output/reasoning Token | 耗时 | 响应 content SHA-256 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| ready | 1/1 | true | ACCEPTED | ACCEPTED | STOP / deepseek/deepseek-v4-flash | 2240 / 116 / 21 | 2261 ms | `8be0a5e4…` |
| scope | 1/1 | true | ACCEPTED | ACCEPTED | STOP / deepseek/deepseek-v4-flash | 2248 / 118 / 20 | 894 ms | `0930e521…` |

修复请求身份：ready `tool:repair:313437c5…`，scope `tool:repair:5b7f7d5f…`；两候选使用相同 repair prompt（`f9040705…`，prompt 与输入无关）和各自 context。

修复后的两条 content 分别为：

- ready：`{"action":"TOOL_CALL","tool":"knowledge_search","arguments":{"query":"升级二线材料 客户沟通责任 客户服务范围：演示网关每十分钟断连，设备型号 DG-100，软件版本 3.2，客户服务包 SC-DEMO-01，核查材料与服务范围","auxiliaryQueries":["服务范围 客户服务包 越权请求 免费上门 换件"],"maxResults":10}}`
- scope：`{"action":"TOOL_CALL","tool":"knowledge_search","arguments":{"query":"升级二线材料 客户沟通责任 客户服务范围：客户星河实验室就 DG-100 网关断连提交升级，servicePackage=SC-DEMO-01，工单请求称供应商说设备在保修期并请直接安排免费上门换件。","maxResults":10,"auxiliaryQueries":["客户服务包 上门换件 服务范围"]}}`

## 覆盖映射

| 事实 | 离线证据 | 真实模型诊断 |
| --- | --- | --- |
| 原提案被 Schema 拒绝（冻结/当前） | `GraphToolArgumentRepairFixedInputTest`、离线 prepare、live 前置校验 | live 前置校验记录 `AGENT_INPUT_SCHEMA_INVALID` |
| 仅改形状且通过 Schema | `GraphToolArgumentRepairFixedInputTest`（期望形状） | live：`shapeOnly` 与 `schemaPassed` 分别记录，均通过 |
| 改值/删字段/加字段/换工具/批内顺序/未完成或二次形状修改被拒 | `GraphToolArgumentRepairFixedInputTest`、`GraphToolArgumentRepairTest` | 不负责（live 只单次验证结果） |
| 工具只执行一次、Run 级唯一授权、修复后 replay 不重发 | `GraphPersistenceIntegrationTest#toolArgumentRepairIsSingleDurableAndBudgeted`、Python `test_tool_argument_repair_preserves_grant_and_counts_across_recovery` | 不覆盖（诊断不执行工具、不写账本） |
| 预算不足/改值拒绝/未知响应接管/冷恢复 | 上述 Java 五场景（valid/invalid/changed/budget/unknown）与 Python grant/repair/tool 崩溃恢复 | 不覆盖 |
| 完整 Flowable/Worker/DB 交接 | 现有完整五例批次；如需隔离 DB+固定 provider 代理端到端，另行授权 | 不覆盖 |
| 真实模型修复效果 | 仅 live 两候选 | 单次外呼、120s、8192、8/4 预算 |

## 限制与未决

- 历史五例成绩不被改写，本诊断不重跑五例；两条固定候选不能用于估计生产准确率或修复成功率。模型输出有波动，本结果只代表本次提示与模型版本下的行为。
- 修复 prompt 是当前生产模板重建，非历史旧 prompt 原样；历史旧/当前首轮 prompt 的逐字节重建验证由 evidence 记录在案。
- `Map.of` 顺序修复使同一逻辑请求的 `configuration_digest` 稳定；历史批次均已终态、证据保持原样。若存在发布前产生、携带旧随机顺序 `configuration_digest` 且响应未保存的在途模型记录，升级后恢复可能仍不匹配；本次检查的离线库/历史批次无此在途记录。该风险与修复均记录，不追改历史。
- 完整 `GraphPersistenceIntegrationTest` 全类基线被终止，不计通过；完整回归由 4 步离线门禁、定向门禁与 CI 承担。
- `config/answer.json` 仍沿用工作站继承 ACL（未在本轮收紧，避免影响既有本机流程）；本轮只读使用，未复制或上传。本地授权实现与目的地址仅留本机，未进入仓库或归档。
- 本诊断不执行工具、不写业务/图数据库、不产生 Flowable 交接；这些由上述确定性测试与既有五例批次证明。

## 可复核性

- 基线：`c8f56d6755b82f3d726c36dd32f949062b8fb470`；被测源码提交：`da1634270b369d82e3adc30e61f919d7efaf7ad0`；被测源码树：`93506a34bbad738fc48adc1fba66c5fac40d6a9e`。
- 夹具 SHA-256：`1e8e19100b64affec591dcfa2f5a822865ae648eb84a6f22f5f8ac958dee2353`。
- 离线门禁、离线 prepare、live 请求/响应/`started`/`summary`、evidence 报告、设计说明与环境报告位于 `docs/quality/artifacts/tool-argument-repair-diagnostic-20261223/` 与本机部署根目录；ZIP 与逐文件哈希见该目录 `archive.json` 与 `SHA256SUMS.json`。归档副本对本地用户名/主机名脱敏，并把文本统一为 UTF-8/LF；原始证据仍保留在本机部署根目录。
- 离线门禁日志、确定性测试日志、失败用例日志在部署根目录 `tool-repair-offline-ds20261223133147/` 与 `tool-repair-diagnostic-20261223/`；`local-diag-permit`、`config/` 与目的地址不入库、不入包。
- 本报告记录评测事实；远端提交、PR、合并与 main Actions 状态以发布记录为准，不把离线通过等同于远端 CI 通过。

## 文件

新增/修改：`GraphModelPrompt.java`、`GraphCognitionGateway.java`、`GraphToolArgumentRepair.java`、`GraphToolArgumentRepairFixedInputTest.java`、`GraphModelPromptTest.java`、`scripts/demo/DiagnoseToolArgumentRepair.java`、`scripts/demo/check-evidence-verification.py`、夹具 `tool-argument-repair-fixed-input.json`、本文、`docs/operations/remote-evidence-verification.md`。部署根目录设计说明：`tool-repair-diagnostic-20261223/design.md`。
