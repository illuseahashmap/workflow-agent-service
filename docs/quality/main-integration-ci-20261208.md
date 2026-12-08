# 集成分支回归 main：CI 验证

日期：2026-12-08。作为开发基线合并，不改变 `productionReady=false` 或真实模型/业务链路验收边界。

## 合并前检查

通过后端、前端及聚合项目 PR 触发完整 Actions，而不是把仅有的评测工具绿灯当作全量通过。前端质量门禁、聚合镜像构建、后端 API 契约和评测工具首轮已通过。

LangGraph 首轮运行 `48019775725` 失败：119 个 Python 用例中 118 通过，Java/PostgreSQL 桥接用例失败，根因为 `RunEvidenceSnapshotIntegrationTest` 应用向量迁移时，CI 的 `postgres:18.1` 未安装 vector 扩展。

将服务镜像改为与 `KnowledgeDatabaseFixture` 和 `PgvectorMigrationIntegrationTest` 一致的 `pgvector/pgvector:pg18-trixie`，并在测试前显式创建扩展，提前暴露环境缺项。没有跳过测试、放宽断言或修改业务迁移。

修复后须重新确认 Backend Verify、LangGraph Runtime Verify、RAG evaluation tooling 全部通过；前后端合入后更新聚合项目锁定提交，并验证 main 上的 Actions。最终结果以对应 PR 和提交的 Actions 为准。
