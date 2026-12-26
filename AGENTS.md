# AI 接手与本地运行

当前平台迁移到 V96。V95/V96 的[主子整组预算](docs/operations/agent-family-budget.md)默认关闭，仅对显式配置的 LangGraph v2 根版本启用。[外呼签名核销](docs/operations/version-runtime-and-call-reconciliation.md#v94-签名核销)默认关闭。主子 Agent 先读[设计和审查记录](docs/architecture/agent-delegation-recovery.md)，再按[远端验收说明](docs/operations/remote-agent-delegation.md)预检、发布和启动。真实模型只在远端显式启动。

V91 起，在 Agent 版本表单配置[工具范围、必需回执与可选前置工具](docs/operations/graph-tool-policy.md)。旧版策略兼容读取。远端按[V91 分组验收](docs/operations/remote-tool-policy-comparison.md)部署、启动和回传。

原文核验的独立部署、离线测试和真实模型回传见[执行说明](docs/operations/remote-evidence-verification.md)。

远端 RAG 评测先读 [执行与回传说明](docs/operations/remote-rag-evaluation.md)。使用统一分支和独立批次，保留失败分母；只向回答模型发送问题与检索正文。原保留集已按用户要求入库，不得再称未曝光盲测。

准备技术面试时，参考[技术面试与数字追问](docs/quality/agent-interview-guide.md)和[20 至 30 分钟模拟面试](docs/quality/agent-mock-interview.md)。直接讲架构取舍、代码机制、故障复盘和可复算的性能数据，省去业务故事。涉及时间先说明测量区间和目标，再比较排队、执行和下游瓶颈。区分部署配置、实测和容量推演。租户数与流程定义数无法直接推算流量。按单元核对任务到达、每家时效、故障时的可用槽和模型成本。每分钟 8 个任务仅用于检验原两槽配置的容量拐点，复算用 `python scripts/replay_graph_capacity.py --review`。

首次安装、配置、建库或启动，先读 [docs/operations/local-development.md](docs/operations/local-development.md)。如果本仓库位于产品根仓库的子模块中，同时阅读根仓库的 `docs/AI-BOOTSTRAP.md` 和 `release-manifest.json`。

运行环境以 pom.xml、Maven Wrapper、agent-runtime-langgraph/pyproject.toml 和 uv.lock 为准。修改配置/依赖/初始化步骤时同步维护运行指南与 .env.example。平台 DDL/必要种子数据统一由 platform-migrations 的版本化 Flyway 迁移管理，不另造手工业务数据 dump；不要修改已执行迁移、重置已有账号密码或把测试夹具导入日常业务库。

RAG400-v3 已提供真实向量缓存。远端重建测试索引及零补算执行先读 [缓存复用说明](docs/operations/reusable-rag-embeddings.md)；缓存缺失不能静默降级或混入合成向量。

当前四组正式入口为 `scripts/rag400/run-fourway.py`；固定说明在 `docs/operations/remote-rag-evaluation.md`。评分修订在 v3 的 `scoring-review-v1.json`，不得修改历史批次来重算分数。回答阶段不得读取或发送金标；请求内 E1 引用映射仅来自本次授权检索。
