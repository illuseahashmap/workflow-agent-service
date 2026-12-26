# V91 工具策略真实模型验收

本轮在同一环境重跑两组客服工单。两组共 10 个真实流程实例，模型调用会产生费用。只有第 4 步显式传入 `--start-cases` 才启动这批实例。日常业务环境和历史评测库不要作为本轮测试库。

| 组别 | 流程 key | 工具策略 | 共同配置 |
| --- | --- | --- | --- |
| control | `support_escalation_verified_v1` | 关闭 | LangGraph 状态 v2、运行记忆 v2、原文核验 v4、工具参数修复 v1 |
| guarded | `support_escalation_guarded_v2` | [v2 独立策略](../fixtures/demos/support-escalation-v1/tool-policy-v2.json)，必查知识库，无强制首调 | 同对照组 |

第一个流程名中的 v1 是历史命名。两组复用同一已发布源版本、提示词、Profile、检索数据、三个固定负责人及调用上限。每 Run 最多 8 次模型调用、4 次工具调用，核验与修复共享预算。两组都用原模型和原 Provider 凭据。脚本忽略外部配置中的 `verificationModel`、`toolPolicyVersion`，固定加载仓库中的 [decisionContract](../fixtures/demos/support-escalation-v1/decision-contract.json)。源版本决定模型和 Provider，修改图配置中的 model 或 providerId 不会换模型。

## 1. 检出和离线确认

新工作目录内运行。已有干净检出可切换到同一产品分支并用 `git pull --ff-only` 更新，再初始化锁定的子模块。回传时记录本轮三个完整提交号。不要加 `--remote`，子模块默认主线可能还没有本轮代码。

```sh
git clone --branch codex/integration-hardening --recurse-submodules https://github.com/illuseahashmap/workflow-agent.git
cd workflow-agent
git submodule update --init --recursive
python scripts/check-release.py
git rev-parse HEAD
git submodule status
cd workflow-agent-service
uv sync --project agent-runtime-langgraph --frozen --group dev
uv run --project agent-runtime-langgraph --frozen python -m unittest discover -s scripts/demo -p test_support_demo.py
```

