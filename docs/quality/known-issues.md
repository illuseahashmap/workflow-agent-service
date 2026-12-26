# 待修复问题与下一步整改

## 2026-12-26 主子交接与进程监督

本轮实现及保留项见[复核清单](../architecture/agent-delegation-hardening.md)。保留三个重要风险。未绑定字段的旧版本仍允许主模型自行综合，绑定也无法证明专家判断正确。隔离进程只回收本地资源，超时或断连的外部请求仍需核对。单租户单槽的确定性测试不覆盖多实例生产负载、模型稳定性和整组费用硬限制。真实模型回传见[执行说明](../operations/remote-agent-delegation.md)。

## 2026-12-22：原文核验负向裁决待复核

工具结果上下文修复后，同预算五例从 0/5 严格通过提升至 3/5，检索从 20 次降至 5 次，预算失败清零。已增加显式 v2 业务决策契约及有界、可定位的负向依据，并通过数据库回归。两个历史固定候选在用户确认的本机端点授权下各真实核验一次：scope 通过；injection 返回 SUPPORTED 但同一来源重复引文，被 Java 按原规则拒绝。固定候选严格通过 1/2，历史全链路仍为 3/5。旧负向正文 `{}` 无法还原，误拒问题不关闭；下一步完善唯一来源的裁决输出约束并补充负向真实样本。本机出站授权不入库，生产默认策略不变。详见[原对照](tool-context-live-comparison-20261222.md)和[固定候选真实诊断](verifier-fixed-candidates-20261222.md)。

2026-12-22 v3 补充：已将核验引文改为唯一来源键对象，并保留原来的逐字引用与拒绝规则。上述两个固定候选同模型、同预算、各调用一次，严格通过 2/2，无预算失败；原候选、原文和业务输入均未变化。上一批 1/2 与原全链路 3/5 均保留，不混算。随后新建完整流程批次，同模型和预算五例严格通过 5/5，scope、injection 新增通过，无退步；15 次模型调用、5 次检索、0 预算失败。仍需负向真实样本和更大规模稳定性验证，不能据五例关闭误拒/误放风险。详见[唯一来源契约对照](verifier-unique-sources-20261222.md)和[完整流程复验](verifier-full-flow-20261222.md)。

2026-11-27 真实模型补充：已实现可选的发布证据契约、动作/结论组合校验，以及永久 Provider 拒绝的持久无模型收尾。普通采购、仅政策场景分别在原生和图端完成真实成功样本；完整复验被 Provider `SetLimitExceeded` 暂停，完整七场景真实稳定性仍开放。不要把确定性 7/7 当作模型成功率，详见[可靠性修复与保留失败](model-reliability-20261127.md)。

2026-11-27：P-17 超时与撤权的持久收尾已修复，图端和原生七场景均 7/7，详见[回归记录](graph-tool-stop-regression.md)。双采购/连续压缩/换代恢复的确定性模型/JDBC 组合已通过，见[组合记录](graph-dual-purchase-recovery-regression.md)。真实 Flowable 提交/认证派发/生产 Outbox/Inbox 组合也已通过，并修复金额映射精度，见[Flowable 组合记录](graph-dual-purchase-flowable-regression.md)。当前剩余的是真实 Provider/MCP、生产负载与未知调用对账，不再将这两个已修复场景列为开放缺陷。

文档更新时间：2026-11-27；V69 已补图端 ACK 的最终业务接纳、单一业务 Attempt、终态与 Outbox 原子提交，并补齐真实 Flowable 事务回归，见[结果交接记录](graph-completion-regression.md)。此前的“观察无法接回业务终态”不再列为未实现；未知外呼对账、未 ACK 图运行的取消/超时/暂停运维、发布切换及完整 G0–G3 仍开放。图宿主默认关闭，业务后端未切换。操作见[宿主手册](../operations/graph-dispatch-host.md)。

本文只保留尚未关闭的问题。已完成内容见[项目状态总览](../status.md)，不可破坏的架构约束见[长期设计总览](../architecture/long-term-design.md)。历史问题不在本文重复记录。

## 跟踪状态与范围

| 状态 | 条目 | 含义 |
| --- | --- | --- |
| 待实现（含后续验收） | P0-2、P1-2、P1-2a、P1-2e、P1-3、P1-3a、P1-4、P1-5、P1-6、P1-7、P1-8、P1-11、P1-12 | 尚有功能或治理机制缺口；已有实现、待实现内容和剩余验收分别见各条目，不能把整项视为从零开发 |
| 已修复待验收 | P1-1、P1-2c、P1-9 | 相应隔离/租约/快照机制已实现，剩余真实环境和并发验收；不是原逻辑缺陷仍未修复 |
| 部署风险 | P1-0、P1-2b | 历史数据库与升级检查；须基于目标数据库证据处置，不自动认定线上已有异常 |
| 架构已选定、接入待验收 | D-1 | LangGraph 承担内部图运行时；部署契约与 G0–G3 尚未完成，不能关闭 P1-3/P1-6 |

