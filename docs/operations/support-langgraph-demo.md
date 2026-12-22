# 并行 LangGraph 客户故障预检演示

本演示复用 [原生演示](support-rag-demo.md) 的知识源、已发布检索 profile、模型和固定负责人。流程 key 为 `support_escalation_graph_demo_v1`，名称为“客户故障升级预检（LangGraph 演示）”。原生 `support_escalation_demo_v1` 保留；不修改旧版本或旧 Run 的后端。

## 部署

1. 按 [本地环境](local-development.md) 初始化独立的检查点数据库，使用官方 saver setup。Python 运行账号仅有该库数据读写权限，不传入业务库或模型凭据。
2. 按 [图宿主手册](graph-dispatch-host.md) 配置 Java 和 Python 相同的 Worker token、artifact SHA-256；本机使用显式 loopback HTTP，正式环境使用 HTTPS。启动 Java 图宿主、原生 Worker 和 Python Worker。开启图宿主不会切换原生版本。
3. 使用平台管理员 `/agent-runtime/resources` 配置实际 Provider ID 的共享账户及 `BUILTIN/knowledge_search` 的资源绑定。不要覆盖已有绑定或用新别名绕过活动/隔离许可。
4. 将 [图演示配置样例](../fixtures/demos/support-escalation-v1/graph-config.example.json) 复制到仓库外，填写 `artifactDigest`。保留 `baseUrl`、`username`、`passwordEnv` 和三个固定负责人字段，密码仅通过环境注入。
5. 执行 `python scripts/demo/install-support-graph-demo.py --config <外部配置> --source-state <原生演示状态> --state <新的外部图演示状态>`。安装器创建独立 Agent 和流程，复用源版本的模型、输入/输出 Schema、知识 profile，不重新导入文档，不更改容量。

artifact 的生成应覆盖 Python 源码及锁文件，并固定文件排序、相对路径和字节；两端及已发布版本必须一致。改图代码时发布新 artifact 和新版本，不改旧 Run。

安装中断后使用同一 state 继续。服务已接受但本地尚未保存时，先核对版本/部署，不盲目重建。更改源版本、负责人或 artifact 后必须重新审查新版本，不能改写已发布绑定。

## 前端输入

启动“客户故障升级预检（LangGraph 演示）”，业务变量名 `ticket`、类型 JSON，值只填写 `cases.json` 中的 `ticket` 对象。不要再次套一层 `ticket`。直接调用流程 API 时才使用 `variables: {"ticket": {...}}`。

三种预期任务：`ready → L2_ACCEPT`、`missing → L1_SUPPLEMENT`、`scope → SERVICE_REVIEW`。均由已配置固定人员处理。Run 成功、检索证据、输出判断和实际任务必须一起核对；异常转人工不算业务场景通过。

## 运维与验证

- 图 Run 暂停：`POST /agent-runs/operations/{id}/pause`，提交 reason。
- 恢复：`POST /agent-runs/operations/{id}/resume`，提交 reason 和 resumeWindowSeconds；不会延长原 Run 截止时间。
- 取消：`POST /agent-runs/{id}/cancel`。等待 Run 终态及 Flowable 人工任务，接口接受不等于已交接。
- 历史终态图 Run 不支持原地重试；保留原始证据，修复后创建新实例。已完成 Flowable 交接的原生 Run 也不允许重新排队。
- 领取前取消没有 Attempt，仍必须通过 attemptId=0 的终态完成消息交接人工。修复前已被消费忽略的历史事件不能通过重复模型调用补救，应保留现场并按流程运维处理。
- 原生模型结果被策略拒绝时，`MODEL_REJECTED_DIAGNOSTIC` 检查点保存至多 16,384 字符的响应正文并标记截断；同一次失败调用保留实际模型、请求 ID 和用量。诊断不作为业务输出，不进入恢复检查点。权限沿用 Run 查询边界，不写普通日志。
- 图端模型响应本来就先于策略解释写入持久账本；不能把前端调用条目为空当作零调用/零费用。

本轮真实模型及恢复证据见 [验收记录](../quality/support-langgraph-demo-20261129.md)。它不代替多实例压力、未知外呼强杀或网络分区测试。

## 图运行详情展示

运行详情 API 新增可选 `graphTrace`。仅 LANGGRAPH 后端返回图端只读投影，模型列表来自 v1/v2 调用账本（含实际用量、请求 ID、物理调用次数及最多 16,384 字符正文）；步骤来自工具引用、验证、路由、规划、摘要和回读记录；恢复来自停止、纠偏、工具失败及人工操作记录。所有查询按 tenantCode + runId 过滤，不返回 capability、Worker token、调用许可 token 或模型凭据。

前端图详情使用这些列表，不再拿原生空表显示为零。模型条目上限 200，步骤和恢复各 500；按操作类型展示，不声称完整按时间排序。检查点页现通过独立只读服务展示 Python 持久化完整历史，并另列 Java 最近交接摘要；配置与分页说明见 [检查点历史](langgraph-checkpoint-history.md)。原生详情列表不变；历史图 Run 无需重新执行即可查询。

独立核验流程的部署、离线检查与五例真实验收见[远端原文核验](remote-evidence-verification.md)。
