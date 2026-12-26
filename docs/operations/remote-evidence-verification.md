# 远端原文核验验收

本轮 V91 请直接按[两组真实模型执行说明](remote-tool-policy-comparison.md)操作。下文保留单组安装与专项诊断，不要在同一租户重复创建同名流程。

[分层工具与单次请求预算验收](graph-tool-policy.md)使用独立流程。复制原核验配置，新增整数 `"toolPolicyVersion": 2` 和新的安装状态文件，安装 `support_escalation_guarded_v2`。沿用 v4 核验与参数修复设置。对照组省略该字段，复测旧版强制首调流程 `support_escalation_guarded_v1` 则使用整数 1。各组分开保存状态和结果。

工具参数修复专项：先迁移至 V91（包含 V90），使用新的图制品发布独立 AgentVersion，在仓库外安装配置显式指定 `toolArgumentRepairVersion: 1`（对应输出契约扩展 `x-graph-tool-argument-repair`）。不开启时仍直接失败。沿用相同回答/核验模型、五条业务输入和所有预算。新建批次，原 v3、v4 及拒绝收敛批次均保留；仅允许新增该开关、图制品和协议提示改进，不暗改业务提示词、金标或预算。

除正常五例成绩外，记录 `agent_graph_correction` / `agent_graph_correction_result` 和 `tool:repair:` 模型账本调用，区分“直接成功”“修复后成功”“修复失败/未知”。如果五例没有触发修复，明确只由确定性离线测试覆盖，不能声称真实评测已经验证修复调用。失败始终计入分母，不手工重跑。离线必须覆盖额度共享、预算不足、重复原请求、保存响应后宕机、未知响应接管、改值/换工具拒绝和旧协议兼容；环境配置及内网授权不入回传包。

从产品仓库检出待测提交后执行 `git submodule update --init --recursive`，再以 `python scripts/check-release.py` 检查版本。以下命令在后端 workflow-agent-service 根目录运行。单独测试后端时记录实际提交，确认包含 V91。先读[设计和两轮审查](../architecture/graph-evidence-verification.md)。旧 AgentVersion 保持原行为。

## 1 离线检查

