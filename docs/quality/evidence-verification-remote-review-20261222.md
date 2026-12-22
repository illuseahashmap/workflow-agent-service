# 原文核验远端验收：2026-12-22

后续进展：管理员初始化已修复并完成真实五例执行，详见[修复及真实模型结果](bootstrap-fix-live-verification-20261222.md)。下文保留首次阻塞批次的原始结论。

评测源：`codex/integration-hardening` / `2d65f686c13b2f1ba3e5e033b7d85cd43ba20d22`。结果归档到 main，不将功能分支未经合并的实现混入此次文档提交。

## 结论

**离线门禁通过，真实模型评测被管理员初始化阻塞。** 没有创建 Run、没有实际模型调用，不能给出准确率、误放率或误拒率。

| 验收项 | 结果 |
| --- | --- |
| 手册指定 Java 测试 | 46 项通过，0 跳过 |
| 手册指定 Python 测试 | 98 项通过 |
| 后端构建 | 成功 |
| 新库 V89 迁移及 Flowable 顺序 | 分离迁移账号后成功，上次顺序问题修复 |
| 受限账号管理员初始化 | 失败：默认租户被 RLS 隐藏 |
| 5 个真实工单用例与反例矩阵 | NOT_RUN，真实模型调用 0 |

## 阻塞原因

默认租户实际存在且 enabled=1。相同运行账号无上下文时查询为空，设置受信上下文后的只读查询能查到；运行账号始终不是超级用户，也没有 BYPASSRLS。

`PlatformAdminBootstrap.run` 开启事务前未设置受信上下文，数据源借出连接时把 RLS 上下文设为默认拒绝，随后报 `Default tenant is missing or disabled`。这是初始化调用链问题，不应通过手工补租户、插管理员或提升应用数据库权限解决。

建议在事务获取连接前建立受信初始化上下文，并增加无超级用户/无 BYPASSRLS 的新库及重复启动测试。仅在已开启事务的方法内部设置 ThreadLocal 可能无法影响已经借出的连接。

首次用运行账号执行迁移也被 RLS 拒绝；已按手册分离迁移和运行账号后完成 V89。原始失败日志保留，没有 repair、清库或修改迁移脚本。

## 下轮执行

先修复管理员初始化并验证首次启动，再按功能分支的 `docs/operations/remote-evidence-verification.md` 发布独立核验版本，执行 5 例、错误候选、预算、撤权和恢复幂等验收。必须观察实际候选及核验回执，不能以人工兜底或离线测试代替真实通过。

本轮 PostgreSQL 17.5，不声称已验证手册推荐的 18；没有 Docker 的可选空库测试未运行。未补算向量、未运行保留集、未修改金标。新增 Worker/Redis 已停止，隔离数据库保留现场。

## 证据

- [完整报告](artifacts/evidence-review-20261222/README.md)
- [命令和退出码](artifacts/evidence-review-20261222/execution.json)
- [只读诊断与未执行矩阵](artifacts/evidence-review-20261222/startup-diagnosis.json)
- [原始文件哈希](artifacts/evidence-review-20261222/SHA256SUMS.json)
- [完整结果 ZIP](artifacts/evidence-review-20261222/evidence-review-20261222.zip)及[ZIP 哈希](artifacts/evidence-review-20261222/archive.json)

原始启动日志、测试报告和外部执行脚本一并回传。已扫描已知凭据值，配置和密钥不入库。
