# 主子 Agent 远端真实模型验收

本轮只需要一个已启用的模型。父子共享平台内现有 Provider 凭据。验收用一条独立的客服手动测试，核对“远郊能否安排免费上门”。专家掌握例外条款和核验码，主 Agent 只能在成功取得专家意见后作答。目标是验证 Java、LangGraph Worker、检查点恢复、单名额交接和实际模型选人。这个用例不依赖向量库、客服演示数据或人工负责人，不测检索质量，也不代表已在真实 Flowable 工单中完成验收。

只有带 `--start-case` 才启动真实模型任务。正常预计 3 次模型调用，父组上限 5 次，子自身上限 2 次，主逻辑工具 1 次。父 240 秒，子最多 90 秒，预留父收尾 45 秒。外部请求超时仍可能计费。测试库、配置、状态和回传报告请与日常业务隔离。

本轮默认验收使用 `--bind-results`，把 `decision` 和 `reviewCode` 两个必填字段设为由 Java 核对的专家结论。开启隔离 Worker 时每次交接都在新进程恢复。旧版本、旧制品和已有状态保持原配置，不在旧目录上执行新版验收。

## 1. 检出确定版本

```sh
git clone --branch codex/integration-hardening --recurse-submodules https://github.com/illuseahashmap/workflow-agent.git
cd workflow-agent
git submodule update --init --recursive
python scripts/check-release.py
git rev-parse HEAD
git submodule status
cd workflow-agent-service
uv sync --project agent-runtime-langgraph --frozen --group dev
uv run --project agent-runtime-langgraph --frozen python -m unittest discover -s scripts/demo -p 'test_*.py'
```

已有干净检出时先在产品根目录切换同一分支、`git pull --ff-only`，再从子模块更新开始。不要用 `--remote` 替换产品锁定的提交。下文命令在后端根目录执行。准备 JDK 25、uv、Python、PostgreSQL、Redis 和两个独立数据库，参见[安装与启动](local-development.md)。

