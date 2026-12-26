# 运行记忆 v2 部署与恢复

### 工具观察交付修复（2026-12-22）

每条观察明确保留工具名、原始参数、成功状态及回执。知识检索按 `/evidence/{index}/text` 分配原有 inline_characters 正文额度（合计不增加，最多 16 个预览字段），引用元数据单独呈现；每个未读完的字段携带可执行 READ_PAGE 请求。其他工具保留根结果预览。实际交付范围按字段记录，部分预览不能当完整证据；超过上下文预算仍按既有策略省略或拒绝，不扩大模型、工具或分页预算。

模型收到已完成观察后不应每轮重做初始检索；优先阅读已有结果的 read_next，只有新的信息缺口才再次检索。新 Run 冻结的防循环策略仅为平台内置 knowledge_search 排除根级 traceId；正文、引用、业务状态及其他工具字段继续参与比较，已有 Run 的冻结策略不重写。该策略只识别可观察重复，不宣称能判定一切语义无进展。

适用于 2026-12-03 的运行内原始历史搜索、分页、上下文预算和结构化工作笔记。真实模型质量验收入口见 [远端验收](remote-memory-evaluation.md)。默认不切换已有 AgentVersion，也不修改旧 Run。

## 1. 发布顺序

1. 备份并按常规发布流程部署 Java 服务，Flyway 执行至 **V88**（V86 运行记忆、V87 原始候选快照与交付覆盖、V88 关系观察审计）。不要手动改 V77/V80，不要向业务库导入测试 Run。
2. 部署完整 `agent-runtime-langgraph` 源码目录及 `uv.lock`、`pyproject.toml`，执行 `uv sync --frozen --group dev`。本版部署校验依赖完整目录，不支持仅拷贝 wheel 后缺少锁文件的布局。
3. 运维核对目标模型的实际窗口和输出限制，准备仓库外的 `models.json`。模型 ID 必须与 Agent 使用的 Provider 模型 ID 完全一致。以下数字仅为格式示例，不是目标模型规格：

   ```json
   {
     "REPLACE_WITH_VERIFIED_MODEL_ID": {
       "context_tokens": 65536,
       "output_tokens": 4096,
       "verified_configuration": true
     }
   }
   ```

   `verified_configuration` 是部署方核对配置后的声明，不是脚本已通过真实调用的证明。未知规格时先停在此步骤，不能照抄示例为已验证。凭据不放进 manifest。
4. 在 Python 项目目录生成 manifest：

   ```sh
   uv run python -m workflow_agent_runtime.artifact --models /secure/config/models.json --output /secure/config/graph-memory-manifest.json
   ```

   标准输出是新的 artifact digest。Java 与新 Worker 都设置 `GRAPH_MEMORY_MANIFEST` 为该文件的绝对路径（不同主机可不同路径、内容相同）。Worker 设置 `GRAPH_ARTIFACT_DIGEST` 为生成的 digest。沿用 [图派发部署](graph-dispatch-host.md) 的凭据、checkpoint DSN、容量与认证配置。Worker 启动时验证源码/锁文件摘要，文件变动必须重新生成。
5. 创建新的 AgentVersion，在输出 Schema 的既有 `x-graph-memory` 扩展位置配置下述策略；保留业务输出 Schema 和证据契约。`context_tokens`、`output_tokens` 必须与 manifest 一致。发布和 LangGraph binding 使用新 digest，不能将 v2 填给旧 artifact。

   ```json
   {
     "version": 2,
     "inline_characters": 1024,
     "summary_characters": 4096,
     "limits": {
       "context_tokens": 65536,
       "output_tokens": 4096,
       "safety_tokens": 2048,
       "search_calls": 8,
       "page_calls": 16,
       "read_bytes": 131072,
       "summary_calls": 6
     }
   }
   ```

   这些子配额不能增加 Run 原有的 deadline、logical/model/tool/validation 总预算。引用数量准入仍受 512 上限约束。业务工具不需要注册 `graph_search_history` 或 `graph_read_page`，它们只能走内部 READ_RESULT 路由。
6. 先运行隔离验收版本，再按原发布流程切换业务绑定。保留旧 Worker 以处理尚未完成的旧 artifact Run。回滚是停止接纳新 v2 Run 并排空/处理已有 v2 Run，不是删除迁移或把新 Run 交给旧 Worker。

## 2. 自动邻片返回

知识库检索的自动邻片独立于 memory v2，可显式设置：

```sh
WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED=true
WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_MAX_BYTES=32768
```

在关键词/向量/RRF 排名之后展开，不重新分片、不重新计算 Embedding。按同一文档版本/索引真实 ordinal 读取前后邻片；紧邻片若为独立标题，最多再取一片正文，扩展边界为前后各两片。相同来源范围去重，远处命中不会带上中间全文。整组放不下时，活跃 memory v2 Run 保存完整候选快照并提供受控 continuation；旧 native / policy 1 保持原有省略与覆盖拒答行为。无法验证邻接位置或当前权限时明确 PARTIAL，不猜测目录顺序。

