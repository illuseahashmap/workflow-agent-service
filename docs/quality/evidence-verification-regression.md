# 独立原文核验回归记录

2026-12-21，JDK 25、本机临时 PostgreSQL 18 + pgvector 与 PostgreSQL 17 测试容器。已完成[两轮设计审查](../architecture/graph-evidence-verification.md)。

| 范围 | 结果 | 边界 |
| --- | --- | --- |
| check-evidence-verification.py | 46 Java、4 Python 通过，未跳过 | 模拟 Provider，真实数据库、回执、预算、撤权、未知外呼、分页和 Flowable 回归 |
| 空库启动与迁移 | 5 Java 通过，未跳过 | HTTP 客服演示使用原生测试模型，关闭自动 baseline，迁移至 V89 后建引擎表，含撤权失败交接 |
| Worker 图、memory v2、HTTP 网关 | 98 Python 通过 | 协议回归，无付费调用 |
| verification-report.sql | 空结果查询成功 | 在隔离 V89 库验证语法和列名，未验证真实裁决 |
| 真实 Java + LangGraph 核验 | NOT_RUN | 远端按[五例和反例](../operations/remote-evidence-verification.md)执行 |

Java 定向测试同时执行 Checkstyle。包含分页引用编号修正以及记忆失败停止原因的持久化白名单补齐。未执行仓库全量测试。核验器按完整原文集做单次判定，超过额度拒绝，未实现跨批合并。只能核查本次已检索的原文，不能证明所有相关知识都被召回。不能从模拟结果推算错误放行率、压缩准确率或小模型替代效果。
