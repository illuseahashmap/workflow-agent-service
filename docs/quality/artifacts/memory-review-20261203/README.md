# 邻片检索与上下文压缩真实模型评测

源提交：`43f415c952561ff821e899036dd6371336a6b875`。所有正式入口退出码 0；这表示执行完成，不表示全部用例通过。

## 四组检索：邻片开关

| 邻片 | 题库 | 检索 | 原始 Top10 完整证据 | 全量交付完整证据 | 严格自动通过 | 回答/评分预算失败 | 金标争议 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| off | dev | keyword | 177/200 | 177/200 | 180/200 | 0/1 | 2 |
| off | dev | vector | 155/200 | 155/200 | 189/200 | 0/1 | 2 |
| off | dev | hybrid | 185/200 | 185/200 | 188/200 | 0/0 | 0 |
| off | dev | hybrid-expansion | 185/200 | 185/200 | 186/200 | 0/0 | 2 |
| off | calibration | keyword | 72/80 | 72/80 | 71/80 | 0/0 | 0 |
| off | calibration | vector | 56/80 | 56/80 | 71/80 | 0/1 | 1 |
| off | calibration | hybrid | 73/80 | 73/80 | 69/80 | 0/0 | 0 |
| off | calibration | hybrid-expansion | 74/80 | 74/80 | 73/80 | 0/0 | 0 |
| on | dev | keyword | 177/200 | 191/200 | 192/200 | 0/0 | 1 |
| on | dev | vector | 155/200 | 197/200 | 191/200 | 0/1 | 0 |
| on | dev | hybrid | 185/200 | 197/200 | 190/200 | 0/0 | 1 |
| on | dev | hybrid-expansion | 185/200 | 198/200 | 192/200 | 0/0 | 1 |
| on | calibration | keyword | 72/80 | 77/80 | 76/80 | 0/0 | 0 |
| on | calibration | vector | 56/80 | 78/80 | 71/80 | 0/0 | 0 |
| on | calibration | hybrid | 73/80 | 80/80 | 73/80 | 0/1 | 0 |
| on | calibration | hybrid-expansion | 74/80 | 80/80 | 74/80 | 1/1 | 0 |

## 配对变化

逐题新增成功、退步、证据变化和回答变化见 `paired-case-comparison.json`。邻片展开不改变原始种子排名，展开列表不是新的原始 Top10。

| 对照 | 回答新增成功/退步 | 完整交付证据新增成功/退步 |
| --- | --- | --- |
| off/dev/rrf-vs-keyword | 14/6 | 8/0 |
| off/calibration/rrf-vs-keyword | 5/7 | 2/1 |
| on/dev/rrf-vs-keyword | 7/9 | 6/0 |
| on/calibration/rrf-vs-keyword | 4/7 | 3/0 |
| dev/keyword/neighbors-on-vs-off | 15/3 | 14/0 |
| dev/vector/neighbors-on-vs-off | 7/5 | 42/0 |
| dev/hybrid/neighbors-on-vs-off | 9/7 | 12/0 |
| dev/hybrid-expansion/neighbors-on-vs-off | 11/5 | 13/0 |
| calibration/keyword/neighbors-on-vs-off | 8/3 | 6/1 |
| calibration/vector/neighbors-on-vs-off | 6/6 | 22/0 |
| calibration/hybrid/neighbors-on-vs-off | 8/4 | 7/0 |
| calibration/hybrid-expansion/neighbors-on-vs-off | 5/4 | 6/0 |

### 代表案例（邻片开启，DEV）

- `R400-ADM-d6f9b06511-2`：询问空调维修“已接单”含义。关键词缺完整证据并拒答；RRF 补齐证据，回答“服务商接单不等于修复完成”，自动通过。属于检索与回答共同改善。
- `R400-FIN-ad41c00235-1`：外币报销的币种、金额和换算依据。两组证据均完整，关键词通过，RRF 被裁判判定增加了“已确认”的条件而失败。属于回答/裁判层差异，不是漏召回；这一判罚值得人工复核，本报告未改分。
- 自动裁判的金标争议数量不包含上述分析新增的人工复核建议。不能用完整证据覆盖率直接推断最终回答正确率。

## A-primary 压缩诊断

固定 60 题，每题 3 次重复，三种条件；重复调用不视为新增独立样本。LONG_CONTEXT 记录 0。

| 条件 | 自动通过 |
| --- | --- |
| repeated | 56/180 |
| single | 94/180 |
| uncompressed | 166/180 |

聚类配对区间、各条件的摘要/回答/评分 Token 和耗时见 `compression-report.json`。失败保留在主样本分母；金标在全部摘要与回答完成后才用于评分。

## B：真实业务恢复验收

BLOCKED / NOT_RUN：现有演示部署未升级并验收为本次源提交；缺少该提交的 policy 2 已发布版本、受信预算 manifest、独立检查点历史服务和场景 Trace。没有用 A 的成绩替代 Java + LangGraph 的历史回读、分页、重启恢复、撤权和硬停止验收。旧演示库与版本未改动。

## 执行与回传

同一模型 deepseek/deepseek-v4-flash 回答和评分。RAG 回答 4096、评分 8192，3 workers；A 的摘要/回答/评分均为 4096。模型网关上报输入上限 1,000,000、输出上限 393,216，本次 A 使用保守合计上下文预算 1,000,000。

使用真实冻结 Embedding 缓存，未生成新向量；查询扩展复用冻结输入，不新增扩展模型调用。未执行保留集，未改金标和参数，未重试失败题。

这是 scoring-review-v1 新评分协议基线，不与旧 v1/v2 成绩直接计算提升率。同模型自动裁判并非独立人工盲测；生产授权与最终 Flowable 去向未由本轮 A/RAG 证明。

精确命令和时间见 `execution.json`；环境见 `environment.json`。原始目录完整压缩回传，`archives.json` 为压缩包 SHA-256，逐文件哈希见对应 payload-hashes。配置、凭据和 DSN 不在回传包。
