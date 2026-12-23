# Workflow Agent 固定输入诊断：环境与运维核验报告

- 核验时间：2026-12-23 13:35–13:41（Asia/Shanghai）
- 核验人：envops（环境与运维核验）
- 部署根目录：`<local-user>\Documents\workorder\local-deploy\workflow-agent`
- 批次/工作树约定：`EVALUATION_BATCH=ds20261223133147`、`EVALUATION_REPO=<root>\worktree-ds20261223133147`、`EVALUATION_PYTHON_ENV=<root>\runtime\verifier-v4-env`、`EVALUATION_VERSION=4`
- 本报告性质：**只读核验**。未调用真实模型、未启动或停止任何服务/进程、未创建数据库/角色、未运行任何安装或评测脚本、未修改代码/配置/历史产物。数据库仅执行 `SELECT`。未输出配置内容、密钥、凭据、内网地址或完整环境变量。

---

## 0. 结论摘要

1. **固定输入诊断的最小环境已具备**：JDK 25、专测 PostgreSQL 17.5（127.0.0.1:15433）、Python/uv/Redis 二进制、Git、以及当前 c8f56d6 工作树均已在位；端口 16380/18180/18091 空闲；无残留评测 Java/Worker/Redis/Python 进程；C: 剩余约 98.81 GB。
2. **本轮固定输入诊断不需要新建 `evidence_business_<batch>`/`evidence_graph_<batch>`、不需要跑 Flyway/V90、不需要启动 Java 后端/Worker/Redis、不需要全量 `run-evidence-preflight.py`**。按 harness 已确认的设计：JDK 25 + 当前 worktree 编译 classpath + 仓库内脱敏夹具即可完成离线 prepare；仅在 lead 明确授权的 live 阶段，才额外需要仓库外 provider 配置（`config/answer.json`）与 `local-diag-permit` 的 ProviderEndpointValidator 覆盖。离线 prepare 不读取 provider 配置、不连 15433、不外呼。
3. **无硬性环境阻塞**。但存在需 lead 决策/注意的 3 个风险点：`config/answer.json` 的 ACL 未收紧（继承宽权限）；worktree 已出现未跟踪的新源码 `GraphModelPrompt.java`，导致“源码身份/40 位提交+树”与真实编译内容不一致的溯源风险；旧脚本普遍写死旧仓库/旧批次/旧地址，不能直接复用于本轮。
4. 历史批次库与历史结果目录完整保留；`20261223repair` 批次已应用 V90，其余历史批次停在 V89；目标新批次 `ds20261223133147` 的库尚不存在。**本轮不应创建它们。**

---

## 1. 环境核对（交接文档 vs 实测）

### 1.1 Git / 仓库

