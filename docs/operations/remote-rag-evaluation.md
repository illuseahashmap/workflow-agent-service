# 远端四组 RAG 评测：固定执行入口

维护日期：2026-11-29。本机修改代码、题库及缓存，远端执行回答和评分并回传原始结果。今后按本页执行，不需要从聊天记录复制长命令。本页是正式执行的唯一入口。

## 文档分工与分支

| 需要做什么 | 固定文档 |
| --- | --- |
| 执行、恢复、回传本轮四组 | **本页** |
| 邻片开关四组对照、压缩 A-primary 与真实 Java/LangGraph B 验收 | [上下文与邻片远端验证](remote-memory-evaluation.md) |
| Windows 安装专用 PostgreSQL / pgvector | [原生环境安装](remote-rag-evaluation-windows-native.md) |
| 向量身份、缓存生成、追加向量 | [缓存维护](reusable-rag-embeddings.md) |
| 了解金标、引用及评分协议变更 | [本轮修复验收](../quality/rag400-v3-scoring-citation-review-20261129.md) |
| 查看上轮结果 | [三组效果报告](../quality/rag400-v3-remote-review-20261129.md) |
| 安装整个产品、运行无模型测试 | [本地开发](local-development.md)，产品根仓库 `docs/AI-BOOTSTRAP.md` |

统一使用 `codex/integration-hardening`；根仓库通过 release-manifest 和子模块指针锁定前后端。旧 main、路由分支已包含于集成分支，无需把旧分支反复合并。不要使用 `git submodule update --remote` 混搭未验收提交，不中途拉新代码续跑旧批次。

后端独立克隆的远端，在仓库内执行：

```sh
git pull --ff-only origin codex/integration-hardening
uv sync --project agent-runtime-langgraph --frozen
npm ci --ignore-scripts --no-audit --no-fund
```

如果使用产品根仓库，先拉取根仓库，再 `git submodule update --init --recursive` 和 `python scripts/check-release.py`，进入 `workflow-agent-service` 执行下文。工作区必须干净；源提交由入口自动记录。保留旧批次，不覆盖。

## 一次性环境与配置

要求 JDK 25、Node.js 24.12+、Python 3.12–3.14、uv 0.12.6、Git；使用仓库 Maven Wrapper。数据库二选一：运行中的 Linux Docker Engine，或已经安装 pgvector 的专用原生 PostgreSQL。不要连接业务库，不重置既有账号或数据。

配置放在**后端仓库外**的 `../config/`，以后复用，不上传到 Git 或结果目录：

| 文件 | 要求 |
| --- | --- |
| `answer.json` | 必需，用于真实回答，也默认作为评分配置 |
| `judge.json` | 可选独立评分模型；缺少时明确记录同模型评分 |
| `expansion.json` | 默认复用 answer.json；回答模型与冻结扩展身份不同时单独提供此文件 |
| `evaluation-database.json` | 原生 PostgreSQL 必需；不存在时入口使用独立 Docker 容器 |

聊天配置格式：

```json
{"baseUrl":"https://sigen-api.sigenergy.com/v1","model":"deepseek/deepseek-v4-flash","apiKey":"填写已授权的真实密钥"}
```

冻结扩展的身份是上面的 baseUrl 和 model。扩展输入已准备完整（279 成功、1 失败），入口复用所有记录，不重新生成；已有缓存包含所需 1481 条向量。**不需要 Ark Key，不需要 Embedding 配置，不重新购买或生成文档向量。** 失败的扩展保留生产回退，不为了抬分重试。

原生数据库配置格式（端口改成远端实际端口）：

```json
{"purpose":"ISOLATED_EVALUATION_SERVER","jdbcUrl":"jdbc:postgresql://127.0.0.1:15433/postgres","username":"postgres","password":"填写数据库密码"}
```

账号须可建删随机测试库，测试库内可启用 vector 扩展。仅允许 loopback、postgres 管理库和显式专用声明。入口不清空已有库，不关闭原生服务器。

缺配置时远端应明确列出：缺哪个文件/字段、需要哪类账号权限、pgvector 是否可用。不要向用户索要已有缓存不再需要的 Ark Key，也不要把真实 Key 写入报告。

## 固定运行命令

先验证环境和四组检索（不调用回答或评分；冻结的扩展也不重新调用）：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../rag400-v3-review1-preflight-001
```

通过后，新建正式批次：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-fourway.py --config-dir ../config --output ../rag400-v3-review1-fourway-001 --live
```

这是固定入口；日后只需更换输出批次名。脚本锁定以下公平对照条件，不需要复制参数清单：

- DEV 200 + CALIBRATION 80，同题同权限、同索引、最终 K=10；不执行原保留集。
- keyword、vector、hybrid、hybrid-expansion 四组，真实扩展缓存与冻结辅助输入。
- 回答预算 4096，评分预算 8192，3 workers，无自动重试。提高评分预算是待验证的故障缓解，不保证消除超限。
- 新的请求内短引用协议及 `scoring-review-v1.json` 评分修订自动启用，其哈希写入 manifest。
- 最多 1120 次回答、1120 次评分；回答失败不调用评分。缓存预检不产生向量费用；正式聊天调用仍计费。

不得加 `--fixture-models` 把合成接线成绩当真实质量。确需改变模型、预算、题库或模式时使用底层 `run-remote.py --help` 并新建批次，记录偏离；不直接修改固定入口。

## 中断与恢复

保持源提交、配置、输出目录不变，在原命令末尾加 `--resume`。已记录的成功或失败不会重试；配置或产物哈希不一致则拒绝继续。检索中断而未形成完整登记时，保留原目录并使用新批次。

入口创建和清理专属 Docker 容器或随机测试数据库。强杀后按日志中的精确 ID / 库名核对清理，不用通配符操作其他服务。退出码 0 只代表执行完成，不代表每题通过。

## 指标与回传

必须按 split × mode 报告：总数、严格自动通过、内容语义通过、动作不匹配、引用无效、金标争议、回答/评分预算失败，以及 FUSED / 回退原因。失败保留分母，failureReasons 为非互斥计数，不能直接相加当失败题数。

原题库、问题和原文未改，检索覆盖仍是原始 requiredEvidenceGroups 的完整原文章节覆盖；本轮评分将部分背景 claim 改为可选，因此检索覆盖与回答通过不是同一分母含义，不能互相替代。动作由程序独立判断，评分器不得仅因动作不符判内容错误；检索漏召回不构成金标错误。引用 ID 合法也不等于引用正文支持回答，评分必须同时检查 citedEvidence。

本轮调整了引用协议、评分提示词、金标修订和评分预算，是**新协议基线**。不要把与旧 89% 的差额归因于模型或 RRF 提升，不重写旧批次、不拼接旧三组与新第四组。

回传整个新批次目录（不含配置）：

```sh
tar -czf ../rag400-v3-review1-fourway-001.tar.gz -C .. rag400-v3-review1-fourway-001
```

产物必须含 run.json、comparison.json、checksums.json、SPLIT/MODE/retrieval、SPLIT/MODE/model、SPLIT/expansion。附源提交、完整命令、退出码、环境版本及上述指标。可提交至同一集成分支的 `docs/quality/artifacts/<唯一批次名>/`；先检查无密钥，不覆盖历史文件。如果远端代码分叉，先报告并保留工作，不强制推送。

所有题是作者编写并复核的合成题，不是独立盲测；同模型评分不是人工正确率；这里只评测检索组件与直接回答，不是 Agent / LangGraph / Flowable 全链路。尚未运行的指标标 NOT_RUN，不填零。
