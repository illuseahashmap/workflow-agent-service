# 输出预算修复与运行记忆真实模型复评

日期：2026-12-13。源提交 `45e792f705f325cf8a076d7ce1515e32a8940639`（main）；根项目 `ba67860fbc5da967415db23c5a943d179179e803`。

## 结论

输出预算修复明显减少截断，但摘要替代原文仍显著损失任务正确率，不能作为生产默认压缩策略放行。分页回读解决组件样本中的交付缺失；模型关系过滤仍仅限实验。Java + LangGraph 实际链路因新库启动迁移顺序问题阻塞。

## 执行口径

- 固定 DEV 60 题，每题三次，三个压缩条件共 540 条。未运行保留集。冻结复用 memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl，不重新检索、不调用 Embedding。
- 回答 4096、摘要/评分/关系各 8192 Token；context=1,000,000，total=131072，answer reserve=8192，摘要上限 2048 UTF-16 单元。相同真实模型，默认 reasoning 参数不变。
- 先完成依赖安装、34 项工具测试、离线预检、18 条冒烟；再执行主批及邻片 observe/apply。脚本退出码均为 0，不代表全部题目通过。失败计入分母，不重试抬分。
- 当前批与历史批的源码、摘要提示及角色预算不同；仅作演进对照，不能将差值全部归因于增大 Token，也不是四组 RAG 检索新成绩。

## 压缩对照

| 条件 | 本次自动通过 | 上轮自动通过 | 新增通过/新增失败（题次） | 生成状态 | 金标争议 |
| --- | --- | --- | --- | --- | --- |
| repeated | 90/180 (50.00%) | 56/180 | 52/18 | {"SUCCESS": 148, "SUMMARY_INVALID": 29, "ANSWER_INVALID": 2, "OUTPUT_LIMIT": 1} | 1 |
| single | 120/180 (66.67%) | 94/180 | 53/27 | {"SUCCESS": 178, "SUMMARY_INVALID": 2} | 0 |
| uncompressed | 172/180 (95.56%) | 166/180 | 13/7 | {"SUCCESS": 178, "ANSWER_INVALID": 2} | 0 |

自动通过按既有金标动作、事实与引用判定；不擅自把合理但动作不匹配的答案改判成功。三次重复不是三个独立问题，聚类配对置信区间保留在原始 report.json。

### 摘要与输出失败

回放原始响应与冻结证据，按现有校验条件定位 31 条 SUMMARY_INVALID：26 条累计未解决问题超过 32 项，2 条字段集合不符，3 条 JSON 非法。模型重述旧问题时，字符串集合合并不能消除语义重复；这不等于存在 32 个真正不同的业务问题。回放未修改任何原始成绩，详见 summary-validation-replay.json。
主批摘要与评分 OUTPUT_LIMIT 均为 0；回答 1 条 OUTPUT_LIMIT。预算修复与语义保真是两个不同验收项。

## 邻片回读与关系实验

10 个边界场景，每条件三次；observe/apply 各 90 条。两批为独立模型调用，不把随机差异视为过滤开关的纯因果效果。

| 模式 | 条件 | 完整证据 | 自动通过 | 必要证据误删建议/实际误删 | 关系失败 | 生成失败 | 评分失败 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| observe | direct | 18/30 | 15/30 | 0/0 | 0 | 1 | 0 |
| observe | readback | 30/30 | 27/30 | 0/0 | 0 | 0 | 0 |
| observe | readback_relation | 30/30 | 28/30 | 0/0 | 0 | 0 | 0 |
| apply | direct | 18/30 | 17/30 | 0/0 | 0 | 0 | 0 |
| apply | readback | 30/30 | 29/30 | 0/0 | 0 | 0 | 0 |
| apply | readback_relation | 30/30 | 27/30 | 0/0 | 0 | 0 | 0 |

邻片协议没有独立 goldReviewRequired 字段，不能把未记录的金标争议写作零。主要失败及独立复核候选见 metrics-and-failures.json；原始 filterEnablement 保持 NOT_AUTHORIZED_BY_DIAGNOSTIC。

## Java + LangGraph 验收阻塞

- Maven package 成功（跳过测试，与本轮 Python 工具测试分开）。新建独立业务库与 checkpoint 库，官方 saver 初始化完成，Worker/只读角色分离；未连接或重置旧业务库。
- 启动时 Flowable 先创建 45 张引擎表；随后 Flyway 在 baseline-on-migrate=false 下报 schema 非空且无历史表。迁移没有完成，未发布 policy 2 测试版本，B 各项均 NOT_RUN，真实 B 模型调用为 0。
- 未通过 baseline、repair、手工迁移或清表绕过。建议修复/明确首次部署顺序：平台 Flyway 初始化应在 Flowable 建表前完成，再用全新隔离库验收；若设计采用专用 schema，则单独设计迁移兼容性。
- 此机 PostgreSQL 为 17.5，最新本地手册推荐 18；上述错误直接由 schema/迁移顺序触发，不能据此声称 PostgreSQL 18 已验收。
- 普通三分支、真实压缩/历史回读、checkpoint 重启、总预算、撤权与停止均不得用组件评测替代。详见 budget-e2e-20261213/report.json 与原始启动日志。

## 下一步

1. 先修复并验收首次启动，再完成真实 B 矩阵。
2. 优先修复未解决问题的身份与合并契约：用稳定问题 ID 更新状态，保留来源与原句，不依赖自然语言字符串去重；新增超过配额时明确停止探索或转人工，不能静默丢弃。另按动作偏差、遗漏条件、引用问题复核，保持摘要非权威，结合原文回读及必需事实约束，而非仅继续增大输出额度。
3. 用独立样本检查关系过滤；本轮不足以授权生产过滤。

## 原始产物与复现

execution.json 保存命令、时间、退出码；environment.json 保存版本、预算与模型身份；metrics-and-failures.json 保存逐题失败与新旧配对变化。完整 answers/scored/report、冒烟、预检、日志、启动失败证据与外部编排脚本一并归档。
reproduction 脚本记录本机编排方式，不是可直接覆盖既有环境的一键安装器；包含防覆盖检查。模型和数据库配置仍在仓库与归档之外。SHA256SUMS.json 覆盖产物，archive.json 单独记录 ZIP 哈希。
