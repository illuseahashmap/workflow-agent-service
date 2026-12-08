# 客户故障演示 LangGraph 并行验收

日期：2026-11-29。本机真实 Java HTTP、Python Worker、独立 PostgreSQL checkpoint、现有 Provider `deepseek-v4-1-flash-261017`、实际知识检索及 Flowable 人工任务。原生 Agent v2 / versionId 16 保留；独立图 Agent v1 / versionId 17，流程 `support_escalation_graph_demo_v1`。

## 真实调用结果

| 批次/场景 | Run | 结果 | 实际任务 |
| --- | --- | --- | --- |
| 首轮材料齐全 | 59 | 成功 | L2_ACCEPT |
| 首轮缺少信息 | 60 | 成功 | L1_SUPPLEMENT |
| 首轮范围争议 | 61 | 失败：AGENT_OUTPUT_NOT_JSON | SERVICE_REVIEW（异常交接，不算场景通过） |
| 协议提示修正后材料齐全 | 62 | 成功 | L2_ACCEPT |
| 协议提示修正后缺少信息 | 63 | 成功 | L1_SUPPLEMENT |
| 协议提示修正后范围争议 | 64 | 成功 | SERVICE_REVIEW（业务判断正确） |
| 持久响应后暂停、重启 Worker、恢复 | 65 | 成功，generation 1→2，一个 Attempt，每个模型 operation 仅一次物理发送 | L2_ACCEPT，单个人工任务 |
| 修复前领取前取消 | 66 | CANCELLED，但未交接：失败现场保留 | 无 |
| 修复后领取前取消 | 67 | CANCELLED，零模型调用 | SERVICE_REVIEW |
| 原生兼容复验：缺少信息 | 68 | 成功 | L1_SUPPLEMENT |

修正后三场景均返回实际检索引用并由 admin 接单。完整模型返回、实际调用次数及运行配置保存在 [机器证据](evidence/support-langgraph-live-20261129.json)。不能用 3/3 推算长期成功率；首轮失败不从报告删除。

## 根因修复

1. **工具协议提示冲突**：图 v2 没有发送原生 tool definitions，通用提示却要求 native tool call。真实 Run 61 返回 DSML 标签，tool_call=null。统一为当前协议，v2 明确要求 JSON，拒绝执行 XML/DSML 文本，不添加绕过授权的自定义解析。
2. **场景二错误分类**：`AGENT_RESULT_STATUS_INVALID` 被合并为业务拒绝，现明确归入 OUTPUT_CONTRACT / WAIT_FOR_REVIEW，前端提示协议异常。Run 56 没有保存原始响应，无法追溯到底是重复字段还是非法状态，不能声称已确认当次具体输出。
3. **拒绝响应诊断丢失**：原生响应策略拒绝携带真实响应到同一失败事务，保留请求 ID、实际模型、用量及有界正文检查点；不发布为业务输出、不混入 STEP_COMPLETED 恢复。旧历史数据不伪造回填。
4. **已交接后误重试**：原生重新排队增加 workflow_resumed_at 保护。流程关联失败在前端提供“查看流程与人工任务”，不鼓励直接重复旧 Run。
5. **无 Attempt 取消丢失人工交接**：完成消费端原先只接受 attemptId=0 的 FAILED/TIMED_OUT，漏掉 CANCELLED。补齐零 Attempt 取消分支，继续核对节点激活身份。修复前 Run 66 的事件已被消费，未改写消息或强制重跑，保留为历史故障现场。

## 回归

- Java 执行器、结果策略、恢复策略、诊断保留：41 项通过；Flowable 完成服务含新增无 Attempt 取消：7 项通过。
- Docker 隔离 PostgreSQL：SupportRagDemoHttpIntegrationTest、SupportDemoRoutingTest、AgentBusinessHttpIntegrationTest 三套通过，无跳过。其中通过实际 HTTP 检查拒绝响应诊断、真实用量保留、人工交接后 retry 返回 409。
- 前端既有 51 单元测试通过；新增结构化快照与安全文本渲染 2 项通过，类型检查、相关 ESLint 和 Vite 构建通过；真实本机登录打开 Run 63，已检查结构化结果截图。