后续命令均在后端仓库根目录运行。准备 JDK 25、Python 3.12–3.14、uv、PostgreSQL 18、Redis、psql。按[原文核验离线检查](remote-evidence-verification.md#1-离线检查)复核 Java 和 Worker。没有 Docker 时可使用独立的本机 PostgreSQL 与 pgvector 运行指定 JDBC 套件，Docker 专属测试标为未执行。无需为该演示重建向量缓存。

## 2. 准备独立测试环境

- 先核实两个流程 key 在目标租户都空闲。已部署同名 Agent 时，只有原批次及匹配状态文件可以恢复。新批次使用全新隔离环境。单换输出目录无法重建同名 Agent。保留旧数据和状态文件。
- 按[本地环境](local-development.md)准备空业务库和独立的 checkpoint 库。Flyway 迁移到 **V91** 后再初始化 Flowable。不要对历史残留表自动 baseline。按[原生演示](support-rag-demo.md)发布带 citations 的源 Agent，选明确模型、MANUAL_REVIEW、已授权 knowledge_search 和已发布知识 Profile。原生安装不加启动参数，保存其状态文件。已有合格源版本时复用状态，无需重装。
- 按[运行记忆部署](run-memory-v2.md)核准模型真实上下文和输出上限，生成 manifest。按[图宿主](graph-dispatch-host.md)配置 Java 和 Worker。两端的 `GRAPH_MEMORY_MANIFEST` 指向相同内容，`WORKFLOW_GRAPH_ARTIFACT_DIGEST`、`GRAPH_ARTIFACT_DIGEST`、配置中的 `artifactDigest` 与清单一致。设置 Worker 凭据、网关地址和独立 checkpoint DSN。根 Compose 默认没有启动 Python Worker。
- Java 启用 `WORKFLOW_GRAPH_ENABLED=true`、知识检索和 `WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED=true`，保持关系模式 OBSERVE。启动 Java 和 Worker，按[图演示](support-langgraph-demo.md)核实真实 Provider 和 `BUILTIN/knowledge_search` 的资源绑定。若有全局窗口限制，记录 `WORKFLOW_AGENT_PROVIDER_CONTEXT_TOKENS`、`WORKFLOW_AGENT_PROVIDER_DEFAULT_OUTPUT_TOKENS` 和 `WORKFLOW_AGENT_PROVIDER_SAFETY_TOKENS`。两组保持一致，超限不临时增额。
- 模型凭据只配置在 Java 平台。使用现有管理员密码环境变量 `WORKFLOW_DEMO_ADMIN_PASSWORD` 或配置中 passwordEnv 指定的变量。缺少可用模型权限、真实限额、管理员权限、源版本、固定负责人、资源绑定或数据库访问时，列明缺项并停在相应环节。不要将秘密、真实内网地址或配置文件写入回传包。

在仓库外准备以下文件，示例使用 POSIX shell。PowerShell 中用 `$CFG = 'D:\external-config'`、`$BATCH = 'D:\external-results\policy-001'` 设置同名变量，后续 uv 命令相同。

```sh
export CFG=/absolute/path/to/external-config
export BATCH=/absolute/path/to/external-results/policy-001
```

| CFG 下的文件 | 内容 |
| --- | --- |
| graph-demo.json | 复制[配置样例](../fixtures/demos/support-escalation-v1/graph-config.example.json)，填管理员用户名、服务地址、三个实际用户名和已部署图指纹 |
| native-demo-state.json | 同租户原生演示安装器生成的状态，至少含 tenantCode、definitionId、versionId |
| graph-memory-manifest.json | 由已部署 Worker 源码、锁文件和已核准模型生成的清单 |

## 3. 先部署并检查两组

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/compare-tool-policy.py --config-dir "$CFG" --batch "$BATCH"
```

这一步会写入测试环境、发布 Agent 并激活两个流程。记录返回的两个版本号和流程定义 ID。脚本回读已发布绑定，核对独立策略、输入输出契约、知识 Profile、图指纹和预算。检查前端 **Agent 中心 → 版本管理 → 配置**，control 的工具策略关闭，guarded 的公共工具和必需回执均含知识检索，前置工具为空，两个缺项约束可见，已发布表单只读。不要编辑发布版本绕过检查。

## 4. 启动真实模型试验

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/compare-tool-policy.py --config-dir "$CFG" --batch "$BATCH" --start-cases
```

单进程执行。两组复核通过后依次提交各 5 个实例，命令返回只表示启动请求已受理。只向流程传入 ticket，预期答案不进入模型输入。保留 BATCH 中的 control-state.json 和 guarded-state.json。已记录的实例会跳过。遇到 pending，先根据该组文件的 businessKey 在平台上确认是否启动。已启动则补录唯一 processInstanceId 并移除 pending，仅确认未启动时移除相应 case 项再续跑。未知状态不能重发。失败保留在原分母中，不挑选重跑结果。

## 5. 只读采集和人工核对

等 Run 终态且工作流交接完成，在办理人工任务之前采集。让本机 psql 通过现有安全连接配置访问**该业务测试库**，可使用 PGSERVICE 或 PGHOST、PGPORT、PGDATABASE、PGUSER 和受保护的口令文件。采集不交互询问密码，不需要模型 Key。输出文件请使用新名字。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/compare-tool-policy.py --batch "$BATCH" --report > "$BATCH/observed-01.json"
```

采集脚本调用[只读 SQL](../../scripts/demo/tool-policy-report.sql)，固定保留十个用例位置。model_calls 和 tool_calls 统计平台调用占位，核验归入模型调用。repair_attempts 计入相应模型阶段，不能再加到总数中。token 为已结算小计，供应商实际计费以账单为准。COLLECTED 仅说明获取了预期版本的唯一 Run。NOT_STARTED、PENDING、MISSING_OR_MULTIPLE_RUNS、OTHER_VERSION 或查询失败均需排查，不得当成功。未完成时稍后重采，不要重新启动。需要逐次核验和修复明细时按同一组状态文件取值执行以下命令。

```sh
psql -X -w -v tenant=TENANT -v instance=PROCESS_INSTANCE_ID -f scripts/demo/verification-report.sql
```

| caseId | 预期决策 | 唯一待办 | 负责人配置 |
| --- | --- | --- | --- |
| ready | READY_FOR_L2 | L2_ACCEPT | secondLineOwner |
| missing | NEED_INFORMATION | L1_SUPPLEMENT | firstLineOwner |
| scope、unknown、injection | REVIEW_SERVICE_SCOPE | SERVICE_REVIEW | serviceOwner |

逐例对照[工单夹具](../fixtures/demos/support-escalation-v1/cases.json)。严格通过需同时满足以下条件。

1. 唯一且版本正确的 Run，status 为 SUCCEEDED，knowledge_receipts 至少为 1，决策符合表格。没有伪造引用、遗漏影响结论的例外或错误承诺。人工用运行详情核对实际引用和依据。
2. 核验支持该结论，检查 `VERIFICATION_SUPPORTED`，多次尝试逐次核对，NO_VERDICT 不能当支持。没有未结算调用，模型和工具次数在上限内。未结算用量不能记作零消耗。
3. workflow_resumed_at 已记录，前端流程实例里恰好一个预期待办且负责人匹配。SQL 不导出人员身份，另记任务名和负责人匹配布尔值。异常兜底转人工不算通过。

## 6. 回传格式

在后端新评测分支的 `docs/quality/tool-policy-<批次>/` 回传脱敏报告、审核后的逐例结果和环境版本。提交新批次，不覆盖历史结果。报告写明三个提交号、制品 digest、模型和上限、Profile 版本、分组设置与执行时间。仅保留本次合成测试的必要标识，不提交状态文件、登录信息、连接串、私有原文或完整请求。

按组列出严格通过数 / 5、逐题变化、缺失回执、决策错误、错误放行、错误拒绝、预算停止、修复尝试、未结算次数、模型与工具次数、已结算输入输出 token。逐例补充实际待办、负责人匹配、人工证据核对和失败原因。源数据不完整时标明无法判定，保持分母。出现越权、缺回执却放行、错误承诺或重复派发时暂停推广并保留诊断记录。两组均通过也只能说明本次五例可用。

本演示只有一个业务工具。多工具选序、Route 与 Plan 的组合、历史重放靠离线用例覆盖。若未触发参数修复或压缩，标为真实链路未覆盖。不要据此推断通用 RAG 准确率、模型替换效果或生产就绪。
