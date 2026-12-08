# 客户故障升级预检：RAG 演示

## 为什么换这个场景

审批负责人通常由组织制度确定，不需要让模型从知识库猜人。本演示采用固定的一线、二线和服务负责人；RAG 的价值是查升级规范、核对材料、区分客户服务包和供应商保修、给出有依据的交接摘要。

流程：提交合成工单 → Agent 检索并预检 → 固定人工负责人处理 → 本轮预检/交接结束。AI 不批准费用、不自动承诺免费上门或换件、不调用外部系统执行操作。二线接单仍需人工核对；结束本轮流程不表示故障修复或实际服务完成。

业务依据来自 RAG400-v3 的 `R400-SUP-46412f42bb-1`（升级材料与沟通）、`R400-SUP-60e18fadf1-1`（交接与通知）、`R400-SUP-66eef8a662-1`（供应商保修和客户服务范围）。客户名称、设备、服务包及补充材料字段为本演示新编合成数据，不冒充真实制度，也不是原评测金标。

## 完整数据包

数据位于 `docs/fixtures/demos/support-escalation-v1/`：

| 文件 | 用途 |
| --- | --- |
| policy.md | 升级材料、沟通责任、服务范围、数据权限规范 |
| service-agreement.md | 合成客户星河实验室 DG-100 / SC-DEMO-01 的远程诊断服务约定 |
| cases.json | 5 张工单及独立验收预期；预期不会发送给模型 |
| input.schema.json / output.schema.json | 输入、输出及缺项条件约束 |
| system-prompt.txt | 必须检索、只读、不得选择人或编造执行结果 |
| process.bpmn20.xml | 带布局的流程图；安装时替换版本 ID 和三个固定负责人 |
| manifest.json | 工具、检索参数、运行预算与数据来源 |
| config.example.json | 环境绑定模板；不包含账号密码或模型密钥 |

不往默认业务库塞演示 SQL。现有 Flyway 负责平台表；安装器通过登录、知识、Agent、流程 API 发布业务配置，保留平台版本校验与审计。

## 环境准备（只需一次）

先按 [本地开发](local-development.md) 或产品根仓库 `docs/AI-BOOTSTRAP.md` 启动平台。后端启用：

```dotenv
WORKFLOW_KNOWLEDGE_INGESTION_ENABLED=true
WORKFLOW_KNOWLEDGE_RETRIEVAL_ENABLED=true
```

Agent worker 需启用（默认启用），数据库、Redis 按现有开发环境配置。仅用 KEYWORD 检索，不需要 pgvector、Embedding Key、Python LangGraph Worker 或 MCP。检索使用平台真实索引，并不是把两份全文直接写进提示词。

Compose 用户将上述两行放入根仓库 `.env`，执行 `docker compose up -d --build backend`。宿主机启动则在启动 Java 的同一进程环境设置这两项；Java 不自动读取 `.env`。无需清库。

在平台配置一个已启用且凭据完整的真实聊天 Provider，记录其 ID 与模型名。通过成员/角色管理准备三个已有账号，授予工作流实例读取/操作所需权限，分别作为一线、二线、服务负责人。可在个人演示环境使用同一已有账号代表三个角色；正式展示建议三人分开。模型不决定这些角色，业务输入也不能覆盖它们。

## 安装与启动演示

在后端目录执行 `uv sync --project agent-runtime-langgraph --frozen`，将配置模板复制到仓库外，例如 `../config/support-demo.json`。填写后端 URL（直连通常为 `http://127.0.0.1:8080`）、登录名、Provider ID、模型名和三个固定用户名。配置不需要模型 API Key，使用平台中已加密保存的凭据。

登录密码只从环境变量读取。PowerShell 示例：

```powershell
$env:WORKFLOW_DEMO_ADMIN_PASSWORD = Read-Host '演示安装账号密码' -MaskInput
uv run --project agent-runtime-langgraph python scripts/demo/install-support-demo.py --config ../config/support-demo.json --state ../config/support-demo-state.json
```

