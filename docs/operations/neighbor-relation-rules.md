# 邻片关系观察：生产规则与验证边界

日期：2026-12-04。此入口实现保守、本地、零模型的关系线索观察，不是大模型语义分类器。模型语义判断只能在远端诊断实验中评估，不能把实验成绩写成生产规则的效果。

## 实际入口与预算

开启既有邻片检索后，`KnowledgeIngestionConfiguration` 将 `KnowledgeNeighborRelation.Policy` 注入邻片适配器。每次检索建立独立 Session，在候选组裁剪前对命中正文和邻片作关系观察；输入包括原始用户问题、命中正文、邻片原文及来源版本，金标不参与。候选快照中的关系记录保留分类、保留决定、来源、正文摘要、匹配线索、规则版本及实际耗时。

默认配置：

```dotenv
WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED=true
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_MODE=OBSERVE
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_VALIDATED_VERSION=
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_MAX_CALLS=64
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_MAX_INPUT_CHARACTERS=32768
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_MAX_MILLIS=100
```

独立局部预算按一次检索内所有组共享：最多64次规则判断，每次问题、命中与邻片合计32768个UTF-16单元，累计规则计算100毫秒。耗尽后返回 UNKNOWN 并保留，不循环重判。整个过程仍位于已接纳的检索工具操作内，受原 Run 工具调用次数、执行截止及后续读取配额约束；不调用 Provider，不额外消耗模型次数或 Token，关系记录显式记录零模型成本。现有 Run 的硬停止/截止不能被局部回退绕过。

## 分类和保留规则

分类为 `PREREQUISITE`、`EXCEPTION`、`NEGATION`、`SCOPE_CHANGE`、`TIME_VERSION_CHANGE`、`CONFLICT`、`EXPLANATION`、`CLEARLY_UNRELATED`、`UNKNOWN`。分类仅表示命中可解释的文本/版本线索，不宣称理解了全部条件和语义关系。

- 条件、阈值、例外、否定、范围、时间版本、冲突及解释全部保留，词面相似度低不构成删除理由。
- 来源或版本变化先于其他规则强制保留。命中正文自身永不由关系规则删除。
- 未匹配线索的普通文本返回 UNKNOWN，包括“看起来像无关背景”的文本；不能因为没有命中规则便推断无关。
- 指令注入线索仅记为不可信正文并保留，不执行正文中的指令。
- 输入缺失、输入超限或局部时间/次数耗尽时 UNKNOWN 保留。此版本没有模型输出解析路径，因此不存在“模型格式修复重试”；后续接模型必须另加严格输出校验和显式受治理的模型操作，不能在适配器内隐藏调用。

默认 OBSERVE 完全不根据分类删正文。严格 FILTER 仅允许**整个邻片是空白或纯页码**的有限规则，并且问题和命中正文没有涉及页数、空白、版式或页码引用；例如“文档共几页”不能删除 `Page 2 of 8`。其他场景一律保留。原文仍在受控快照中，分类不改变权限或原文内容。

启用 FILTER 必须同时设置：

```dotenv
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_MODE=FILTER
WORKFLOW_KNOWLEDGE_RETRIEVAL_RELATION_VALIDATED_VERSION=neighbor-relation-rules-v1
```

缺少或填错版本时配置失败，不默认为过滤。此开关不授权一般语义删文；即使远端模型判断某段“无关”，生产规则仍不会因此删除。启用前必须复核本业务的回归结果；任何必要信息误删阻断启用。生产默认继续 OBSERVE。

## 验收与对照

`KnowledgeNeighborRelationTest` 包含低词面相关但关键的例外、必要阈值、同义否定、主体/版本变化、冲突、页码问题、注入文本、局部预算和 Run 硬截止。运行不接触真实 Provider：

```sh
./mvnw -pl knowledge-engine -am test -Dtest=KnowledgeNeighborRelationTest -Dsurefire.failIfNoSpecifiedTests=false
```

远端的三组对照必须区分生产规则观察/过滤与实验模型关系判断，并分别报告必要信息误删、无关信息保留、UNKNOWN/失败、Token与延迟。相同语料/切片/候选排名/总预算，原文快照与长组回读机制不因关系观察而关闭。具体批次入口见[统一远端验收说明](remote-memory-evaluation.md)。

### Persistent observation and filtering gate

Every inline retrieval produces a bounded NEIGHBOR_RELATION_V1 summary: classification counts, actual omissions, keep overrides, local elapsed time, and zero model/token costs. No original text is included. V88 persists it as knowledge_retrieval_trace.relation_audit, including when required coverage fails. Snapshots additionally retain individual decisions.

FILTER requires a trusted Run and an available snapshot store; otherwise original evidence is kept. Any actual omission persists the complete original candidate groups and returns continuation, even without budget overflow. Save failure fails the tool rather than returning filtered evidence. Filtered groups are marked not fully delivered; relation classification does not prove business coverage.