**离线复验**使用隔离环境，不需要模型 Key。按[离线检查](remote-evidence-verification.md#1-离线检查)配置测试专用 PostgreSQL 18 + pgvector，设置 `WORKFLOW_LANGGRAPH_JDBC_URL`、`WORKFLOW_LANGGRAPH_JDBC_USER` 和 `WORKFLOW_LANGGRAPH_JDBC_PASSWORD`。另设 `WORKFLOW_LANGGRAPH_CHECKPOINT_DSN` 指向可丢弃的测试检查点库。不能连接后续真实业务或真实验收库。隔离实例使用测试专用的 `postgres` 管理角色，夹具要创建数据库、临时 schema 和角色，切换身份验证行级权限。不要给日常应用账号提权。

有 Docker 的机器在服务根目录运行下列一条命令。它会跑 Worker 线程与隔离进程、脚本测试、图恢复、调用容量、权限、Flowable、迁移以及 Spring HTTP 单槽主子交接。脚本只为本次进程启用 HTTP 探针，使用模拟 Provider。缺报告、漏方法、跳过和失败均不通过。

首次使用空的测试检查点库时，`--init-test-checkpoints` 显式运行官方表迁移。已由迁移账号初始化时可省略此参数。此选项仅限隔离测试库，运行时 Worker 不执行建表。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-evidence-verification.py --with-delegation --init-test-checkpoints
```

没有 Docker 时保留下面三项，回传时标出未覆盖的容器用例。最后一项应运行直接委派和一次改派两个参数用例且零跳过。Windows 使用 `mvnw.cmd`。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-evidence-verification.py
(cd agent-runtime-langgraph && uv run --frozen pytest tests/test_worker.py tests/test_worker_isolated.py -q)
sh mvnw -pl agent-engine -am test '-Dtest=GraphPythonRecoveryIntegrationTest#pythonDelegationSharesSingleSlotThroughWorkerHandoff' -Dsurefire.failIfNoSpecifiedTests=false
```

## 2. 启动部署

1. 使用独立验收库。Java 由 Flyway 自动迁移到 V96。整组上限默认关闭，专项用例先按[整组预算部署与验收](agent-family-budget.md)准备价格、签名和草稿配置。V94 的[签名核销](version-runtime-and-call-reconciliation.md#v94-签名核销)为可选功能，常规主子验收保持关闭。V92 负责父子关系、准入和停止，V93 注册内置委派工具及租户授权。已有 V91 环境按正常迁移升级，不能修改原迁移。确认目标租户允许 `delegate_agent`，已有版本不需要重发。
2. 本轮 Worker 源码已变。按[制品生成](run-memory-v2.md)为实际部署版本生成指纹，不沿用旧摘要，不修改历史 Run。`WORKFLOW_GRAPH_ARTIFACT_DIGEST`、`GRAPH_ARTIFACT_DIGEST` 和下方 `artifactDigest` 三者一致。若部署使用 `GRAPH_MEMORY_MANIFEST`，Java 和 Worker 使用同一份新清单。旧的活跃 Run 应继续由匹配旧制品的 Worker 处理，或先排空。
3. 按[图宿主](graph-dispatch-host.md)启用 `WORKFLOW_GRAPH_ENABLED=true`，配置 Java 和 Python 匹配的 Worker 凭据，设置 `GRAPH_GATEWAY_URL`、独立的 `WORKFLOW_LANGGRAPH_CHECKPOINT_DSN`。首次使用由迁移账号初始化检查点。只在隔离本机使用回环 HTTP，Java 和 Worker 两端都显式开启回环开关。出站模型地址仍遵循平台原有策略。
4. Java 启动后，使用平台管理员在资源设置核对目标租户的 `PROVIDER` 映射。`target` 是 Provider ID 的十进制字符串，指向可用且 `maxCalls` 大于零的物理资源。无需为 `delegate_agent` 创建外部工具资源。确认模型有结构化响应能力、权限和额度。脚本只读取资源配置，不改写平台上限。
5. 用 `GRAPH_WORKER_SLOTS=1` 启动一个匹配制品的 Worker 以观察串行交接。这个变量只限制该进程，不能证明数据库也限为 1。严格单名额由上方跨进程离线测试验证。共享环境不要下调其他租户的配额。

```sh
# 仅首次初始化独立检查点库
uv run --project agent-runtime-langgraph --frozen python -c "import os; from workflow_agent_runtime.postgres import initialize_checkpoint_store; initialize_checkpoint_store(os.environ['WORKFLOW_LANGGRAPH_CHECKPOINT_DSN'])"
# 单独终端运行 Worker
GRAPH_WORKER_ISOLATED=true GRAPH_WORKER_STALL_SECONDS=120 GRAPH_WORKER_SLOTS=1 uv run --project agent-runtime-langgraph --frozen python -m workflow_agent_runtime
```

## 3. 先发布，后启动

把下方 JSON 保存在仓库外。`baseUrl` 填 Java 服务根地址，省去前端代理的 `/api`。填真实的管理员用户名、Provider 数字 ID、模型 ID 和 64 位小写十六进制制品指纹。密码通过 `WORKFLOW_DEMO_ADMIN_PASSWORD` 注入，模型 Key 仍只留在平台。

```json
{
  "baseUrl": "http://127.0.0.1:8080",
  "username": "admin",
  "passwordEnv": "WORKFLOW_DEMO_ADMIN_PASSWORD",
  "providerId": 1,
  "model": "替换为已启用的模型名称",
  "artifactDigest": "替换为本轮制品的实际指纹"
}
```

```sh
CFG=/absolute/external/delegation.json
STATE=/absolute/external/bound-001/state.json
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-delegation.py --config "$CFG" --state "$STATE" --bind-results
```

PowerShell 可用 `$CFG = 'D:\external\delegation.json'` 和 `$STATE = 'D:\external\bound-001\state.json'`。脚本预检管理员权限、当前租户及 Provider 映射，依次创建并发布 `delegation_support_specialist_v2` 和 `delegation_support_parent_v2`。如需复测 v1，使用原部署和原状态，去掉两条命令的 `--bind-results` 并确保配置不含 `bindResults: true`。应返回 `PUBLISHED` 及两个版本 ID。已存在同名定义而没有匹配状态时停止，不能覆盖旧版本。保留状态和同目录的 `.lock` 文件，使用同机本地文件系统。不同机器或不同状态文件之间没有互斥保证。

**下列命令会使用真实模型并可能产生费用。**

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-delegation.py --config "$CFG" --state "$STATE" --bind-results --start-case --wait-seconds 300
```

同一状态已有 Run ID 时只继续查询。等待超时保留状态，重新执行同一命令。若启动回包丢失且状态仅为 `pending`，停止自动提交，在运行列表按定义和时间核对。不要删除状态重发。脚本遇到配置漂移、失败或未确认会报错退出。某一前提不具备时，回报具体缺失配置，勿自行换其他 Provider 或修改业务库。

## 4. 通过条件和回传

- 在前端或版本接口核对主管版本的 `toolPolicy.delegation.result_fields` 为 `["decision","reviewCode"]`。确认两端 `executionBackend=LANGGRAPH`，子任务 `delegationOutcome=SUCCEEDED` 且 `delegationReceived=true`。三个条件由新版脚本自动检查。主模型篡改关键结论时应在 Java 端得到 `GRAPH_DELEGATION_RESULT_CONFLICT`，离线测试已覆盖，禁止放宽约束重跑。
- 末行 `PASSED`。父触发类型为 `MANUAL_TEST`，仅有一个 `DELEGATED` 子，别名 `service_area`。双方输入一致，输出均为 `{"decision":"MANUAL_REVIEW","reviewCode":"AREA-R7"}`，状态均为 `SUCCEEDED / SUCCESS`。
- 父只有一个 `delegate_agent` 工具回执，子无工具回执。父模型记录跨至少两个执行代次，子有自己的模型记录。双方都有 `COMMITTED`，实际模型尝试合计不超过 5。前端在父详情打开子，再返回父，核对相同 ID 和状态。
- 一并回传实际的 Worker 模式、停滞阈值、父子代次、耗时和是否发现 `STALL_TIMEOUT`、`LEASE_LOST` 或未知许可。若有失败，附脱敏错误码、Run ID 和步骤位置，不提交模型密钥、Cookie、数据库连接串和脚本状态文件。
- 单例用于链路冒烟。专家选错、超时、撤权、暂停、硬停止和改派限额由离线故障测试覆盖，不能把单例通过率作为模型的普遍可靠性。

可用具备只读权限的验收账号在对应租户执行以下 psql 查询，先给 `root_id` 设置脚本返回的父 ID，并设置 `tenant`。输出不含原始工具内容。未知调用可能尚未有用量，不能当作零费用。

```sql
SELECT r.id, r.parent_run_id, r.trigger_type, r.delegation_expert, r.status, r.error_code,
       e.generation, d.completion_status, s.reason,
       count(c.call_attempt_id) FILTER (WHERE o.kind='MODEL') AS model_attempts,
       count(u.call_attempt_id) FILTER (WHERE o.kind='MODEL') AS settled_models,
       sum(u.input_tokens) AS input_tokens, sum(u.output_tokens) AS output_tokens
FROM agent_run r
JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
JOIN agent_graph_dispatch d ON d.tenant_code=r.tenant_code AND d.run_id=r.id
LEFT JOIN agent_graph_run_stop s ON s.tenant_code=r.tenant_code AND s.run_id=r.id
LEFT JOIN agent_graph_budget_operation o ON o.tenant_code=r.tenant_code AND o.run_id=r.id
LEFT JOIN agent_graph_budget_call c ON c.tenant_code=o.tenant_code AND c.run_id=o.run_id AND c.operation_id=o.operation_id
LEFT JOIN agent_graph_budget_usage u ON u.tenant_code=c.tenant_code AND u.run_id=c.run_id AND u.call_attempt_id=c.call_attempt_id
WHERE r.tenant_code=:'tenant' AND (r.id=:root_id OR r.parent_run_id=:root_id)
GROUP BY r.id,r.parent_run_id,r.trigger_type,r.delegation_expert,r.status,r.error_code,e.generation,d.completion_status,s.reason
ORDER BY r.id;
```

回传到本分支新批次报告时写明三仓提交、制品指纹、模型名称、测试时间、通过或失败、父子 ID、代次、工具数、模型调用数、耗时和可获得的 Token 统计。失败附阶段、错误码、脱敏 traceId 和是否已产生调用。保留失败样本。不要提交凭据、内网地址、原始配置、状态、数据库快照或完整敏感日志。故障判定参见[主子 Agent 设计与审查](../architecture/agent-delegation-recovery.md)。
