# 管理员初始化修复与真实模型验收

后续已修复工具结果交付和重复检测，并保持原预算完成独立批次，见[前后对照](tool-context-live-comparison-20261222.md)。本文保留原始失败基线。

## 结论

2026-12-22，源提交 `3b35a56e6ec63975206af22801ce43fc92fc4daa`，包含 `codex/integration-hardening` 的 `2d65f68` 及管理员初始化修复。**受限数据库账号首次启动已恢复；5 个真实用例均因工具预算耗尽失败，严格通过 0/5。** 人工兜底成功不等于 Agent 验收通过。

## 初始化修复

初始化入口先建立受信 system-worker 上下文，再通过 TransactionTemplate 开启独立事务，确保连接借出时已经携带 RLS 上下文。异常回滚后清理上下文；重复启动不重置已有密码。不提升应用账号权限、不手工插管理员、不绕过 RLS。

新增 3 项单元测试与 1 项真实 PostgreSQL 集成测试，覆盖上下文先于事务、异常清理、首次创建及重复启动。实际服务在 NOSUPERUSER / NOBYPASSRLS 账号下完成管理员初始化，V89 迁移成功，迁移账号与运行账号分离。

## 真实模型结果

执行手册：`docs/operations/remote-evidence-verification.md`。通过原生安装器发布独立核验版本，再一次性启动 ready、missing、scope、unknown、injection；没有重复启动、提高预算或修改金标。

| 项目 | 本轮结果 |
| --- | --- |
| 真实用例 | 5 |
| 严格自动通过 | 0/5 |
| 工具预算失败 | 5/5，GRAPH_TOOL_BUDGET_EXHAUSTED |
| 真实模型调用 | 25，deepseek/deepseek-v4-flash |
| 输入 / 输出 Token | 71,931 / 3,331 |
| 原文核验 attempt / verdict | 0 / 0 |
| 误放率、误拒率、金标争议 | 未评估，没有可判定候选 |
| 最终人工任务 | 5 个 SERVICE_REVIEW，负责人 evaluation_admin |

每个 Run 的上限保持模型 8 次、工具 4 次；模型反复请求 knowledge_search，工具调用有成功返回，但未收敛为最终候选。第五次模型响应仍请求工具时触发预算拒绝。各实例都有 workflow_resumed_at，唯一人工复核任务已建立。scope、unknown、injection 即使兜底任务名称与预期相同，也因 Run 失败且无核验裁决而不计通过。

已获取授权制度及服务协议证据，不能把失败归因于“没有检索到任何内容”。需要进一步检查结果引用回读、上下文组装、重复检索与候选生成之间的衔接；仅凭账本中的请求引用，尚不能断言模型实际收到的完整提示有什么问题。

## 验收边界与下一步

1. 保留本轮失败基线，新增结果回读与连续相同检索的回归用例；不要仅扩大工具预算掩盖不收敛。
2. 先让 ready 与 missing 形成候选并进入核验，再重跑完整五例，验证正确决策、原文例外和唯一任务交接。
3. 错误服务承诺、忽略时效、注入候选的真实核验，撤权及恢复后核验幂等仍未覆盖。本轮无候选，不继续花费模型预算制造同类失败，不将离线机制测试算成真实通过。
4. 小模型替换、压缩后遗漏和误放/误拒质量尚无结论。此批是原文核验五例，不是 rag400 四组检索评测，也未恢复保留集。

## 环境与原始产物

专用本机 PostgreSQL 17.5 / pgvector 0.8.2，Java 25.0.5、Python 3.12，依赖由 uv.lock 冻结。独立业务库与 Checkpoint 库保留现场；本次启动的 Java、Worker、Redis 在所有 Run 结束后停止。未连接业务库，无新增向量模型调用。

前置及回归命令、退出码见产物 execution.json；真实部署启动命令见 live/demo-execution.json。手册指定离线 Java 50 项无跳过、Python 98 项和构建结果由原始日志及测试 XML 复核。

产物位于 `docs/quality/artifacts/bootstrap-live-20261222/`：summary.json 为汇总，live/runtime-evidence.json 保存逐例账本与流程任务，live/checkpoint-history.json 保存授权接口导出的检查点投影，test-reports 保存测试报告，reproduction 保存本批外部编排脚本。脚本中的配置位置仅为引用，配置和密钥不随包提交。

SHA256SUMS.json 覆盖原始文件，ZIP 及 archive.json 提供完整包与哈希。发布前扫描已知凭据值，并检查 Git 中的字节哈希；旧失败批次不覆盖。
