# RAG400-v3 真实向量缓存三组对照

源提交：`e9cd01017dc5427b75debf3e584a069e3ff027b7`；原版入口退出码：**0**。

本批为 DEV 200 + CALIBRATION 80，同题、同权限、K=10、同回答/评分模型，预算各 4096 Token，失败保留分母，无自动重试。保留集未执行。

## 成绩

| 分组 | 模式 | 完整证据覆盖 | 严格自动通过 | 回答/评分预算失败 | 金标争议 |
| --- | --- | --- | --- | --- | --- |
| dev | keyword | 177/200 (88.5%) | 179/200 (89.5%) | 0/6 | 2 |
| dev | vector | 155/200 (77.5%) | 181/200 (90.5%) | 0/3 | 3 |
| dev | hybrid | 185/200 (92.5%) | 184/200 (92.0%) | 0/5 | 0 |
| calibration | keyword | 72/80 (90.0%) | 71/80 (88.8%) | 0/3 | 3 |
| calibration | vector | 56/80 (70.0%) | 60/80 (75.0%) | 0/4 | 4 |
| calibration | hybrid | 73/80 (91.2%) | 65/80 (81.2%) | 0/5 | 1 |

## RRF 相对关键词逐题变化

覆盖变化与回答变化分别统计；覆盖不变不代表证据顺序和内容完全相同，也不能把一次模型随机差异直接归因于检索。

- dev：检索新增覆盖 8、退步 0；回答新增通过 15、退步 10。
- dev 检索改善：`R400-ADM-d6f9b06511-2`，空调维修那边显示已接单，这个状态具体说明什么？（覆盖 False → True；回答通过 False → True）。
- dev 检索改善：`R400-ADM-7bd79e543f-1`，明天包车接客户，报价单上只有起步价100元。帮我算一下这趟总共要多少钱。（覆盖 False → True；回答通过 True → True）。
- dev 回答改善：`R400-ADM-d6f9b06511-2`，空调维修那边显示已接单，这个状态具体说明什么？（覆盖 False → True；回答通过 False → True）。
- dev 回答改善：`R400-ADM-c28596e5a9-1`，我们组下周换办公位置，搬之前要核对什么，搬完后的系统权限又该怎么确认？（覆盖 True → True；回答通过 False → True）。
- dev 回答退步：`R400-ADM-7d2cc9f2e2-2`，出差名单已经登记了，保险这边还要核对哪些信息，才能确认不是只登记了行程？（覆盖 True → True；回答通过 True → False）。
- dev 回答退步：`R400-FIN-c3cdb80fed-1`，同事说一笔业务费用是家人代付的，报销需要哪些证明，付款人不一致该怎么判断？（覆盖 False → False；回答通过 True → False）。

- calibration：检索新增覆盖 2、退步 1；回答新增通过 4、退步 10。
- calibration 检索改善：`R400-ADM-2e922bf74f-1`，前台替我收了一台贵重仪器，我去取件时还需要做什么检查？前台签收记录说明了哪些情况？（覆盖 False → True；回答通过 False → True）。
- calibration 检索改善：`R400-FIN-a8a41cd490-2`，付款差额核对的记录要求是什么，什么情况下不能直接记成优惠收入？（覆盖 False → True；回答通过 False → True）。
- calibration 检索退步：`R400-SEC-de48d3f2a8-2`，核实外部协作者的访问资格，应该查哪份登记，重点确认哪些范围和时间信息？（覆盖 True → False；回答通过 True → False）。
- calibration 回答改善：`R400-ADM-2e922bf74f-1`，前台替我收了一台贵重仪器，我去取件时还需要做什么检查？前台签收记录说明了哪些情况？（覆盖 False → True；回答通过 False → True）。
- calibration 回答改善：`R400-SUP-46412f42bb-1`，这单要升级给二线，转交材料里要包含什么？客户沟通由谁继续跟进？（覆盖 True → True；回答通过 False → True）。
- calibration 回答退步：`R400-SUP-66eef8a662-1`，供应商保修范围和客户买的服务包有什么区别？给客户确认免费服务时该依据哪边？（覆盖 True → True；回答通过 True → False）。
- calibration 回答退步：`R400-FIN-4f31be27a1-2`，审核跨项目共用票据，重点核对哪些金额和关联信息，避免重复报全额？（覆盖 True → True；回答通过 True → False）。

全部 280 题的配对状态、原回答与裁判结果见 `paired-keyword-hybrid.json`。

## 第四组与扩展交接

hybrid-expansion **NOT_RUN**：缓存只含文档/原问题，缺少真实辅助查询向量且本机没有 Ark 凭据。FUSED 比例和回退原因均为不可计算，不填零。
已通过仓库原版 expansion-inputs.py 生成查询，未读取金标或检索正文，放在 `prepared-expansion`，供有凭据的环境按 reusable-rag-embeddings.md 补算。
- dev：200 条，状态 {'SUCCESS': 200}，实际调用 200，Token 66426，调用耗时合计 327.952 秒。
- calibration：80 条，状态 {'SUCCESS': 79, 'ERROR': 1}，实际调用 80，Token 26576，调用耗时合计 143.375 秒。

补算时保持缓存公共身份完全一致，覆盖 DEV/CALIBRATION 两份 queries.jsonl；之后以 `--expansion-inputs` 复用本次扩展输入，新建完整四组批次，不拼接旧成绩。

## 验证与边界

- 真实缓存哈希已校验，所有检索组 cacheOnly=true、newlyEmbeddedTexts=0、fixtureOnly=false。
- 模型为 deepseek/deepseek-v4-flash，Embedding 为 doubao-embedding-vision-251215、2048 维，指令冻结在缓存 identity 中。
- 本次没有调整关键词、RRF 参数、金标或生产出站检查。40 项 Python 与 10 项 Node 工具测试通过。
- 模型产物保留了脚本遗留的 keyword-only 描述；实际策略以 run.json 和各 project-run.json 为准，原始文件未改写。
- 同模型自动评分、自编合成题库、组件级检索，不是独立人工准确率、真实业务正确率或完整流程端到端验收。
- 全命令、环境、预算失败与扩展用量见 execution-report.json；原字节 SHA-256 见 checksums.json。