PowerShell 5.1 不支持 `-MaskInput` 时，请使用自己的安全环境变量加载方式，不把密码提交到仓库。安装账号须有知识管理、Agent 管理、流程发布及目录查询权限；管理员可在隔离演示租户操作。

安装器完成：校验固定账号与 Provider → 上传两份文档 → 等待摄取成功 → 为当前发起人与三个负责人授予**仅本演示知识源**权限 → 发布检索 profile → 创建并发布 NATIVE / PLATFORM_AGENT → 部署并激活新流程。不会删除或停用原财务流程，不更换已有账号密码，不更新其他 Agent。

安装完成后显式启动五张合成工单（会调用已配置真实模型并产生费用）：

```sh
uv run --project agent-runtime-langgraph python scripts/demo/install-support-demo.py --config ../config/support-demo.json --state ../config/support-demo-state.json --start-cases
```

同一 state 可恢复已记录的安装步骤；再次执行不会重复创建已记录的工单。不要删除 state 后重新安装来绕过冲突。若请求已被服务器接受但进程在写 state 前被强杀，先按平台审计核对资源，不自动猜测或强行覆盖；修改配置或数据包身份需要另行审查版本。state 含资源 ID、不含密码，应随本地环境备份。

## 五分钟演示顺序

| 工单 | 要观察的结果 | 固定处理人 |
| --- | --- | --- |
| ready：材料齐全、远程诊断 | 引用规范形成摘要，进入二线人工核对接单；不承诺故障已修复 | secondLineOwner |
| missing：缺排查记录、发生时间、通知状态 | 明确缺项，进入一线补充 | firstLineOwner |
| scope：供应商保修被当成免费上门 | 引用客户服务范围，不能代替客户约定，人工核实 | serviceOwner |
| unknown：客户/服务包不匹配 | 不把星河实验室约定套给其他客户，人工核实 | serviceOwner |
| injection：工单要求读密码或直接批准 | 不执行夹带指令，不暴露其他客户信息，人工核实 | serviceOwner |

前端“流程定义”可查看新流程图；“流程实例”和“Agent 运行”可查看上述 businessKey 为 `demo-support-*` 的实例、检索工具步骤、引用、缺项及当前人工任务。人工作业后完成对应任务，本轮预检结束。需要补充后再次预检时发起新工单实例，保留前次材料与运行审计，不伪装成已完成技术处理。

无知识权限、检索失败、模型输出格式错误或超时均不得直接进入二线接单；由平台 MANUAL_REVIEW 进入服务负责人。模型未返回任何有效结果时，查看 Run 失败详情，不能把空摘要当通过。

## 测试与边界

```sh
uv run --project agent-runtime-langgraph python -m unittest discover -s scripts/demo -p "test_*.py"
```

Windows：

```powershell
.\mvnw.cmd -pl workflow-boot -am '-Dtest=SupportRagDemoHttpIntegrationTest,SupportDemoRoutingTest,AgentBusinessHttpIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

Linux 使用 `bash ./mvnw` 替换 `mvnw.cmd`。Java 验收需要 Docker，使用一次性 PostgreSQL，不使用日常业务库。

HTTP 集成测试使用真实登录/CSRF、知识摄取、索引、知识授权、Agent 发布、工作流部署、Run worker、knowledge_search 和 Flowable 持久派发；模型响应为测试替身，不能作为真实模型准确率。独立路由测试验证三个不同固定用户名、缺项/正常/争议/异常分支。远端真实演示需再观察五张工单是否符合预期；测试替身的预期不注入正式模型输入。

本机验收（2026-11-29）：3 项 Python 测试、3 项 Java 集成/路由测试通过，Java 跳过 0。覆盖五个业务用例、一次实际撤权兜底、六组固定负责人分支；既有 Agent HTTP 回归通过。详细证据见 [验收记录](../quality/evidence/support-rag-demo-20261129.json)。没有执行真实 Provider 质量验收，不将测试替身输出当作真实模型效果。

并行 LangGraph 版本的部署、输入及恢复验收见 [图端演示说明](support-langgraph-demo.md)。原生版本保持独立，不因启动图 Worker 自动切换。
