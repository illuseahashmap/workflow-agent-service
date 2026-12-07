# 评分输出与摘要预算修复验收

日期：2026-12-07。范围为评测脚本角色额度/总预算，以及 Java memory policy 2 摘要提示。没有调用真实模型，没有修改历史结果、向量缓存、Flyway 或旧 Run。

## 修复与审查

- 评分、摘要、关系建议可独立配置输出 cap 和外部配置；显式核验的推理控制白名单不允许覆盖 messages/max_tokens。不自动重试或猜模型能力。
- OUTPUT_LIMIT 保留 reasoning/正文/finish 原件计量，与输入 CONTEXT_LIMIT、TOTAL_LIMIT、ANSWER_RESERVE、CALL_LIMIT 区分。关系预算拒绝也保留 deniedCalls，不再从故障统计消失。
- 摘要提示与 UTF-16 校验、来源、未解决问题边界一致；Java v2 使用独立 JSON 指令，去除业务输出格式干扰；policy 1 不改。
- 生成总预算预扣、保留最后回答调用与额度；judge 独立后置，仍不向回答泄漏金标。失败不从分母移除。
- 人工差异审查覆盖：预算与实际发送 cap 一致、密钥脱敏、无重试、来源限制、Unicode 边界、原生兼容、manifest 身份、远端与本机结果边界。本轮为同会话审查，未声称独立双人评审。

## 本机验证

- Python unittest：共享预算/HTTP mock 6 项、A 配对压缩 13 项、邻片比较 15 项，共 34 项通过。涵盖全部额度被 reasoning 消耗、显式推理参数、超额 actual usage、摘要 emoji/空白边界、截断不继续回答、关系拒绝保留邻片与回答。
- Java 25/Maven：GraphWorkingMemoryTest、MemoryContextAssemblerTest、MemoryContextLimitTest、GraphMemoryTest、RunMemoryContentTest、ModelOutputBudgetTest，共 18 项通过，无跳过；agent-engine 及依赖编译通过。
- 仓库指定 Checkstyle execution `checkstyle:check@verify-java-conventions` 通过。首次误用通用 `checkstyle:check` 调用了插件默认 Sun 规则，报既有风格错误；已改用仓库规则验证，没有为默认规则批量改代码。
- 邻片 CLI 准备模式通过，manifest 写入独立角色额度和共享预算实现身份，未调用网络；A CLI 参数入口检查通过。
- 未执行全仓库/真实 Provider/完整部署 E2E；这些不计为通过。本次没有数据库或 Python Worker 协议变更，完整真实链路作为远端 B 门禁。

## 远端后续

执行[输出预算与完整链路手册](../operations/remote-budget-and-e2e-validation.md)，先核验端点 cap/推理选项再独立冒烟、全量配对及 B 验收。旧报告的 6 次 judge 截断与 127 次摘要截断是修复依据，不是新版本通过率。真实截断率、语义保真、费用和流程恢复必须等待新结果，不能宣称已恢复到某个准确率。