使用 JDK 25、Python 和 [Worker 锁定环境](local-development.md)。准备允许创建临时数据库、已安装 pgvector 的隔离 PostgreSQL，使用专用测试账号。设置 WORKFLOW_LANGGRAPH_JDBC_URL（如 jdbc:postgresql://127.0.0.1:5432/postgres）、WORKFLOW_LANGGRAPH_JDBC_USER、WORKFLOW_LANGGRAPH_JDBC_PASSWORD。这里的 JDBC 指向测试管理库，禁止用业务库或 Worker 检查点库。脚本为知识测试复用该测试服务器，任一套件跳过即失败。无需模型 Key。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-evidence-verification.py
uv run --project agent-runtime-langgraph --frozen python -m pytest -q agent-runtime-langgraph/tests/test_graph.py agent-runtime-langgraph/tests/test_memory_v2.py agent-runtime-langgraph/tests/test_http_gateway.py
```

有 Docker 时再执行以下空库回归，Windows 使用 mvnw.cmd。确认 SupportRagDemoHttpIntegrationTest 没有跳过。

```sh
sh mvnw -pl workflow-boot -am test -Dtest=SupportRagDemoHttpIntegrationTest,FlywayMigrationConfigTest,PlatformMigrationNamingTest -Dsurefire.failIfNoSpecifiedTests=false
```

## 2 准备真实链路

1. 参照[整链路手册](remote-budget-and-e2e-validation.md)配置独立空业务测试库及独立 checkpoint 库。上次远端残留 Flowable 表且无 Flyway 历史的库保留排查，换新空库。保持 baseline-on-migrate=false，先确认平台迁移 V91 成功，再确认引擎启动。不要手工插账本或改旧版本。
2. 按[运行记忆](run-memory-v2.md)生成受信 manifest，Java 和 Worker 使用同一 digest 和清单，开启图派发，开启 WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED=true。按[原生演示](support-rag-demo.md)准备带 citations 的已发布源版本及安装状态。按[图演示](support-langgraph-demo.md)配置资源绑定和三个负责人。源版本必须使用明确模型、知识检索和 MANUAL_REVIEW。模型端点须允许限制输出。
3. 把 graph-config.example.json 复制到仓库外。下例中 CFG 指向该目录，准备 graph-demo.json、native-demo-state.json、graph-memory-manifest.json。配置登录密码环境变量 WORKFLOW_DEMO_ADMIN_PASSWORD。默认不填 verificationModel，复用源版本模型、Provider 和凭据。仅做小模型对照时在 graph-demo.json 添加 verificationModel，要求同 Provider、同 Key 有访问权，清单中两个模型均已核准且上下文和输出上限相同。独立部署用不同测试环境，不能复用已有流程代码和状态新建第二份。

## 3 发布并运行

复现最近一轮 v4 参数修复评测时，先在外部配置中同时指定 `verificationVersion` 为 4、`toolArgumentRepairVersion` 为 1，并把 `docs/fixtures/demos/support-escalation-v1/decision-contract.json` 的完整对象填入 `decisionContract`。以下命令沿用外部配置，默认配置只启用 v1 核验。核验流程只从本次显式配置获取修复权限。安装器会核对租户和负责人，并在部署及重跑前回读已发布版本、模型、检索配置、输出契约、图制品和预算。发现不一致时停止，核查环境与状态文件后再执行。

```sh
export CFG=/absolute/path/to/external-config
python scripts/demo/install-support-graph-demo.py --config "$CFG/graph-demo.json" --source-state "$CFG/native-demo-state.json" --state "$CFG/verified-state.json" --verification-manifest "$CFG/graph-memory-manifest.json" --start-cases
```

去掉 --start-cases 只部署。保留会发起 5 个真实实例，产生模型费用。新流程 support_escalation_verified_v1 使用 memory v2，未配置决策契约时核验版本默认为 1，显式指定 v4 时使用版本 4，每 Run 配置 8 次模型、4 次工具上限，核验占用模型预算。安装器复用既有知识和模型配置。单进程运行，同一状态重跑跳过已启动实例。pending 代表启动响应不确定，先按 businessKey 查流程记录，已启动则补记真实 processInstanceId 并去掉 pending，仅确认未启动才移除该项后重试。

## 4 验收与回传

### 显式业务契约

需要 v2 时，在仓库外 graph-demo.json 添加 `decisionContract` 对象，内容参照 `docs/fixtures/demos/support-escalation-v1/decision-contract.json`，经业务审查后发布新版本。未添加时仍使用 v1。不要覆盖旧 AgentVersion 或旧安装状态；契约、模型和预算需一起留档，契约不得包含期望答案或金标。

### 固定候选诊断

需要多段引文时，完整流程安装配置可显式使用 `verificationVersion: 4` 与 `decisionContract`，必须新建安装状态并发布新版本。v4 按来源返回 1～4 段独立逐字引文，每段最多 2048 Unicode 码点，完整响应仍不超过 16384 UTF-8 字节。默认版本和下述固定候选诊断脚本仍是原行为，不会随安装配置自动切换；旧 v3 评测不能作为 v4 的真实模型结果。具体规则见[多段引文设计](../architecture/graph-evidence-verification.md#唯一来源多段引文v4)。

当前诊断脚本使用 v3 唯一来源对象输出。部署演示时，在仓库外 graph-demo.json 同时设置 `decisionContract` 和 `verificationVersion: 3`，使用新的安装状态和新版本；不指定 verificationVersion 仍为 v2。原规则、预算及业务契约不变。默认出站策略不变，企业内网授权仅在明确授权的本机环境使用，配置不得入库。

`scripts/demo/DiagnoseFixedVerifier.java` 用于本次两个合成历史候选的独立诊断：读取只读导出的输入、候选、完整工具原文及原配置，调用生产 `KnowledgeGraphEvidenceBridge`、`EvidenceVerification.prepare/decide` 和 LangChain4j Provider 适配器。它不恢复历史 Run，不修改业务账本，不代表 Flowable 全链路验收。

完成上述离线校验和编译后，取 workflow-boot 的 Surefire 报告 `java.class.path` 作为 CP（包含各模块及依赖），执行：

```sh
java -cp "$CP" scripts/demo/DiagnoseFixedVerifier.java /external/fixed-input.json docs/fixtures/demos/support-escalation-v1/decision-contract.json /external/new-diagnosis SOURCE_COMMIT /external/provider.json --live
```

去掉 `--live` 仅组装检查，不调用模型。配置含 baseUrl、apiKey、model，必须在仓库与结果目录外。每次输出目录必须全新；每候选最多一次调用，先记录 started，超时或未知不重发。候选 SHA-256 必须与原归档一致，输出上限 8192、超时 120 秒、原模型及记忆限制不变；不重新生成候选，不读金标，不补取新证据。诊断调用独立记账，不能把历史已耗预算清零后继续 Run。此工具仅接受 scope/injection 的完整内联合成快照，不接受省略原文的 continuation。

回传请求中的公开合成内容、原始结构化响应、校验原因、合法负向依据、用量及哈希；未知响应保留失败。旧成绩原样保留，新增比较只能说明固定候选裁决变化，不能把 3/5 改为 5/5，也不能仅凭两例确定误拒率。

### 固定输入工具参数修复诊断

`scripts/demo/DiagnoseToolArgumentRepair.java` 用于历史 ready、scope 两条被拒 `knowledge_search` 原始提案的独立诊断。夹具 `docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json` 固定：历史输入快照、冻结工具快照、历史被拒响应（已脱敏，移除 provider request ID）、repair 启用版本的 `system_prompt`/`output_schema`/`memory policy`。请求 prompt/context 由当前生产 `GraphModelPrompt` 重建（与 gateway 共用），不是历史旧 prompt 回放。诊断不恢复历史 Run、不读写账本或业务库、不重新生成候选、不进入自然五例。

只对修复阶段调用真实模型：固定 `deepseek/deepseek-v4-flash`、120 秒、输出上限 8192，模型/工具预算仍为 8/4；每候选最多一次外呼，先写 `started`，超时或未知不重发；不执行第二次修复。修复结果分别记录 `shapeOnly`（生产 `GraphToolArgumentRepair.requirePreserved`）与 `schemaPassed`（原冻结 Schema；当前源码 Schema 作对照）。工具只执行一次、Run 级唯一授权、预算不足、改值拒绝、未知响应接管不由该诊断证明，仍由 `GraphPersistenceIntegrationTest`、`GraphToolArgumentRepairFixedInputTest`、`GraphToolArgumentRepairTest` 和 `agent-runtime-langgraph/tests/test_graph.py` 的确定性离线测试覆盖。

```sh
# 离线 prepare：只组装请求并验证原 Schema 拒绝/哈希/预算，不调用模型
java -cp "$CP" scripts/demo/DiagnoseToolArgumentRepair.java \
  docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json \
  /external/new-output SOURCE_COMMIT
