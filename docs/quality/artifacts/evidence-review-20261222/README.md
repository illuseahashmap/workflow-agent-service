# 原文核验真实链路验收：2026-12-22

## 结论

源提交 `2d65f686c13b2f1ba3e5e033b7d85cd43ba20d22`，来自 `codex/integration-hardening`。离线门禁通过，但真实链路在管理员初始化时阻塞；5 个业务用例及反例矩阵未执行，模型调用 0。不得报告 0% 误放/误拒或“真实模型通过”。

## 已执行

- uv frozen 依赖安装通过。
- 手册指定 Java 校验通过，46 项测试、无跳过；包含原文核验、授权证据、预算、持久化与完成交接的离线机制测试。
- Python 指定套件 98 passed；安装器单元测试记录见 offline-java.log。
- Maven package 成功；没有 Docker，未把手册可选 Docker 空库测试记为通过。
- 新建业务库和独立 checkpoint 库；官方 saver 初始化、受限 Worker/只读角色与核准模型清单准备完成。
- baseline-on-migrate=false 下 V89 迁移完成，Flowable 随后启动，证明上轮建表顺序问题已修复。

## 阻塞及证据

首次使用受限运行账号兼做迁移，在 agent_tool_definition 种子数据写入处被 RLS 拒绝。按文档分离迁移账号与运行账号后，迁移成功；未 repair、清表、修改 SQL、放宽 RLS 或给运行账号 BYPASSRLS。

随后 PlatformAdminBootstrap 报 `Default tenant is missing or disabled`。只读核对确认默认租户 enabled=1；相同受限运行账号无上下文查询为空，事务内设置受信 system_worker 上下文后能读到。该诊断事务最终回滚，未新增管理员或任何业务账本。

PlatformAdminBootstrap.run 带 @Transactional，但没有在事务获取连接前建立受信上下文；TenantRlsDataSourcePostProcessor 在借出连接时写入上下文，导致初始化读取被 deny-by-default RLS 隐藏。仅在方法内部查询前设置 ThreadLocal 也可能过晚。

建议用受信初始化入口在开启事务之前建立上下文，再执行管理员创建与角色授权；增加非超级用户、无 BYPASSRLS 的全新库启动回归，覆盖首次创建和重复启动。不要通过长期使用 postgres 作为应用账号或手工插管理员来解决。

## 未覆盖

ready、missing、scope、unknown、injection，以及错误服务承诺、忽略时效、文档注入、真实预算拒绝、撤权和恢复后核验幂等均 NOT_RUN。零 Run、零核验占位、零裁决、零用户记录见 startup-diagnosis.json。离线机制测试不能替代真实模型质量。

本机 PostgreSQL 17.5 / pgvector 0.8.2、JDK 25.0.5.1、锁定 Python 环境；不声称 PostgreSQL 18 已验收。模型清单端点已核对，但聊天推理未实际发生。本轮无新向量、无保留集、无金标修改、无失败重试抬分。失败测试库和日志保留，新增 Worker 与 Redis 已停止。

## 复核

execution.json 保存命令和退出码；startup-diagnosis.json 保存迁移与只读诊断；test-reports 保存 Surefire XML；reproduction 保存外部编排脚本。脚本用于说明本批实际执行方式，不是可直接覆盖现有环境的一键重跑工具。

配置文件、密码、Worker Token、API Key 不回传。SHA256SUMS.json 覆盖原始产物和报告；ZIP 哈希在 archive.json。产物通过已知凭据值扫描。首次和第二次启动日志都保留，不覆盖失败记录。