有 continuation 时保守要求业务必需证据通过分页交付覆盖，不能仅因工具结果曾出现内联正文便判定模型已读；原始业务组间 AND、组内 OR 语义保留，可选背景不新增强制义务。总预算和硬停止优先，读取完成不证明理解正确。

关系观察默认是零模型调用的本地保守规则，普通内联请求也持久记录有界审计。配置和严格 FILTER 门禁见[邻片关系规则](neighbor-relation-rules.md)，实施与实验边界见[邻片后续方案](../architecture/adjacent-evidence-followup-20261204.md)。真实模型关系建议仅在远端实验，不隐式启用生产语义过滤。

新开关在服务配置层生效；正在执行的旧 Run 仍复核当前权限。需要严格旧/新对照时使用两个隔离部署或固定两个批次，不能在同批运行中来回修改开关。邻片扩展仍不保证远处未标记例外能被召回。

## 3. 运维观察与边界

- 详情页本地步骤包括 `HISTORY_SEARCH`、`PAGE_READ`、`MEMORY_DELIVERY`。原文来源关联、装配范围和规则验证状态分开显示。
- `ASSEMBLED_DELIVERY_UNKNOWN` 仅证明已保存请求装配清单；`RESPONSE_STORED` 表示该调用已有返回记录，两者都不证明模型理解了所有正文。
- `MEMORY_LIMIT` 是一次持久的探索配额结果，允许满足已有业务契约的候选进入最终校验；新探索会拒绝。硬 STOP、撤权或 deadline 不能通过预留校验次数复活。
- 页游标绑定 Run、source digest、JSON Pointer、code-point offset、固定页大小和 codec。重放再次授权，不能跨 Run 使用；同游标不会随剩余预算改变含义。
- 计量采用 `UTF8_BYTES_PLUS_512_ESTIMATE_NOT_EXACT`。这是一种偏保守估算，不是精确 tokenizer；真实端点的额外开销、输出 cap 接受情况仍需远端验证。
- 当前 Run 原始历史最多 8 MiB，投影最多 4096 个搜索片段。投影是按来源摘要缓存的标量文本，匹配扫描有界，不是全租户全文索引。完整因果链装载与授权依然存在，不能声称 O(page) 数据库成本。
- 索引首版是 Run 锁外同步构建、短事务不可变发布。没有后台 `WAITING_INDEX` 作业，不存在索引等待期限重启重置问题；错误/超限明确失败，不能当成 NO_MATCH。若需要更大历史规模，须另做异步索引作业和授权性能设计。
- 摘要保持非权威性质；业务 required facts 继续由原始结果和确定性规则约束。自由文本 open_questions 不能被模型悄悄删除，但不是任意业务结论的自动证明器。

## 4. 本地无模型检查

在隔离 PostgreSQL（不得使用业务库）运行 Python PostgreSQL/Java 联合验收；测试默认真实 Provider 为受控 HTTP 替身：

```sh
cd agent-runtime-langgraph
uv sync --frozen --group dev
export WORKFLOW_LANGGRAPH_TEST_DATABASE_URL='postgresql://TEST_USER:TEST_PASSWORD@127.0.0.1:TEST_PORT/isolated_test'
uv run pytest -q
cd ..
./mvnw -pl workflow-boot -am -Dtest=RunMemoryContentTest,GraphWorkingMemoryTest,JdbcGraphMemoryOperationsTest,ModelOutputBudgetTest,AdjacentEvidenceIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false test
python -m unittest discover -s scripts/memory-evaluation -p 'test_*.py'
```

Windows 使用 `mvnw.cmd`，环境变量用 PowerShell `$env:NAME='...'` 设置；包含点号的 Maven `-D...` 参数建议整体加引号。pytest `-m java` 门禁还要求 Java 25 和 Maven 可用。Docker 环境下 Java Testcontainers 自动创建隔离库，无 Docker 时按现有原生验收指南提供独立测试 PostgreSQL。

独立核验流程的部署、离线检查与五例真实验收见[远端原文核验](remote-evidence-verification.md)。

## 增量摘要和跨进程恢复

v2 新摘要的 sources_json 只累计进入摘要请求的预览来源。因预算被整项省略的回执仍在下一轮增量中，部分预览的未读范围继续用 ranges、complete 和分页记录判断。预览只代表交付，引用资格仍由保留的 source_refs 和本次可用范围决定。旧摘要不回填或改写。若合并时连上一次笔记都放不下，本次压缩以 GRAPH_CONTEXT_DENIED 结束，避免覆盖旧笔记。

重放交付清单先校验原始字节摘要，允许旧记录的 JSON 对象键顺序不同。请求内容摘要、范围、值和数组元素顺序必须一致。独立核验的上下文字段顺序已固定，v2 以上业务输入支持解包一层 JSON 对象或数组。发布前排空仍在核验中的旧 Run，跨版本内容摘要不匹配会拒绝复用原裁决。