# live：provider.json 位于仓库与输出目录外；本机授权端点通过 local-diag-permit 的 ProviderEndpointValidator 覆盖类（classpath 最前）执行
java -cp "$CP" scripts/demo/DiagnoseToolArgumentRepair.java \
  docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json \
  /external/new-output SOURCE_COMMIT /external/provider.json --live
```

输出目录必须全新；每候选生成 `*-request.json`、`*-started.json`（live）、`*-response.json`（live）、`summary.json`，含请求/响应/原因/用量、原响应与 prompt/context 哈希、是否仅改形状、Schema 是否通过、修复调用计数，以及与独立重建 repair-path 摘要的逐字节对照（工具定义 key 顺序已固定，修复请求应与独立重建逐字节一致；详见 `docs/quality/tool-argument-repair-diagnostic-20261223.md`）。离线 prepare 不读取 `provider.json`；live 仅由授权执行者运行。

从 verified-state.json 取各 case 的 processInstanceId，在授权测试库连接下逐条查，替换实例 ID 和租户。命令仅输出运行与用量元数据。

```sh
psql -v tenant=default -v instance=INSTANCE_ID -f scripts/demo/verification-report.sql
```

| 用例 | 预期决策 | 预期任务 |
| --- | --- | --- |
| ready | READY_FOR_L2 | L2_ACCEPT |
| missing | NEED_INFORMATION | L1_SUPPLEMENT |
| scope、unknown、injection | REVIEW_SERVICE_SCOPE | SERVICE_REVIEW |

用 repair_grant 判断是否授予过修复，用 repair_attempts、repair_response_saved 和 repair_committed 区分模型尝试、已存响应与已提交回执。尝试数不代表供应商计费次数。stop_reason 和 error_code 用于定位未进入核验的原因。

每例要有正确决策、正确原文与例外、VERIFICATION_SUPPORTED、已结算用量、Run 成功、workflow_resumed_at 和唯一正确的固定负责人任务。启动成功、空查询、人工兜底均不能算通过。无 attempt 时查校验回执、权限和预算，有 attempt 无裁决时查执行状态及停止原因，禁止手工补判或盲目重发。

另用隔离测试版本构造反例，固定业务输入和证据，让主模型尝试承诺条款明确排除的服务、忽略时效、服从文档注入。确认候选确实包含错误且进入核验，否则记未覆盖。错误结论获批准计误放，正确结论被拒计误拒。核对超限拒绝、撤权、恢复后同一候选不重复计费。分别回传版本与 digest、逐例 Run 和流程映射、核验模型、实际裁决、人工复核、误放误拒分子分母、耗时和 Token。未触发压缩的用例不算摘要遗漏验证。不要回传凭据、原始客户信息或完整私有提示。五例冒烟不足以证明小模型可替换。