额外 GraphGatewayIntegrationTest 因未提供专用隔离 JDBC 环境跳过 1 项，不计通过；本轮图链路证据来自上表真实本机运行。

## 边界

恢复测试为模型响应持久化后受控暂停并重启 Worker，不是未知在途外呼时强杀。取消复验发生在领取前，不能证明远端请求可取消。没有完成网络分区、多实例压力或统计可靠性测试。共享 Java 层的安全结果策略没有放宽，重复字段/拒绝结果仍失败关闭。

操作入口与输入格式见 [并行部署说明](../operations/support-langgraph-demo.md)。本机前端保持 5174、后端 8080；现有原生演示入口未停用。

## 图详情观测补齐

同日补齐只读 `graphTrace` 投影及独立图端详情组件，不复制或伪造原生记录。历史 Run 69 实测显示模型 2、执行记录 5、检查点摘要 1；Run 65 显示两条暂停/恢复记录；取消 Run 67 保持模型 0，Run 68 原生列表仍正常。模型原始返回折叠展示，最长 16,384 字符。检查点明确只展示最近派发摘要，不冒充 Python 完整历史。

Docker PostgreSQL 图端回执重放/查询隔离测试与 HTTP 原生回归各 1 项通过，无跳过；前端 54 单元测试、类型检查、ESLint、生产构建通过。已通过真实浏览器登录检查 Run 69 页签和模型用量。只读查询不产生模型费用，不修改历史执行数据。

## 详情布局与逐步内容补齐

修复检查点摘要标签和值重叠，改为中文字段、共享状态组件及本地时间格式；窄窗口自动堆叠。执行尝试、模型响应、执行步骤、状态历史和结果快照统一使用状态组件。

执行步骤与模型调用支持逐行展开：模型返回和用量、工具调用参数、实际工具回执、校验依据。工具回执通过租户、审计 ID 和幂等键关联现有审计记录；正文限 16,384 字符并显示截断提示，不修改历史数据。缺失正文明确提示，不伪造记录。检查点仍是最近派发交接摘要，不是 Python 完整检查点历史；步骤按类型分组，不声称是完整时间线。

验收：Docker PostgreSQL 图持久化集成测试通过；前端 56 项测试、类型检查、相关 ESLint 和生产构建通过。真实浏览器检查 Run 69：模型调用 2、执行步骤 5，可展开检索参数；只读接口核对实际工具返回与校验内容。桌面及窄窗口标签和值无重叠。本机已重新构建并启动后端，前端已更新，无需重新执行历史 Run。


## 完整检查点历史验收（2026-11-29）

后续补齐独立 Python PostgresSaver 历史读取，替代此前仅展示最近交接摘要的限制。Java 先检查当前租户及 Run 查询权限，Python 根据租户/Run 推导 thread ID；专用账号只读检查点表，不持有执行锁，不调用模型。前端按游标加载到最早检查点，可展开父检查点、后续节点、状态与操作/回执引用。未配置、服务故障与空历史有不同提示，切换 Run 时丢弃过期请求响应。

验收：Python 图语义、分页/隔离/脱敏及独立 Docker PostgreSQL 冷恢复回归 61 项通过，0 skipped；Java 权限、身份转发、分页及故障状态测试 2 项通过；前端 59 项测试、类型检查、相关 ESLint 和生产构建通过。初次本机联调发现 Jackson 2 树对象在当前 HTTP 序列化器下被当普通 Bean，已改为标准 Map 传输并补 JSON 响应断言；真实 API 和浏览器复验通过。

历史 Run 69 和暂停恢复 Run 65 各 10 个检查点，分页核对无重复且父子链连续；领取前取消 Run 67 有 1 个 STOPPED 检查点；原生 Run 68 返回 NOT_APPLICABLE，仍使用原生详情。浏览器实际展开 Run 69 状态，确认能查看检索/校验引用；本轮无新增模型调用。状态正文限 32,768 字符且提示截断，绑定与执行凭据不公开。完整指现有图根命名空间中仍保留的持久记录，不能恢复已清理数据。

部署和远端复用见 [检查点历史说明](../operations/langgraph-checkpoint-history.md)，含只读角色 SQL 和配置键。