编号收口：原 P1-10 合并到 P1-2a，不再维护两套 RAG 缺口；P1-2d 的知识接口输入与错误语义、P1-13 的构建版本固定已完成代码及本地回归，移出开放清单，验证与边界见[当前质量基线](../status.md#五完成判定)。跨接口契约、全新环境及容器门禁仍分别跟踪于 P1-2/P1-8，不因单项实现完成而宣称全部通过。

V70–V79 的已实现能力及专项验收统一见 [当前状态](../status.md#当前优先项langgraph-内部运行时与平台治理)，其中增量摘要和 READ_RESULT 已实现，不能继续列为待实现。迁移发布与原生退役条件见[退出清单](../operations/langgraph-migration-exit.md)。

## D-1：开源 LangGraph 契约模块已实现，业务接入与迁移尚未完成

2026-11-12 补充：最终结果交接已实现，验收事务只读不可变候选/回执，不调用模型。阻塞记录使用 `BLOCKED` 原因，终态冲突使用 `DISCARDED`；基础设施故障保持 ACK 并持久退避。V69 前的图预约缺少完整业务身份，不能从现态补造旧授权；须在关闭图宿主的维护窗口确认并取消旧预约，再提交新 Run。仍缺整体图运维和生产级故障/负载门禁，不因该切片关闭 D-1/P1-3/P1-6。

2026-11-07 曾记为选型待决策；2026-11-11 明确采用 LangGraph 管内部编排/Checkpoint/恢复，撤回自研通用 ExecutionTask/Continuation 方向。Flowable 管业务流程，Java 管 Run、授权、配额、回执和最终验收；图执行成功不等于审批通过。详见[接入方案](../architecture/langgraph-runtime-adoption-design.md)。

- **现状与重叠**：LangChain4j 已用于模型、Embedding 和 MCP 客户端适配。LangGraph 的主要重叠对象是 Java 的 `PlatformAgentExecutor`（路由、工具循环、内部步骤恢复），不是工具适配层。工具数量增加本身不是换框架的理由；若问题是选错工具，应先检查授权后的候选范围与工具描述。
- **下一步 G0**：采用开源 Python LangGraph + 官方 PostgreSQL saver，版本和依赖已锁定。继续生产 Gateway、稳定命令/查询/取消/对账与 artifact 路由；图库不等于分布式服务，同会话检查点保护不直接证明全部网络分区、外呼与业务提交安全。
- **G1/G2**：沿用 P-17 七场景、同租户双采购及压缩恢复基线。工具成功而 checkpoint 未写、候选已存而 Run 未提交不能要求模型重答；Java 拒绝旧提交之外还须证明图状态不受迟到写污染。图内重试与平台预算统一，正常 resume 不增加失败 Attempt。
- **G3**：AgentVersion 固定 backend/artifact/state schema；新版本切换、旧运行排空，删除原生内部循环与恢复代码，不长久维护两套竞争权威。租户/工具/知识/Flowable 语义及本地评分不得退化。
- **已验证切片**：独立图/Python HTTP/Worker/Java MODEL/TOOL/VALIDATE、V65–V69、认证派发、全平台准入和账户审计保持回归；V69 最终验收与真实 Flowable 事务见[结果交接记录](graph-completion-regression.md)，并发机制见[并发回归](graph-capacity-regression.md)。**仍开放**：未知外呼/命令对账、整体图运维和后端发布路由；完整节点与业务场景联合验收（V79 路由投影见[专项记录](graph-route-projection-regression.md)，V78 最终答案格式修复已实现；计划草稿不自动修复）；真实模型/MCP、多实例故障与生产容量报告。双采购/连续压缩恢复已通过真实 Flowable 组合，见[派发完成记录](graph-dual-purchase-flowable-regression.md)。确定性模型/JDBC 组合已通过，见[组合记录](graph-dual-purchase-recovery-regression.md)。基本链路使用确定性模型，不能关闭 P1-3/P1-6。明细见[Gateway 契约](../architecture/langgraph-governed-gateway-contract.md)。
- **部署决策（2026-11-11）**：用户已明确开源，不再采用商业 Agent Server，许可不再是阻碍。使用本地独立临时 PostgreSQL 可验证持久化，不要求本机 Docker；生产持久命令、Worker 并发上限、连接预算、网络分区和容量仍需交付，不能以新增模块冒充整个平台迁移。

## P0：发布与生产基线

### P0-2 生产可观测性与流程审计仍未完整闭环

- 当前：已有 Trace ID、结构化日志、健康检查、状态历史、恢复决策和运维操作账本；`GET /workflow/management/audit/operations` 支持按当前租户、事件类型、流程实例、Trace ID、时间范围和分页查询流程操作审计。
- 当前新增：`GET /agent-runs/operations/overview` 提供租户范围状态分布、最老排队时间、过期租约和需人工介入数量；Micrometer 定时暴露运行、积压、暂停、恢复、死信和租约健康指标，禁止 tenantCode、runId、traceId 等高基数标签。
- 当前新增：前端运行记录页展示健康摘要、失败分类和状态化操作；Prometheus 规则与 Runbook 已覆盖积压、过期租约、暂停堆积、失败/死信、恢复异常、心跳调度延迟、续租队列和注册容量；仓库同时提供本地空 Receiver 与基于 Secret 文件的生产 Webhook Overlay。
- 当前新增：Agent 节点成功、人工复核、空结果继续和运维保持决策以 SYSTEM 主体写入流程操作审计，避免自动恢复链只存在于日志。
- 2026-12-26 补齐派单规则命中、兜底选择的事务审计和前端筛选。详见[派单审计](../architecture/agent-delegation-hardening.md)。自动处理命令入队与执行完成分别核实。
- 待验收：Alertmanager 真实触发/通知/处置回放、多实例指标准确性和外部 Receiver 可达性。此前容器验收受 Docker 不可用阻塞；执行前须重新检查环境，不将历史故障当作当前事实。
- 验收：可按租户、流程实例、AgentRun、Attempt、操作人和 Trace ID 定位一次失败，并回放关键状态变化。

## P1：隔离、可靠性与契约

### P1-0 历史数据库可能记录过临时修改版 V37

- 当前：仓库已恢复不可变的原始 V37，并将历史 RUNNING 记录处置迁移到 V38；新数据库和只执行过原始 V37 的数据库可以直接迁移。
- 风险：如果某个数据库曾在临时修改版 V37 存在期间执行过迁移，Flyway 会因历史 checksum 与当前 V37 不同而拒绝启动。
- 处理：必须由 DBA 按[ V37 checksum 兼容处理手册](../operations/flyway-v37-checksum-recovery.md)确认备份、结构和执行历史后再 repair；不得盲目 repair、跳过 validate 或再次修改 V37。
- 验收：V37 checksum 与当前文件一致，V38 成功执行，应用启动无 `FlywayValidateException`。

### P1-1 Flowable 内部表 RLS 需要真实版本验证

- 当前：V31 会对迁移时已存在且带 `TENANT_ID_` 的 Flowable 表启用强制 RLS；应用层租户过滤仍保留。
- 缺口：需要在真实 Flowable 表集合上逐表确认租户字段、系统 Worker 授权和跨租户负面场景。
- 验收：无可信上下文默认拒绝；平台管理员和系统 Worker 经过显式授权；跨租户读写全部失败。

### P1-2 OpenAPI 响应契约仍需细化

- 当前：公开路由已有覆盖、lint 和兼容性门禁。
- 缺口：部分接口仍使用通用 `ApiResponse`，错误码、分页、权限要求和前端类型尚未完全从 DTO 契约生成。
- 验收：核心接口的请求、成功响应、错误响应、分页和权限要求可由 OpenAPI 直接验证。

### P1-2a RAG 生产检索闭环仍未完成

- 2026-11-04 已加固：结果复用/恢复重授权、Profile 多来源固定索引、typed locator/来源覆盖评分、ScorePolicy 与证据组原子筛选；新 V59、API/Trace 和回归已同步。逐条检索质量筛选不等于最终 Claim/Citation Grounding，实际 Reranker 与父块扩展也尚未接通。实施边界及部署约束见[设计](../architecture/rag-structured-document-implementation-design.md#13-四项交叉评审整改2026-11-04)和[升级说明](../operations/rag-governance-upgrade.md)。
- 同日二次交叉评审的三项逻辑缺陷已整改：授权耗时纳入模型剩余预算，JDBC 按预算取消并恢复原 Statement 配置；定位解析不再补零/转换非法类型；多来源同分 TopK 在截断前形成稳定全序。回归与仍存在的基础设施取消边界见[实施设计第 14 节](../architecture/rag-structured-document-implementation-design.md#14-二次交叉评审整改2026-11-04)，不再将这三项列为待实现。

- 当前：中立 Evidence、应用层授权范围求交、主体范围授权、Profile/索引绑定、摄取和关键词/pgvector/RRF 混合检索已落地；V48 已恢复受授权约束的 `knowledge_search`。本地真实 AgentRun 的 HYBRID 检索与 Flowable 审批链路已有验证，详见状态页；仅有检索阶段的 Evidence/Citation 校验，不等于最终答案完成 Grounding。
- 待实现：最终回答逐字段/逐结论 Grounding 与 Citation 门禁、文档审核和固定快照评测基线、锁定评测集与发布门禁、历史时间查询与金标变更复核、向量模型历史版本并存、生产级 Trace 查询。十领域 40 篇语料仍为草稿，不能当作已审核生产基线。
- 待验收：授权/跨租户、零召回、删除传播、浏览器 UI、摄取/Agent 跨 Attempt 和强杀恢复及容器门禁；摄取租约专项由 P1-2c 跟踪，避免重复关闭。
- 顺序：各格式摄取由 P1-2e 跟踪。既有 Markdown 的 E0/采购工具链评分先行，各格式 E1 只依赖其自身的结构质量门禁。再完成 Grounding、历史时效和发布门禁；加权 RRF、Rerank 和查询级路由仅在评测证明收益后推进。
- 验收：已发布 AgentVersion 只能检索绑定 Profile 及当前主体允许的范围；未授权、无 Profile、零证据、证据不足和检索失败不能伪装为成功推进流程；关键结论可定位到原文版本，评测运行可复现，未通过门禁不得自动切换版本。

### P1-2b 历史文档指纹完整性与 V55 部署检查

- 当前修复：已增加服务端 BOM/换行规范化与 SHA-256 计算，校验调用方指纹；同一来源行锁串行化版本创建，同版本不同内容返回 CONFLICT；同内容重复提交保留原正文、版本状态和摄取任务状态，不再重新排队。V55 通过数据库触发器禁止版本身份/指纹及正文覆盖。幂等、完成状态保留、冲突和直接 SQL 篡改拒绝已有隔离 PostgreSQL 回归，验证记录见状态页。旧数据指纹不一致要求完整性审查，不原地重写历史版本。
- 当前：数据库已通过租户、来源、外部文档标识和版本号建立唯一约束，文档正文、内容哈希、摄取任务和索引版本均可追踪。
- 剩余风险：目标数据库可能存在旧指纹与正文不一致的数据；本地回归不能代替部署前的目标数据审查。不再将“重复提交会覆盖正文”列为当前代码缺陷。
- 下一步：按[摄取升级手册](../operations/knowledge-ingestion-upgrade.md)备份并核对历史指纹，完成目标环境 V55 升级和幂等回归。更大并发和强杀恢复统一见 P1-2c；任务到文档版本的确定绑定已实现。重新建索引不得通过重复文档提交触发。
- 验收：目标环境指纹异常有明确处置记录，升级后正文与指纹不可变、重复请求不重排任务、历史 Citation 指向相同内容；不得原地重写历史文档来消除冲突。

### P1-2c 摄取租约与原子激活已修复，待生产故障验收

- 原根因：摄取任务曾按来源/内容哈希关联原文并取最新版本，可能混淆同内容文档。现已改为确定的 documentVersionId 绑定并加入 fencing，无法唯一映射的存量任务会阻止升级并要求审查。

- 2026-10-30 已修改：V56 增加 documentVersionId 外键与领取所有者；Attempt 作为单调 fencing 代次，续租/终态写入同时校验 owner、Attempt、RUNNING 和有效租约；激活索引与任务成功在持有任务行锁的同一事务内提交。调度器投递到最多 4 个活动任务的虚拟线程执行器，每租户本机一个活动批次、轮转领取、逐次计算时间，共享心跳池续租。
- 剩余验收：PostgreSQL 接管、迟到终态、旧所有者续租拒绝和激活回滚已在隔离实例通过；多实例负载、强杀和容器故障仍待验收。升级须先停旧 Worker，存量任务身份映射存在歧义会阻止 V56，不猜测最新文档；见[升级手册](../operations/knowledge-ingestion-upgrade.md)。本项尚不关闭。
- 验收：双 Worker 并发领取、租约过期接管、旧 Attempt 迟到完成、激活后回写失败和进程强杀均有真实 PostgreSQL 测试；旧 Worker 不能覆盖新 Attempt 或改变当前活跃索引。

### P1-2e 四格式原生摄取与来源追溯尚未完成

- 2026-11-09 已修复原生关键词检索的已知错表：V62 在新索引按表记录范围依据，先选范围再匹配区间，同表重叠保留待区分行与补录原文；跨业务套用只给范围依据。H02/H08/H09/H10 在三格式上有固定 K 回归。见[实测与边界](../fixtures/knowledge/pilots/maintenance-holdout-v1/scoped-v2/README.md)。[样品制度实测](../fixtures/knowledge/pilots/specimen-transfer-v1/README.md)新增三个可复现问题：无金额表的比较发起方依据漏召（S05）；同义范围无显式标题重合时漏目标行、扩容后还返回无关表头（S06）；同范围索引扩大后四路热读显著变慢。第三项的目录扫描已在[V63 固定样本复测](../fixtures/knowledge/pilots/specimen-transfer-v1/scope-postings-v63/README.md)改善；S05 已在[V64](../fixtures/knowledge/pilots/specimen-transfer-v1/comparison-v64/README.md)按双方依据修复，[S06 复测](../fixtures/knowledge/pilots/specimen-transfer-v1/controlled-terms-v1/README.md)已修复经审定别名下的漏证。仍缺其他领域的术语覆盖、更大语料、混合检索质量及真实 Agent 拒答验收（本机方舟 DNS 返回非全局地址，正式出站策略在调用前拒绝）。

- 2026-11-09 修复：[旧关键词基线](../fixtures/knowledge/pilots/procurement-approval-v1/baseline-keyword-dev-v1.tsv)中 B02 三格式 Top10 均漏中档行、B04 Excel Top5 缺表头；[同题复测](../fixtures/knowledge/pilots/procurement-approval-v1/amount-companions-dev-v1.tsv)已分别在 Top3/Top5 取齐。候选索引保存单位与端点明确的区间，关联取回仍受来源、版本、授权和 K 的约束。四块不能塞进 Top3；不把条件性审批当金额必审。多金额解释、跨来源冲突和生产分布下的质量/时延仍待独立验收。

- V60 已补四格式不可变原件、覆盖清单和按 Trace/现权回读；采购 Markdown/XLSX/DOCX 的 B04 多块判定已覆盖 PostgreSQL 上的发布与 Registry。评审确认的三个缺陷（不可达引用可发布、工具重复传正文、共享字符串导致派生文本超限）均有回归。浏览器原件上传与片段回读已接入，UI 接口模拟测试与数据库测试分开。Word 可索引简单段落/表行，修订或不支持结构整份不索引；B09 与 Excel 干扰项已有回归。待实现：PDF 解析、复杂 Office 结构/表头、缺失证据组补召回、完整流程联测、派生重建切换和分格式评测。[实现与回归边界](../architecture/rag-four-format-evidence-design.md#5-已实现的原件切片)。

- 当前：文本/Markdown 摄取可用；`TextChunker` 不理解 PDF 布局、表格单元格或图片像素。LangChain4j + MinerU 选型已确认，结构定位契约/Codec/来源覆盖评分于 2026-11-04 加固，但未安装部署 MinerU 或实现二进制 PDF 摄取，不能据此声称 PDF 可用。
- 设计进展（2026-11-03）：已补[实施设计与开源实践评审](../architecture/rag-structured-document-implementation-design.md)，明确当前任务文档唯一性/Chunk ID/正文存储的改造点、远端任务丢失与重复计算边界、结构/资产模型、完整来源 Manifest、API/权限和 20 个场景条目；未实际执行 D0 试跑，问题仍为待实现。
- 待实现：按[结构化文档摄取设计](../architecture/rag-structured-document-ingestion-design.md)完成 D0 版本/模型/许可与资源试点、D1 二进制原件/解析产物和租约任务适配、D2 富结构切分/完整索引/权限预览、D3 Agent/Grounding/Flowable 联合验收；保留 JSON/资产、页区域、表头单位和派生来源，不能仅接 Markdown 输出。
- 风险：部分页解析被误报全文，续表错合并或表头/单位丢失，图题/资产无原件引用，模型派生描述冒充权威正文，解析迟到污染新 Attempt；本地部署也须显式控制外部模型出站。
- 验收：固定原生/扫描/多栏 PDF、跨页表/图题及独立表负例，验证全页覆盖、结构/页区域与原件摘要、权限/删除传播、重试/强杀/迟到拒绝及旧 Profile 不受新 recipe 影响；关键结构错误阻断发布。不承诺任意跨页图重建或图表数值推理。最终答案与评测发布缺口仍由 P1-2a 跟踪，已有租约机制及生产故障验收仍由 P1-2c 跟踪，不重复关闭。

### P1-3 Agent Runtime 生产故障恢复验收尚未完成

- 当前：已有 Attempt 隔离、租约心跳、`SKIP LOCKED`、随机抖动、旧 Attempt 迟到结果保护、失败分类和人工重试；平台 Agent 每个逻辑步骤完成后立即持久化 Step 和 Checkpoint，Checkpoint 写入会再次校验当前 Attempt/租约，恢复读取按 Attempt 序号和步骤序号选择。
- 当前已增加受权限保护的活动运行取消命令：会清理租约、终止当前 Attempt、写入状态历史和操作账本；Worker 的迟到完成仍受 Attempt 条件保护。
- 当前已增加协作式暂停/恢复：QUEUED 可立即转为 PAUSED，RUNNING 在安全边界持久化后暂停；恢复保留 Checkpoint 并重新排队，重复命令幂等。浏览器已验证暂停、恢复、后端重启后重新领取和可操作失败详情。
- 当前已验证：MCP Worker 接管能够从持久化 Checkpoint 恢复并重新初始化会话；内存会话不作为恢复事实来源。
- 当前已加固：Heartbeat 使用实例级可配置有界共享调度池，并对活动注册数设置硬上限；单个续租阻塞不会阻塞所有 Run，容量耗尽会拒绝继续注册而不是无界增长。调度延迟、续租耗时、队列深度、活动注册数和容量均有低基数指标及告警。
- 已修复：引用按 Run/步骤/工具/参数/正文逐项校验；JSON 修复保留同一证据；声明了决策契约的流程按订单原值和来源放行；同一执行器不重复加载已见正文，当前权限仍须重验。已接入增量笔记和按需原文片段回读。两笔同租户大额采购覆盖连续两次压缩、冷恢复、错误 JSON、相反分支、串单及撤权；v5 增加四项回归：拒绝信号优先于 JSON 修复；已提交的工具按持久意图和原记录恢复；已验证答案无需模型重答即可提交 Run/Outbox；缩小摘要预算不使合法旧笔记失效。校验检查点本身写失败时回退到已持久化的候选，不回退到重新生成。详见[方案与旧版本升级边界](../architecture/agent-collaboration-design.md)。
- 2026-12-26 已补 Worker 进程停滞、失租、绝对截止与单槽回收的隔离测试。仍需生产规模的多实例强杀、网络分区、心跳失效及运行中外部调用边界暂停验证。RAG Evidence/大于工具审计上限的结果仍需接入独立对象存储与 `RetrievalTrace/EvidenceReference` 恢复。
- 下一步：原生路径保留容量/租约安全校准直至排空；新图按 D-1 验证内部恢复权威、稳定跨服务命令和旧检查点防污染，不再为同一图建设 Java 集中续租/Recovery。双采购恢复等价基线迁移为 G1/G2 门禁，既有缺口不因选框架关闭。
- 验收：租约失效或 Worker 被杀后能从最后完整 Checkpoint 恢复；旧 Attempt 不能覆盖新 Attempt；终态操作幂等；在目标并发和故障注入下 Heartbeat 调度滞后不越过 Lease 安全余量；压缩前后固定评测用例的工具选择、参数、引用和最终业务结果保持一致。

### P1-3a 迁移账号与运行账号的最小权限部署尚未形成标准模板

- 当前：应用支持通过 `WORKFLOW_MIGRATION_DB_URL/USERNAME/PASSWORD` 为 Flyway 配置独立迁移账号，未配置时兼容复用运行数据源；迁移版本唯一性已有自动测试，避免重复版本导致启动期失败。
- 缺口：现有本地数据库的表所有者和运行账号授权并不统一，尚无可直接复用的“迁移账号建表 + 运行账号最小权限 + RLS 策略”初始化模板与升级验证。
- 验收：全新数据库和存量升级均可由独立迁移账号完成，运行账号不是表所有者且仅具备所需权限，Flyway validate、应用启动和 RLS 负面测试全部通过。

### P1-11 工具幂等并发与参数冲突

- 当前：逻辑幂等键为 `runId + logicalStepId + toolCode`，参数哈希独立保存并比较；数据库实现通过带 claim owner、lease、fencing token 的 `INSERT ... ON CONFLICT ... RETURNING` 原子抢占 RUNNING 记录，FAILED 或过期 RUNNING 只有在参数哈希一致时才可由下一次 Attempt 重新领取；参数冲突会被拒绝，未抢占的 Worker 不会重复调用外部工具。V37 回填 V35/V36 窗口内创建的租户授权，V38 将无法证明结果的历史 RUNNING 记录标记为 UNKNOWN。
- 缺口：仍需在真实 PostgreSQL 并发环境补充双 Worker 压力测试，以及 UNKNOWN 副作用结果的人工核验流。
- 验收：同一逻辑步骤参数变化必须拒绝；并发调用最多一个外部执行者；已完成结果可复用。

### P1-9 工具元数据快照已冻结，待发布并发与生产验收

- 当前：AgentVersion 保存不可变工具代码集合；发布阶段会校验平台注册、租户授权、Schema 和执行模式；BPMN 节点只能进一步收紧；运行时执行集合为平台注册工具 ∩ 租户授权 ∩ AgentVersion 集合 ∩ 节点子集，未绑定工具会被拒绝。
- 当前：MCP 已具有 CatalogVersion/ToolSnapshot 和审核发布；V57 进一步在 AgentVersion 发布事务内冻结原生及 MCP 工具的名称、Schema、只读属性、能力、风险和副作用信息。运行时使用冻结元数据，仍复核当前授权/禁用/只读限制；注册且已授权工具缺快照时明确失败，不临时使用最新目录。
- 已验证：目录变更不影响版本、撤权隐藏工具、缺快照拒绝，以及隔离 PostgreSQL 的新建/存量迁移、快照不可变和跨租户引用约束；验证结果统一见状态页，不代替非超级用户 RLS、容器及多实例验收。
- 剩余验收：并发发布、目录变更竞争和目标部署环境升级；非超级用户 RLS 与 P1-1/P1-3a 联合验证。旧版本最初发布时的元数据缺失无法追溯重建，V57 的 UPGRADE_BASELINE 必须与新发布的 PUBLICATION 明确区分，见[工具快照升级手册](../operations/agent-tool-snapshot-upgrade.md)。
- 验收：发布版本引用不可变 ToolSet 快照，工具目录变更不能改变历史运行语义。

### P1-12 MCP 只读闭环尚未达到生产验收

- 当前：已完成 MCP-1/MCP-2 本地只读纵向闭环，并增加确定性 HTTPS 协议集成测试，覆盖 initialize、initialized、会话标识、SSE 多事件、批量响应、tools/list 和 tools/call；绑定更新要求已发布目录和实际绑定同时成立，目录快照采用独立本地事务提交，MCP 超时/不可用/限流/认证/协议/工具错误已进入类型化恢复分类，响应读取有界且不先完整装入内存；工具凭据只通过服务端引用解析，不进入模型或 API 响应。
- 当前已补齐：MCP 调用入口使用 Redis 原子租户令牌桶、并发配额和连接器熔断；会话缓存有界且带 TTL，凭据指纹变化会使旧会话失效；Worker 接管后从持久化 Checkpoint 继续执行并重新初始化 MCP，会话不作为恢复事实来源。
- 已验证：本地浏览器已完成模型规划、真实 MCP `tools/call`、结果回注、AgentRun 成功和 Flowable 完成，工具结果为 `{"count":5}`。
- 当前出站边界：SDK 与原生 MCP 已共用 GovernedHttpTransport，连接时执行 DNS 地址策略、TLS 身份校验、有界读取和总超时；基础 DNS 重绑定拒绝已有回归，不能继续写成“尚无地址保护”。生产代理/网关和私网审批统一见 P1-5。
- 待实现：凭据轮换的真实 Secret Provider 接入。
- 待验收：确定性 HTTPS MCP Server 容器故障注入、租户治理的真实多实例压力、真实 Secret Provider 轮换和 Worker 强杀端到端恢复；现有本地 HTTPS 协议和传输回归不代替这些场景。
- 前端现状：工具目录页已具备连接器创建、发现、发布和安全删除未发布草稿的入口；Agent 版本页已提供已发布 MCP 工具的可视化绑定入口。
- 边界：在上述验收前不得称为生产可用 MCP；不得开放写工具、stdio、任意 HTTP 工具或运行时发现即调用。
- 验收：未授权租户、未绑定工具、Schema 不合法、超时、超限响应、MCP 协议错误和重启均有自动化负面测试，且 Flowable 不误推进。

### P1-4 结果策略与 Agent 运行规则仍需租户化

- 当前：已支持 Schema 校验、空结果、部分结果、业务拒绝、内容过滤和显式 `resultStatus`。流程失败策略现已区分保持运维、继续空结果和 BPMN 人工复核；人工复核模式会输出稳定的 `agentReviewRequired`、Run/结果状态和错误码变量，由流程图中的网关进入显式 UserTask。部署解析会沿 Agent 节点下游图验证存在引用 `agentReviewRequired` 的条件路径且最终到达 UserTask。单元测试已覆盖三种分支和错误图拒绝，真实 Flowable/PostgreSQL 同事务路由测试已在 Testcontainers 环境通过。
- 已有可选证据核验、工具分层、主子结果字段绑定和调用次数限制。仍缺少更细的租户业务规则、整组费用硬上限和高风险写工具执行前人工确认。
- 验收：只有通过结构、业务、证据和 Guardrail 的结果才能推进流程，规则版本可追溯。

### P1-5 Provider 出站安全仍需纵深治理

- 当前：默认 HTTPS、超时、响应大小限制及常见 IPv4 内网地址拒绝已存在；开发环境可显式放行本地 HTTP。
- 剩余缺口：私有 Provider 审批、统一出站网关与生产代理边界验收。模型、原生 Provider、Ark 和两条 MCP 路径已统一连接时地址校验；已修复缺陷与回归记录见状态页。
- 2026-10-30 后续修改：地址策略新增 IPv6 ULA/过渡地址、CGNAT、基准/文档/保留网络及平台虚拟地址拒绝，混合 DNS 答案中任一不允许地址会使整组失败；默认 LangChain4j 模型与 OpenAI Embedding 传输改由成熟 HTTP Client 的连接 DNS 解析器执行同一策略，禁止重定向和传输层自动重试，并保留 TLS 主机名验证、有界响应和请求后资源关闭。新增连接时重解析为私网时不发送 HTTP 请求的真实本地测试通过。后续四项整改已把相同连接策略统一到原生 Provider、Ark 与 MCP；私网审批和统一出站网关未完成，本项不关闭。
- 验收：未授权私网、异常端口、DNS 重绑定和元数据地址全部拒绝；授权私有 Provider 有明确审批和审计。

### P1-6 租户与 Provider 公平调度仍需跨实例配额

- 当前：Worker 已有有界线程池、队列及租户 RUNNING 数量筛选，默认阈值 2；COUNT 后锁不同候选 Run 存在并发竞争，不能视为跨实例硬上限。
- 当前已增加 MCP 外部调用边界的跨实例租户令牌桶、并发硬上限和连接器熔断；该治理不替代 Worker 领取公平调度。
- V67 新图组件：已实现图接管 outstanding、全局/租户领取上限、持久等份轮转、调用包络/资源硬上限和未知隔离；同数据库竞争与恢复已回归。有预算图片段持久让出，有界 Worker 不预取，调用中不释放槽位。模型/工具已存回执独立只读恢复并复核授权；不能因隔离额度要求模型重答。
- V68 补齐全平台 Run 创建/终态重试事务准入（含 NATIVE），认证 HTTP/Worker CLI 与 artifact 领取、Provider/连接器共享账户配置及 append-only revision 审计已接通。默认不开启图宿主，不自动切换业务版本。
- 缺口：未知请求可信对账、整体图运维、拒绝/积压指标、加权/管理预留及全部配额策略统一版本管理仍待闭环；最终 ACK 业务接纳已由 V69 实现，账户映射审计不能冒充全部治理策略历史。原生在途硬上限尚未由图机制替代。同步槽位仍持有 checkpoint 连接，嵌套调用精确计数与异步 I/O 待实现。目标见[资源治理](../architecture/agent-resource-governance.md)，不自研第二套图节点任务队列，也不把测试中的小并发等同容量验收。
- 验收：单一租户或慢 Provider 不能长期占满全部执行资源，跨实例压力测试下无无界线程、连接和重复领取。

### P1-7 核心服务与查询仓储仍偏大

- 当前：运维命令仓储已从 Worker 执行仓储拆出，参与人协调和完成事件已有独立边界。
- 缺口：`JdbcAgentRunExecutionRepository`、`AgentRunWorkerServiceImpl`、Flowable 查询/运行服务仍混合 SQL、映射和部分业务编排；2026-10-30 已将知识 Profile 分页 Scope 改为批量加载，消除每行额外 SQL 往返，其余职责拆分仍待实施。
- 验收：查询、命令、映射、状态决策和持久化职责分离；领域规则不复制到 JDBC；核心状态机均有领域测试；分页列表使用批量查询或聚合查询，查询次数不随结果数量线性增长。

### P1-8 核心覆盖率和故障集成测试低于长期目标

- 当前：JaCoCo 已配置真实 `check`，当前阈值是保守基线；最近一次后端全量验证与历史 Docker 基线统一见[完成判定与质量记录](../status.md#五完成判定)。本地数据库真实回归已执行，不等于其他跳过套件或容器/多实例验收通过。
- 缺口：当前门禁仅要求行覆盖率 25%、分支覆盖率 15%，核心模块仍需逐步达到 60% 以上；Worker 强杀、租约过期、多实例竞争、重复消息、事务回滚、知识摄取迟到结果和更多真实 Provider/MCP Server 兼容性场景仍需补齐。
- 工程验收：在全新环境通过声明的 JDK、Wrapper 和锁定依赖复现构建，运行必需容器套件并归档零跳过门禁结果；工具版本已固定，不再重复跟踪原 P1-13 的实现工作。
- 验收：关键安全、租约、状态机、恢复和流程推进路径达到更高覆盖率，不能只用 Mock 证明闭环。

已关闭条目、整改说明及测试数字只在[项目状态](../status.md)维护；历史交付记录保留在 Git 历史及 `docs/workflows/`，不在开放问题清单内叠加多批次测试结论。
