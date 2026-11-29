# RAG400-v2 关键词真实基线与四组阻塞记录

源提交：`203ae03bcf61e7afcc1a5286da1cb2d5bac0d16b`。原版 run-remote.py 退出码：0。

**四组对照尚未完成。** 本批次只执行 keyword；vector、hybrid、hybrid-expansion 均未执行，不能记为通过，也不能计算 RRF 新增成功/失败或扩展融合/回退数量。

阻塞项：专用 PostgreSQL 17.5 尚未安装匹配版本 pgvector；仓库外没有真实 Embedding 配置，现有授权网关模型列表仅包含四个聊天模型。没有以聊天模型或合成向量替代 Embedding，没有关闭检查或修改评测脚本。

根据用户允许先做关键词基线的要求，使用新建独立 PostgreSQL 实例 127.0.0.1:15433 的随机测试数据库，不连接此前 15432 的业务实例。临时库由原版测试夹具创建和清理。不启动 Docker/虚拟机。

| 集合 | 题数 | 完整证据 Top10 | 严格自动通过 | 语义通过但动作不符 | 预算失败：回答/评分 | 金标待复核 |
| --- | ---: | ---: | ---: | ---: | --- | ---: |
| dev | 200 | 152/200 | 153/200 | 0 | 1/8 | 6 |
| calibration | 80 | 58/80 | 64/80 | 0 | 0/2 | 1 |

回答与裁判均为 deepseek/deepseek-v4-flash，预算各 4096、3 并发、无自动重试；最终 K=10。全部失败保留在分母。金标争议是自动标记，尚未独立人工复核。

使用 rag400-v2，不与旧 v1 成绩计算提升率。保留集只按操作说明参加结构校验，没有检索、回答或评分，不恢复上一批已停止任务。

## 执行命令

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-remote.py --output ../rag400-v2-keyword-001 --modes keyword --splits dev calibration --database-config ../config/evaluation-v2-database.json --live --config ../config/model-provider.json --answer-max-tokens 4096 --judge-max-tokens 4096 --workers 3
```

环境：Corretto JDK 25.0.5.1、Node 24.14.0、Python 3.12.14、uv 0.12.6、PostgreSQL 17.5。题库校验 400 题/200 组/30 文档通过；Node 10 项、Python 30 项通过。未运行完整后端回归。

完整结果见原版 comparison.json、各组 keyword/retrieval 与 keyword/model；执行范围和未执行项见 execution-report.json。checksums.json 覆盖结果文件原始字节。配置、密钥和本机构建日志不打包。

补齐 pgvector 与真实 Embedding 模型、固定模型版本及维度后，应以同一源码/题库/模型/预算新建完整四组批次。不要把本次关键词与不同参数或版本的其他批次拼成公平对照；在完成前，RRF 成败差异及查询扩展效果没有结论。