| 项目 | 交接基线/期望 | 实测 | 判定 |
| --- | --- | --- | --- |
| 部署根目录 | `<local-user>\Documents\workorder\local-deploy\workflow-agent` | 存在 | 一致 |
| 新工作树 | `worktree-ds20261223133147`，`origin/main` c8f56d6 | 存在；分支 `harness/ds20261223133147`；HEAD `c8f56d6755b82f3d726c36dd32f949062b8fb470`（Merge bounded tool repair and v4 evaluation (#9)）；`git write-tree`=`c072b904ee9ddb064b9a60a414d1e15fe6e9bc68` = HEAD tree | 一致，但见下方未跟踪文件 |
| 共享检出 `evaluation-v2` | 只借用 Git 元数据，不切分支、不覆盖 | HEAD `6afe31246554e9776c25257f668ca1dec147b68c`（非 c8f56d6），工作区干净；`origin` 为 `illuseahashmap/workflow-agent-service` | 符合“共享元数据”用法；不要在此切分支或覆盖 |
| 工作树洁净度 | 纯评测应使用干净 HEAD | 13:35 首次检查为干净；13:39–13:41 出现未跟踪文件 `agent-engine/src/main/java/io/github/illuseahashmap/agent/runtime/application/graph/GraphModelPrompt.java`（harness 说明为复用生产 prompt 的抽取，lead 已认可）；无 `target/` | **溯源差异/风险**，见 §5.1 |
| 工作树 target | 待编译 | 工作树无任何 `target/`；Maven wrapper 3.9.12 脚本与本地缓存存在（`.m2` 约 0.69 GB，wrapper dist 已有 apache-maven-3.9.12） | 首次编译需 Maven 执行；不能与 harness 当前测试并发 |

### 1.2 配置存在性、用途与 ACL（未打印任何内容）

| 文件 | 存在/大小 | 关键结构（仅字段名/布尔） | ACL 实测 | 判定 |
| --- | --- | --- | --- | --- |
| `config/answer.json` | 存在，136 B | 含 `baseUrl`、`model`、`apiKey` 三个字段（值未输出） | `AreAccessRulesProtected=False`，0 条显式 ACE，8 条继承 ACE（含 `CodexSandboxUsers` 与两个本机 SID 的 Modify，另有 SYSTEM/Administrators/当前用户 FullControl） | **未达到严格“权限受控”**；见 §5.2 |
| `config/evaluation-v2-database.json` | 存在，202 B | `purpose` 字段校验结果 = `ISOLATED_EVALUATION_SERVER`（True）；host 为回环、端口 15433、库名 `postgres`，与脚本断言一致（值未输出） | `AreAccessRulesProtected=True`，2 条显式 ACE（SYSTEM、当前用户） | 符合：用途正确、ACL 受控 |
| `config` 目录本身 | 存在 | — | `AreAccessRulesProtected=False`（继承 ACE 上表即来自该目录） | 风险背景 |
| 同类凭据文件对照 | — | `secrets.json`、`model-provider.json` | 两者均 `protected=True`（分别 3/2 条显式 ACE） | 说明 `answer.json` 是未收紧的例外 |

> 本次未读取/未输出 `answer.json`、`evaluation-v2-database.json`、`secrets.json` 等内容；仅用部署专用 Python 在内存中解析并输出布尔/字段名。`answer.json` 按脚本以 `utf-8-sig` 读取。

### 1.3 专用测试 PostgreSQL（127.0.0.1:15433）

| 项目 | 实测 | 判定 |
| --- | --- | --- |
| 运行状态 | 监听 127.0.0.1:15433，PID 53112，`runtime\pgsql17\bin\postgres.exe -D data/evaluation-v2-postgres -h 127.0.0.1 -p 15433`；另有 5 个 postgres 子进程 | 运行中，地址/端口符合 |
| 版本 | PostgreSQL 17.5 (x86_64-windows) | 与交接 17.5 一致 |
| pgvector | 扩展文件与默认版本 **0.8.2** 可安装；但 `postgres` 库与 6 个 `evidence_graph_*` 库均已装扩展只有 `plpgsql`，**未安装 `vector`** | 与交接“pgvector 0.8.2”按“可用”理解一致；实际未启用。证据链 `WORKFLOW_KNOWLEDGE_VECTOR_ENABLED=false`，非本轮阻塞 |
| 维护库 | 默认配置库为 `postgres`；`postgres` 为超级用户，其他业务/检查点角色均非 superuser | 符合隔离测试用途 |
| 数据库总数 | 14 个非模板库（除 `postgres`）：`budget_business_20261213`、`budget_graph_20261213`、6 个 `evidence_business_*`、6 个 `evidence_graph_*` | 与历史结果一致 |
| 历史 `evidence_business_*` | `20261222`、`20261222b`、`20261222c`、`20261223repair`、`20261223v4`、`20261223v4stop` 均存在，每库 `agent_run` 5 条 | 历史结果在库，只读核对 |
| 历史 `evidence_graph_*` | 与上表同 6 个批次一一对应 | 在库 |
| 历史迁移版本 | 上述 5 个历史业务库最新 Flyway = **89**；`20261223repair` 最新 = **90**（V90 成功 1 条） | 与交接一致：V90 只在修复批次落地过；本轮不新建库/不迁移 |
| 目标新批次库 | `evidence_business_20261223133147`、`evidence_graph_20261223133147` 均不存在 | 未污染；本轮无需创建 |

> 历史只读结果与交接登记一致：`verifier-v4-live-20261223`（ready run 1，`tool=knowledge_search`，`auxiliaryQueries` 为字符串）、`verifier-v4-stop-live-20261223`（scope run 3，字符串）；`verifier-v4-repair-live-20261223` 五例 `auxiliaryQueries` 均缺省，修复物理调用 0。仅解析历史归档 JSON 的字段类型，未打印完整响应。

### 1.4 端口 / 磁盘 / 进程

| 项目 | 实测 | 判定 |
| --- | --- | --- |
| 16380 / 18180 / 18091 | 均无监听、无任何 socket | 空闲 |
| 15433 | 仅 127.0.0.1 监听，PID 53112（专用 PostgreSQL） | 正常 |
| C: 剩余空间 | 98.81 GB / 349.69 GB；`Get-PSDrive`、CIM、`.NET DriveInfo` 三者一致；`fsutil` 返回 Access denied（改用上述可靠方法） | 充足 |
| D: 剩余空间 | 93.77 GB / 126.95 GB（参考，归档/文档盘） | 充足 |
| 残留 Java | 仅 1 个 `java.exe`（PID 90808，JDK21），父进程链为 Gradle 8.6 Daemon，**与 workflow-agent/评测无关**；无 JDK25 评测 Java | 无评测残留 |
| 残留 Worker/Python | 无 `python.exe`/`pythonw.exe` 进程；无 `workflow_agent_runtime`、`workflow-boot`、`WorkflowAgentServiceApplication` 进程 | 无残留 |
| 残留 Redis | 无 `redis-server` 进程 | 无残留 |
| 旧 PID 文件 | `backend.pid`(42048)、`frontend.pid`(82876)、`graph.pid`(85176)、`redis.pid`(34076) 对应进程均不存在 | 陈旧文件；未删除 |
| 环境变量 | 当前核验 shell 中未发现 `EVALUATION_*`、`DIAG_*` 变量（仅检查变量名、未打印值） | 执行前需显式设置 |

### 1.5 运行环境实际可用性

| 组件 | 实测路径/版本 | 判定 |
| --- | --- | --- |
| JDK 25 | `runtime\jdk25.0.5_1`；`java`/`javac` 均为 `25.0.5.1`（Corretto 25.0.5.1.2 LTS） | 可用 |
| 专用 Python 环境 | `runtime\verifier-v4-env\Scripts\python.exe`：Python 3.13.13，`__debug__=True`，psycopg 3.3.8、pytest 9.2.0、httpx 0.28.1；`import workflow_agent_runtime` 成功 | 可用（禁止 `-O` 的约束可满足） |
| 第二 Python 环境 | `runtime\python\Scripts\python.exe`：Python 3.12.16（`runtime\python` 是 venv，非根目录 python.exe） | 可用（uv 所在地） |
| uv | `runtime\python\Scripts\uv.exe` 0.12.6；不在 PATH | 可用（需绝对路径） |
| Redis 二进制 | `runtime\redis\redis-server.exe` 5.0.14.1；`redis-cli.exe` 存在 | 可用；未启动 |
| Git | `C:\Program Files\Git\cmd\git.exe` 2.36.1.windows.1 | 可用 |
| Maven | worktree `.mvn\wrapper\maven-wrapper.properties` → Maven 3.9.12；wrapper dist 已缓存；`.m2\repository` 存在（~0.69 GB，Spring Boot 父 POM 已缓存） | 具备编译条件；本次未编译 |
| uv 缓存 | `runtime\uv-cache` ~0.10 GB | 存在；离线门禁是否需联网未验证 |

---

## 2. 部署根目录脚本兼容性分析（重点：写死与可复用性）

> 所有脚本均为只读阅读；未执行其中会写目录/数据库/发请求的部分。

| 脚本 | 接受的参数/环境变量 | 写死/限制 | 对本轮固定输入诊断的结论 |
| --- | --- | --- | --- |
| `run-evidence-preflight.py` | `EVALUATION_REPO`（缺省 `evaluation-v2`）、`EVALUATION_PYTHON_ENV`（缺省 `runtime/evaluation-v2-env`）、`--output`（目录必须不存在） | 固定 4 步：uv sync、离线 Java（check-evidence-verification.py）、离线 Python pytest、backend-package；断言 `purpose` 与 JDBC 配置；写 `execution.json`（sourceCommit/sourceTree）；用 `runtime/python/Scripts/uv.exe`；不接收 `EVALUATION_BATCH`；耗时可能十余分钟 | **可用但非最小必需**。若使用，必须设 `EVALUATION_REPO`、`EVALUATION_PYTHON_ENV=runtime\verifier-v4-env`、全新 `--output`。注意：其 sourceCommit/sourceTree 只反映 HEAD+index，不包含未跟踪的新源码（如 `GraphModelPrompt.java`），且会与 harness 的 Maven 测试争用 target |
| `prepare-evidence-e2e.py` | `EVALUATION_REPO`（构建图制品）、`--batch`、`--output` | 拒绝覆盖 `config/evidence-e2e-{batch}.json`；创建 2 个库 + 4 个角色；**会真实访问 provider `/model/info` 端点**（即使不跑五例也会外呼）；`out.mkdir(exist_ok=True)` | **本轮不需要、不应执行**（新批次完整流程才用；且含外呼） |
| `prepare-evidence-migration-role.py` | `--batch`、`--output`、`--before-start` | 读 `config/evidence-e2e-{batch}.json`；无 `--before-start` 时复制 backend 日志并要求目标不存在；只做业务库 DML 授权；无 `EVALUATION_*` | 新批次安装步骤，**本轮不需要** |
| `install-evidence-demo.py` | `EVALUATION_REPO`、`--batch`、`--output`、`--verification-v4`、`--tool-argument-repair` | 要求 18180 后端健康、数据库、迁移到最新（V90）；会调用本机平台 API；读取 `answer.json` 并把 provider 凭据写入 `config/evidence-demo-{batch}/native-demo.json`；每批只应执行一次 | **本轮不需要、不应执行**；其生成目录含凭据，严禁归档 |
| `collect-bootstrap-live.py` | `EVALUATION_REPO`、`--output`、`--batch`、`--read-only` | 要求 `evidence-demo-{batch}/verified-state.json`、后端 18180、数据库；非 `--read-only` 时有“只允许取消 run id=5”的断言 | 仅完整流程采集用，**本轮不需要**；如未来使用只用 `--read-only` |
| `inspect-verifier-full.py` | `--batch` | 只读查询 `evidence_business_<batch>`；无 repo/env/output 参数 | 只读核对工具，非本轮必需；新批次未建库时不可用 |
| `summarize-verifier-full.py` | `EVALUATION_REPO`、`EVALUATION_VERSION`、`EVALUATION_OUTPUT`、`EVALUATION_BATCH`、`EVALUATION_OFFLINE` | **写死基线** `verifier-full-live-20261222` / `verifier-v4-live-20261223` 与旧批次 `20261222c`/`20261223v4`；`toolArgumentRepair` 统计只在 `new_batch=='20261223repair'` 分支；写 `comparison.json` 到输出目录 | **不能直接用于新批次**（与交接文档一致）；需新建独立副本/新参数；本轮固定输入诊断不产出五例对照，不使用 |
| `start-evidence-services.py` | `EVALUATION_REPO`、`EVALUATION_PYTHON_ENV`、`--batch`、`--output`、`--backend-only`、`--separate-migrations`、`--resume-deployment` | 启动 Redis 16380、后端 18180（`repo/workflow-boot/target/*.jar`）、Worker 18091；`GRAPH_WORKER_ID` 写死 `evidence-worker-20261222`；要求端口空闲、`config/evidence-e2e-{batch}.json` 与 manifest；读 admin 配置 | 仅完整流程用；**本轮不应启动** |
| `local-diag-permit/run-full.py` | `EVALUATION_REPO`、`EVALUATION_OFFLINE`、`EVALUATION_BATCH`、`EVALUATION_OUTPUT` | 要求 4 步离线门禁且源码提交/树一致、`git diff` 干净；读 `answer.json`；`DIAG_APPROVED_HOST` 从 baseUrl 取、**脚本内写死一个已批准的内网 IP**（不复述）；编译并运行 `LocalEgressProbe`；用 Popen 替换把后端启动改成 local classpath；随后调用 `start-evidence-services.py --separate-migrations`，**会启动 Redis/后端/Worker**（除非 `--backend-only`） | **不是固定输入诊断入口**；会启动完整服务，且依赖全量门禁；仅用于授权的完整流程 |
| `local-diag-permit/run-local.py` | **不读取任何 `EVALUATION_*` 环境变量** | 写死 `repo=root/evaluation-v2`、门禁 `verifier-unique-offline-20261222`、输出 `verifier-unique-live-20261222`（要求不存在）、固定输入 `verifier-fixed-input-20261222.json`；读 `answer.json`；编译 local permit；运行 `DiagnoseFixedVerifier.java`；同样写死已批准内网 IP | **不可原样复用**。其“只起 Java 诊断、不启服务/不连库”的模式正是本轮所需；需**新副本/新参数**（读取 `EVALUATION_REPO`/`EVALUATION_OFFLINE`/全新输出目录，或直接由 harness 入口脚本调用） |
| `local-diag-permit/ProviderEndpointValidator.java` | 读 `DIAG_APPROVED_HOST`、`DIAG_APPROVED_IP` | 本地替代生产 validator：仅允许精确 host+精确 IP、HTTPS、443（或默认端口）、禁止 userinfo/query/fragment；全部 DNS 应答必须等于批准 IP；构造要求 `allowPrivateNetworks=false`、`allowHttp=false` 且 env 非空。与当前 c8f56d6 生产类构造器/方法签名兼容（未实际编译，见 §5.4） | 仅 live 外呼时使用；覆盖类必须位于 classpath 最前；目录不得提交/归档 |
| `local-diag-permit/LocalEgressProbe.java` | 同上 | 正/负向端点与混合 DNS 断言；用于外呼前门禁 | 仅 live 前使用 |

### 2.1 与旧固定输入夹具的关系（重要）

- 部署根现有 `verifier-fixed-input-20261222.json` 的 `cases` 是 **`scope` + `injection`**，对应“原文核验固定候选（证据核验 v1→v3/v4）”；`scripts/demo/DiagnoseFixedVerifier.java` 明确只接受 `scope`/`injection`，并校验历史 v1 policy、120s/8/4/8192 预算。
- **它不是本轮的“ready/scope 工具参数修复”夹具**。仓库中未发现现成的 ready/scope 工具参数修复固定输入夹具。按交接文档“先确认是否已有夹具，没有则按任务授权新增”，需要新增（evidence 的 task-1 正在产出脱敏夹具，harness 的 task-2 新增 `scripts/demo/DiagnoseToolArgumentRepair.java` 与夹具）。
- 历史原始提案可定位（已只读核对）：ready 在 `verifier-v4-live-20261223` run 1 / operation `model:73d137f3-550c-42bc-95fc-6d13a63b582b`；scope 在 `verifier-v4-stop-live-20261223` run 3 / operation `model:44435e08-eb40-4030-ad77-7174ae26d308`；均为 `knowledge_search` 的 `auxiliaryQueries` 字符串。对应历史库与归档均在。

---

## 3. 本轮固定输入诊断的最少环境步骤（推荐路径）

> 依据 harness 2026-12-23 的确认：诊断离线 prepare **不连数据库、不启后端/Worker/Redis、不读 `config/answer.json`**；live 才需要仓库外 provider 配置 + local permit 覆盖；不连 15433、不建 `evidence_*` 库、不跑 Flyway/V90。仓库内新增：`scripts/demo/DiagnoseToolArgumentRepair.java`、脱敏夹具、`GraphModelPrompt.java`（prompt 组装抽取，lead 已认可）。

### 3.1 必需（最小）

| 步骤 | 操作 | 环境变量/参数（仅名称） | 检查点 |
| --- | --- | --- | --- |
| 0 | 确认本轮 live 授权；本报告核验阶段不做外呼 | — | 授权明确到“固定输入修复诊断、2 个候选、每候选最多 1 次” |
| 1 | 冻结并记录源码身份：`git -C <worktree> rev-parse HEAD`、`git status --porcelain`、未跟踪文件清单与 SHA-256；决定是否提交抽取/诊断代码（见 §5.1） | `EVALUATION_REPO` | HEAD 为 40 位哈希；未跟踪文件被显式记录；不使用 `run-full.py` 的 `git diff` 检查代替 |
| 2 | 等待 harness 的基线测试/Maven 完成（当前正在 15433 的 postgres 临时 schema 上跑 `GraphPersistenceIntegrationTest`）；**不要并发在同一 worktree 编译/测试** | — | 无并发 Maven；数据库仅临时 schema |
| 3 | 用 JDK25 编译当前 worktree 并得到诊断 classpath：`mvnw.cmd -pl agent-engine -am test-compile`（或 harness 提供的既有验收 classpath；如诊断引用 workflow-boot 类则按 harness 要求扩展） | `JAVA_HOME=<root>\runtime\jdk25.0.5_1`；`PATH` 前置 JDK25 bin | 编译成功；classpath 含当前 worktree 的 `agent-engine/target/classes` 与所需依赖 |
| 4 | 离线 prepare（不读 provider 配置、不连库、不外呼）：`java -cp <CP> scripts/demo/DiagnoseToolArgumentRepair.java <fixture> <全新输出目录> <sourceCommit>` | `EVALUATION_REPO`；输出目录命令行指定且必须全新 | 输出目录全新；`summary.json` 为离线模式；无 started/response；`physicalCalls` 为 0 或不存在；候选 SHA-256 与夹具一致 |
| 5 | 仅在明确授权后 live：准备仓库外 provider 配置（`config/answer.json` 已是仓库外、受测 Provider 配置）与 local permit 覆盖；重新编译 permit 到 `<CP>` 最前；先运行 `LocalEgressProbe`；再执行同一诊断入口的 live 模式（`--live`） | `DIAG_APPROVED_HOST`、`DIAG_APPROVED_IP`（由执行器从 `answer.json` 与已批准 IP 设置，勿写入报告）；全新输出目录 | `LocalEgressProbe` 通过；每候选先写 `*-started.json`；`maximumPhysicalCalls=1`；`summary.json` 记录 `physicalCalls`/`invocationAttempts`/原因/用量/哈希；出现未知结果不重发 |
| 6 | 归档与回传（后续步骤，不在本轮环境任务内） | — | 输出、日志、夹具、源码身份；**不得打包 `local-diag-permit/`、`config/`、凭据或内网地址** |

**明确不需要**：
- 不需要 `prepare-evidence-e2e.py`（不创建 `evidence_business_<batch>`/`evidence_graph_<batch>`、不创建角色、不生成图制品、不做 `/model/info` 外呼）。
- 不需要 `prepare-evidence-migration-role.py`、`install-evidence-demo.py`、`collect-bootstrap-live.py`、`inspect-verifier-full.py`、`summarize-verifier-full.py`。
- 不需要启动 Java 后端（18180）、Worker（18091）、Redis（16380）；不需要跑 Flyway/V90（15433 保持原状）。
- 不需要 `run-evidence-preflight.py` 的十余分钟全量门禁（harness 已确认采用定向编译；如 lead 要求门禁，见 §5.1 的溯源限制）。
- 不需要 `local-diag-permit/run-full.py`（它会启动完整服务）。
- 不需要操作历史库或历史目录；不需要清理陈旧 PID 文件。

> 关于“是否需要专用 PostgreSQL”：按 harness 当前设计，诊断直接复用生产 prompt/修复规则类 + provider 适配器，不实例化 Spring/JDBC 网关与账本，因此**诊断本身不连 15433**；15433 仅在 harness 跑确定性集成测试（`GraphPersistenceIntegrationTest` 在 `postgres` 库建临时 schema，测试内自行加载 V90 SQL）时被使用，已保持运行。若将来诊断改为走完整 JDBC 网关路径（写 `agent_graph_correction`/`agent_graph_correction_result`、统计 `physical_calls`），最小方式是继续用 15433 的 `postgres` 库临时 schema（**无需新批次库、无需 Flyway 迁移**）；只有要得到独立持久批次与五例流程时，才需要 §3.2 的新批次安装。

### 3.2 若改走“新批次完整流程”的备选命令序列（**本轮禁止执行**）

> 仅当 lead 明确改变范围、要跑自然五例/新批次时使用；本轮固定输入诊断不执行。以下变量名来自交接约定，具体离线/输出/归档目录名当前均不存在（实测），不得覆盖历史 `verifier-v4-*` 等目录；值不构成授权，真实外呼须另行明确授权。

```powershell
$ErrorActionPreference = 'Stop'
$root = '<local-user>\Documents\workorder\local-deploy\workflow-agent'
Set-Location $root
$b = 'ds20261223133147'                       # 已存在的批次/工作树约定
$env:EVALUATION_BATCH      = $b
$env:EVALUATION_OFFLINE    = "verifier-v4-offline-$b"    # 应全新
$env:EVALUATION_OUTPUT     = "verifier-v4-live-$b"       # 应全新
$env:EVALUATION_ARCHIVE    = "verifier-v4-full-flow-$b"  # 应全新
$env:EVALUATION_VERSION    = '4'
$env:EVALUATION_PYTHON_ENV = "$root\runtime\verifier-v4-env"
$env:EVALUATION_REPO       = "$root\worktree-$b"
$py = "$env:EVALUATION_PYTHON_ENV\Scripts\python.exe"
function RunPy { & $py -X utf8 @args; if ($LASTEXITCODE -ne 0) { throw "Python exit $LASTEXITCODE" } }

# 1 离线门禁（4 步全 0；注意未跟踪新文件不在 sourceCommit/sourceTree 内）
RunPy run-evidence-preflight.py --output $env:EVALUATION_OFFLINE
$gate = Get-Content -Raw -Encoding UTF8 "$env:EVALUATION_OFFLINE\execution.json" | ConvertFrom-Json
if ($gate.steps.Count -ne 4 -or @($gate.steps | Where-Object { $_.exitCode -ne 0 }).Count) { throw 'offline gate failed' }

# 2 新批次建库/角色/图制品（含 provider /model/info 外呼；需本轮明确授权）
RunPy prepare-evidence-e2e.py --batch $b --output $env:EVALUATION_OUTPUT

# 3 业务库 DML 授权（--before-start 不复制后端日志）
RunPy prepare-evidence-migration-role.py --batch $b --output $env:EVALUATION_OUTPUT --before-start

# 4 启动隔离服务（local permit + 后端/Worker/Redis；需本轮明确授权）
RunPy local-diag-permit/run-full.py

# 5 每批仅一次安装（--tool-argument-repair 对应修复开关；写入含凭据的 native-demo.json）
RunPy install-evidence-demo.py --batch $b --output $env:EVALUATION_OUTPUT --verification-v4 --tool-argument-repair

# 6 只读核对（可重复）；只读采集
RunPy inspect-verifier-full.py --batch $b
RunPy collect-bootstrap-live.py --batch $b --output $env:EVALUATION_OUTPUT --read-only

# 7 summarize-verifier-full.py 不适用于新批次；需按交接文档新建独立副本（不改旧脚本）
# 8 停止仅本批启动的 Worker/Java/Redis（核对 PID/路径/父子关系），保留 PostgreSQL 与批次库
```

每步检查点：
- preflight：`execution.json` 4 步 `exitCode=0`；`sourceCommit`/`sourceTree` 为 40 位哈希；工作树无已跟踪改动（未跟踪新文件仍需单独记录）。
- prepare：`config/evidence-e2e-<batch>.json`、`config/evidence-graph-manifest-<batch>.json` 新生成；两个库/4 个角色存在；`deployment-provenance.json` 含图制品摘要与 PostgreSQL 17.5、outputCap 8192。
- migration-role：输出 `Dedicated migration identity configured; runtime remains non-superuser without BYPASSRLS`；业务用户 `rolsuper=false, rolbypassrls=false`。
- run-full：`LocalEgressProbe` 通过；`service-pids.json` 生成；18180/16380/18091 监听；`/actuator/health` UP；后端日志无 egress 拒绝；业务库 Flyway 最新 = V90。
- install：`demo-execution.json` 两步 `exitCode=0`；`config/evidence-demo-<batch>/verified-state.json` 新生成；恰好 5 个 Run 启动一次；不得重发已启动用例。
- 完成后：5 个 Run 终态；`collect-bootstrap-live --read-only` 产出 `runtime-evidence.json`、`checkpoint-history.json`；`summarize` 使用新建副本；停止本批服务并保留数据库。

---

## 4. 授权 / 出站约束 / 凭据核对

### 4.1 `local-diag-permit` 的意义与权限控制

- 位置：部署根 `local-diag-permit/`（仓库外，不在 `evaluation-v2`/worktree 内）。当前含 `ProviderEndpointValidator.java`、`LocalEgressProbe.java`、`run-local.py`、`run-full.py`、`classes/`。
- 作用：在不修改生产出站策略、不关闭 TLS/DNS 检查的前提下，临时用**同包同名**的本地 `ProviderEndpointValidator` 覆盖生产类，把外呼限制为：
  - 仅 `https`；
  - host 必须等于 `DIAG_APPROVED_HOST`（由 `answer.json` 的 baseUrl 主机派生）；
  - 端口必须为 443 或缺省；禁止 userinfo/query/fragment；
  - 所有 DNS 解析地址必须恰好等于 `DIAG_APPROVED_IP`；
  - `allowPrivateNetworks`、`allowHttp` 必须为 false，否则构造即拒绝。
- 权限控制：该目录是“本机授权实现”，**不得提交到 Git、不得进入归档、地址与配置不得进入回传包**。覆盖类只在 local classpath 位于生产类之前时生效；`run-local.py`/`run-full.py` 先编译 `ProviderEndpointValidator.java`+`LocalEgressProbe.java` 到 `classes/` 并运行探针。
- 现状：`classes/` 中的 class 时间为 2026-12-23 11:06（上一次构建产物）；**必须先针对当前 worktree 的 classpath 重新编译**。当前 `DIAG_APPROVED_HOST`/`DIAG_APPROVED_IP` 未在核验 shell 设置；`run-full.py`/`run-local.py` 内硬编码了一个已批准内网 IP（本报告不复述）。
- 生产默认策略（当前 worktree）：`ProviderEndpointValidator` 默认禁止私有/回环/链路本地/站点本地/多播/保留 IPv6 等地址及非 443 端口；`start-evidence-services.py` 也显式设置 `WORKFLOW_AGENT_PROVIDER_ALLOW_PRIVATE_NETWORKS=false`、`WORKFLOW_AGENT_PROVIDER_ALLOW_HTTP=false`。**不得改为放行私网、不得关闭 TLS/DNS 校验。**

### 4.2 真实模型外呼所需本机配置（只列文件与检查方法，不输出内容）

| 配置 | 位置 | 检查方法 | 当前结论 |
| --- | --- | --- | --- |
| 受测 Provider 配置 | 部署根 `config/answer.json`（仓库外） | 确认存在、字段结构（`baseUrl`/`model`/`apiKey`）；**不打印值、不复制进输出/归档**；ACL 见 §1.2。注意部署根 `.gitignore` 只列出 `secrets.json`/`model-provider.json` 等，未列出 `answer.json`；该文件绝不能进入 Git/归档 | 存在；ACL 未收紧（风险） |
| 专用测试数据库配置 | 部署根 `config/evaluation-v2-database.json` | 内存解析：`purpose == ISOLATED_EVALUATION_SERVER`、host 为回环、端口 15433、库 `postgres`；**不打印值** | 通过；ACL 受控 |
| 专用测试仓库凭据 | `config/secrets.json`、`config/model-provider.json` | 仅检查存在与 ACL（值未读取） | 存在且 ACL 受控；与本轮诊断无直接关系 |
| 本地出站批准 | `DIAG_APPROVED_HOST`、`DIAG_APPROVED_IP`（运行时环境变量） + `local-diag-permit/classes` 位于 classpath 最前 | 运行 `LocalEgressProbe`；确认未设置 allow-private/allow-http；确认 classpath 顺序 | 当前未设置；需 live 执行器设置；覆盖类需重编译 |
| 授权 | 本轮用户/lead 对“固定输入 + 最多 2 个候选、每候选 1 次修复外呼”的明确授权 | 检查任务描述/lead 消息；无授权则只做离线 prepare | 本任务明确**不调用真实模型**；live 另行授权 |

- `prepare-evidence-e2e.py` 在**建库之前**就会访问 provider 的 `/model/info`（使用 `answer.json`），因此即使未发起模型推理也属于外呼；本轮禁止执行。
- 任何替代实现都不得把 `answer.json` 或 provider 配置写入输出目录/归档；诊断的 live 模式应只读取路径并在内存中使用。
- 更换电脑不能只靠克隆仓库复原本机环境（交接基线要点，继续适用）。

### 4.3 GitHub 推送 / PR 凭据（只说明位置与可用性，不输出凭据）

| 项目 | 实测 |
| --- | --- |
| `gh` CLI | `C:\Program Files\GitHub CLI\gh.exe`，2.103.3；`gh auth status` 本机独立登录状态退出码 1（未配置 gh 自有登录） |
| Git 凭据 helper | 系统 `C:\Program Files\Git\etc\gitconfig` 配置 `credential.helper=manager-core`（Git Credential Manager Core） |
| 可用性 | `git credential fill`（host=github.com）返回非空 username 与 password（**仅检查布尔，未输出内容**）→ 本地具备 GitHub HTTPS 凭据 |
| 使用方式 | `github-local.py` / `invoke-github.ps1` 从 `git credential fill` 读取凭据，仅在子进程内存中注入 `GH_TOKEN`；不落盘、不写入仓库/配置；`invoke-github.ps1` 用后清理 `GH_TOKEN` |
| 仓库归属 | `evaluation-v2` 的 `origin` 指向 `illuseahashmap/workflow-agent-service`（与交接一致；未输出凭据/内网信息） |
| 结论 | 本地凭据“存在且可用形式明确”；但**本轮无权推送/建 PR**。只有明确授权且验收达标后才可提交、推送独立分支、创建 PR；作者身份用 `illuseahashmap`，不得暴露实名；远端 main 漂移与 Actions 全绿需发布时另行核对（本次未联网验证） |

---

## 5. 风险与阻塞

### 5.1 源码身份 / 未跟踪文件的溯源风险（harness 已回应，需 lead 确认方案）

- 核验开始时 worktree 干净（HEAD `c8f56d6`）；但 harness 为复用 prompt 组装新增了 **未被 Git 跟踪**的生产源码 `agent-engine/src/main/java/.../GraphModelPrompt.java`（13:39 观察到），且后续还会新增 `scripts/demo/DiagnoseToolArgumentRepair.java` 与夹具。
- 结果：
  - `git write-tree` 与 HEAD tree 仍为 `c072b904...`，**不包含**上述新源码；
  - `run-full.py` 的 `git diff --exit-code` 不检查未跟踪文件；`run-evidence-preflight.py` 的 `sourceTree` 也不包含它们；
  - 若诊断 `summary.json` 的 `sourceCommit` 直接写 `c8f56d6`，而修复提示词/规则实际使用了新文件，则**源码身份与实际被测代码不一致**。
- 建议（不代做）：
  - 方案 A（更干净）：将 `GraphModelPrompt.java` 抽取、诊断 main、夹具按其性质提交到独立分支，记录真实 commit/tree；这会改变“纯 HEAD”前提，需 lead 按交接文档决定是否属于允许的“固定输入诊断专用改动”。
  - 方案 B：保持未提交，但在诊断输出/执行记录中同时记录 base commit `c8f56d6`、`git status --porcelain` 清单及每个未跟踪文件 SHA-256；报告中明确“源码身份 = base + untracked 覆盖”，不得声称是纯 c8f56d6 树。
  - 无论哪种，**不要**把 `local-diag-permit/` 纳入提交/归档。
- **harness 2026-12-23 回应（已按其设计采纳，待 lead 确认）**：诊断命令行 `sourceCommit` 由执行者传入并做 40 位校验后写入 `summary`，**不强制等于 fixture 锁定的提交**；fixture 另记 `baseSourceCommit=c8f56d6` 与 fixture 自身哈希；`GraphModelPrompt.java`、诊断 main、夹具进入后续独立分支提交后，实际 HEAD/tree 以提交记录为准；报告同时记录 base commit + 新增文件 SHA-256；设计文档将明确这是“当前生产模板重建的修复请求”，**不是** `6afe312` 历史 prompt 原样。据此：live 前需按该方案记录真实 `sourceCommit`/tree（或 base+未跟踪文件哈希），不得把 `c8f56d6` 单独当作完整被测源码身份。
- 风险等级：中–高（影响可复核性与回传结论）；不影响离线编译可行性。

### 5.2 `config/answer.json` ACL 未收紧（安全风险）

- 实测 `protected=False`，继承 8 条 ACE，含 `CodexSandboxUsers` 与两个 SID 的 Modify；同目录 `evaluation-v2-database.json`、`secrets.json`、`model-provider.json` 均已 `protected=True` 且仅少量显式 ACE。
- 交接要求“存在且权限受控”；按严格标准 `answer.json` **未满足**。本轮未修改 ACL（超出只读核验授权）。建议在 live 外呼前由有权限的人收紧为仅 SYSTEM + 当前用户（与 DB 配置一致），或以书面风险接受为准；不得把内容贴到对话/日志。
- 风险等级：中；不影响本轮离线 prepare。`config` 目录本身也需一并评估（当前未受保护）。

### 5.3 Maven/进程并发与遗留脚本

- harness 当前正在用 15433 的 `postgres` 临时 schema 跑基线测试（task-2 消息），工作树无 target；**在其完成前不要并发执行 Maven/测试/preflight**，否则 target 与 surefire 报告可能交叉污染。
- 旧脚本写死旧仓库/旧批次/旧地址：`run-local.py`（repo/门禁/输出）、`run-full.py`（门禁、内网 IP、启动服务）、`summarize-verifier-full.py`（基线/旧批次分支）、`start-evidence-services.py`（worker ID）；`package-verifier-v4.py` 交接文档明确禁止直接运行。本轮不要复用它们作新批次/固定输入诊断入口。
- 陈旧 PID 文件（backend/frontend/graph/redis）对应进程均不存在；不要据此杀任何进程，也不要删除（保持历史原状）。

### 5.4 `local-diag-permit` 编译与 classpath 顺序（live 前置条件）

- 本地覆盖类与当前生产类同包同名；方法签名经源码比对兼容（构造器 `(boolean,boolean)`/`(boolean)`、`validate(URI)`、`resolve(String)`、包内 `validateAddresses`；`ModelProviderException` 三参构造存在）。
- 未实际编译（当前 worktree 无 classpath/target，且不适合在 harness 测试期间编译）。live 前必须用当前 worktree classpath 重新编译；覆盖类必须在 classpath **最前**，并确认生产类冲突已被覆盖（可配合 `LocalEgressProbe` 与日志）。
- 本地 permit 目录含硬编码内网 IP，严禁入库/归档；`local-diag-permit/classes` 为 11:06 旧产物，不能直接用于当前代码。
- harness 2026-12-23 提醒：`ProviderEndpointValidator` 两参构造会校验 `DIAG_APPROVED_HOST`/`DIAG_APPROVED_IP` 非空，且要求 `allowPrivateNetworks=false`、`allowHttp=false`；live 前需由 lead/harness 按当前 classpath 重编译覆盖类并置于 classpath 最前。**离线 prepare 不需要该覆盖。**

### 5.5 非阻塞差异/提醒

- `runtime/python` 是 venv（`Scripts\python.exe` 3.12.16），不是根目录 python.exe；`uv` 位于 `runtime/python/Scripts/uv.exe`，不在 PATH。交接中的“Python 3.13”指专用 `verifier-v4-env`（3.13.13），两者并存。
- `run-evidence-preflight.py` 与 `start-evidence-services.py` 的缺省 Python 环境是旧的 `runtime/evaluation-v2-env`；必须按约定显式设置 `EVALUATION_PYTHON_ENV=<root>\runtime\verifier-v4-env` 才与本次一致。
- pgvector 0.8.2 仅“可安装”，当前 `postgres` 及全部 `evidence_graph_*` 未安装 `vector`；如果未来功能需要向量扩展，需单独评估并显式授权，不要在本轮顺手 `CREATE EXTENSION`。
- `evaluation-v2` HEAD 为 6afe312（合并前基线），不是 c8f56d6；这是共享检出用途，勿切换；评测/诊断以 `EVALUATION_REPO=worktree-ds20261223133147` 为准。
- 本轮未验证：Maven 实际编译是否成功、uv 离线同步、GitHub 推送权限/远端 main 漂移、pgvector 安装、外部 provider 连通性。以上均需在相应授权阶段验证。

---

## 6. 历史结果保护要点（本轮已遵守）

1. **不覆盖目录**：`verifier-v4-*`（live/offline/repair/stop 等）、`verifier-full-*`、`bootstrap-*`、`tool-context-*`、`verifier-fixed-*`、`evidence-demo-*`、`local-diag-permit/`、`tool-repair-targeted-20261223/` 以及 `tool-repair-diagnostic-20261223/` 中 evidence/harness 正在生成的文件，均不改写/不删除；本报告仅新增 `environment-report.md`。
2. **不覆盖配置/身份**：`config/evidence-e2e-*.json`、`config/evidence-graph-manifest-*.json`、`config/evidence-demo-*/`、`config/answer.json`、`config/evaluation-v2-database.json` 等不作任何写入；`prepare-evidence-e2e.py` 自身也会断言不覆盖已有身份。
3. **数据库只读**：本次仅 `SELECT` 元数据；未创建/删除库、角色、schema、扩展；历史业务库（含 V90 的 `20261223repair`）与检查点库保持原样。未来测试若使用 15433 临时 schema，属测试框架行为，须确认清理/隔离；本轮未执行。
4. **新输出必须全新**：固定输入诊断输出目录由命令行指定并要求不存在；不得复用历史/旧批次目录或批次号；`EVALUATION_OFFLINE`/`EVALUATION_OUTPUT`/`EVALUATION_ARCHIVE` 等新批次目录当前均不存在（拟用名见 §3.2，实际是否采用由 lead 定）。
5. **凭据不入包**：`config/`、`secrets.json`、`model-provider.json`、`local-diag-permit/`、`evidence-demo-*/native-demo.json`、provider `baseUrl`/`apiKey`、内网 IP、完整环境变量均不得进入报告、日志、Git 或归档。
6. **发布另行授权**：本轮不提交、不推送、不建 PR；仅记录本地凭据可用方式。
7. **不运行禁止项**：未跑自然五例、未跑 rag400、未启动保留集、未调用真实模型、未启动/停止服务、未杀进程、未改代码。

---

## 7. 与交接文档的逐项一致/差异汇总

| 交接要点 | 实测 | 判定 |
| --- | --- | --- |
| 新任务从 main c8f56d6 开始 | worktree HEAD c8f56d6，分支 `harness/ds20261223133147` | 一致 |
| 存在专用测试 PostgreSQL 127.0.0.1:15433，历史 17.5、pgvector 0.8.2 | 运行；17.5；vector 0.8.2 可安装但当前库未装 | 基本一致（注明未装） |
| 历史批次库保留 | 6 对 `evidence_business_*`/`evidence_graph_*` 均在；V89×5、V90×1 | 一致 |
| 端口 16380/18180/18091 空闲 | 全部空闲 | 一致 |
| 磁盘充足 | C: 98.81 GB 空闲（fsutil 被拒，改用其余方法一致） | 一致 |
| JDK25、Python 3.13、uv、Redis、Git | JDK 25.0.5.1、verifier-v4-env 3.13.13、uv 0.12.6、Redis 5.0.14.1、Git 2.36.1 | 一致 |
| 无其他评测占用 | 无 workflow Java/Worker/Redis/Python；仅无关 GradleDaemon | 一致 |
| `config/answer.json`、`config/evaluation-v2-database.json` 存在且权限受控 | 均存在；DB 配置 purpose 正确且 ACL 受控；**answer.json ACL 未受控** | **差异（风险 §5.2）** |
| 固定输入仅验证修复阶段，不外呼（本任务） | 未外呼 | 一致 |
| 采集对象为就绪环境、不跑五例 | 未运行五例/安装 | 一致 |
| 固定输入 ready/scope 工具参数夹具 | 现有夹具为 scope/injection（证据核验），无 ready/scope 工具修复夹具；需新增（task-1/task-2 进行中） | **差异（需新增，已在任务计划内）** |
| 旧脚本兼容 | `run-local.py`/`run-full.py`/`summarize-verifier-full.py` 写死；`run-evidence-preflight.py` 可参数化但非最小必需 | 与交接“需新副本/新参数”一致 |

---

## 8. 给 lead 的关键决策点

1. **源码身份**：harness 已回应采纳“命令行 `sourceCommit` 由执行者传入 + fixture 记 `baseSourceCommit=c8f56d6`/fixture 哈希 + `GraphModelPrompt.java` 等进入后续独立分支提交、报告记 base+新增文件 SHA-256”的方案；请 lead 确认，并在 live 前记录真实 commit/tree 或 base+未跟踪哈希（§5.1）。
2. **`answer.json` ACL**：是否在 live 前收紧（需有权限者操作）；否则记录风险接受（§5.2）。
3. **入口**：固定输入诊断走 harness 新 `DiagnoseToolArgumentRepair.java` + 新 runner；**不要**运行 `local-diag-permit/run-full.py`（会启动服务）或 `run-local.py`（写死旧仓库/门禁/输出）。live 前确认 local permit 针对当前 classpath 重编译且位于最前。
4. **无需新批次**：除非 lead 改变范围，否则不创建库、不跑 V90、不启服务、不跑 preflight 全量门禁；当前环境已满足最小诊断需要。
5. **阻塞项**：无硬性环境阻塞；仅等待 harness 通知“Maven 基线测试结束、可并发编译”，以及 live 所需的明确授权、local permit 针对当前 classpath 重编译并置于最前的执行，以及源码身份方案记录。
