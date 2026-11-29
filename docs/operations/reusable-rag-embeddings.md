# RAG400-v3 向量生成与远端复用

更新：2026-11-29。向量缓存仅包含项目公开的合成语料及评测问题，不含业务库、账号、密钥或数据库自增 ID。v1/v2 题库与历史成绩保持不变。

## 分支内的真实向量

缓存目录：`docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215/`。

- `embedding-cache.json.gz`：真实 2048 维 Float32 向量，模型 `doubao-embedding-vision-251215`。
- `embedding-cache.manifest.json`：模型与指令身份、文档/问题数量、API 实报 Token 用量和缓存原字节 SHA-256。
- `embedding-texts.json.gz`：生产原生 Markdown 摄取器实际提交给 EmbeddingModelPort 的文本，按文档/查询前缀及 UTF-8 SHA-256 去重，不是自行另切的文档。生成时不读取金标。
- `provenance.json`：原文、问题导出与知识快照的哈希，以及文本导出的源提交。

文档和查询使用不同的检索指令，精确配置见 `scripts/rag400/ark-embedding-profile.json`，与生产 Ark 适配器默认值一致。相同文本在 `d:` 与 `q:` 下独立缓存，不能交换使用。目录名称不代替身份校验；换模型、维度或任一指令必须使用新缓存，不能混合旧向量。

## 无 Embedding Key 运行三组对照

先按 [远端评测说明](remote-rag-evaluation.md) 安装依赖和配置专用 PostgreSQL + pgvector。用同一新批次重建随机索引并执行关键词、向量、RRF 三组：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/run-remote.py --dataset rag400-v3 --output ../rag400-v3-cached-threeway-001 --embedding-cache docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215/embedding-cache.json.gz --modes keyword vector hybrid --database-config ../config/evaluation-database.json
```

未给 `--embedding-config` 时为严格离线向量模式：不创建模型客户端、不读取继承的 Embedding 配置、不发向量请求；缺任何文本就失败，不降级成关键词、不生成假向量。`project-run.json` 中 `embedding.cacheOnly=true`、`newlyEmbeddedTexts=0` 可核对零补算。

入口核验压缩包哈希，解压到本批输出目录，通过生产摄取器和索引适配器写入本次随机测试库，结束清理测试库。缓存文件独立保留。无需手工 SQL INSERT，也不导入旧数据库中的 chunk/index ID。保留默认 DEV + CALIBRATION 280 题；缓存虽覆盖全部 400 题，不代表恢复已停止的保留集回答/评分。

要进一步做真实回答和评分，在同一批次命令增加 `--live --config ../config/answer.json`，可另给 `--judge-config`；这些聊天调用仍有费用，向量缓存不能抵扣回答与评分费用。

## 查询扩展第四组的边界

已生成的远端辅助输入见 [本次真实准备目录](../quality/artifacts/rag400-v3-cached-threeway-001/prepared-expansion)：DEV 200 成功，CALIBRATION 79 成功、1 失败，无保留集。请为两组成功记录补算与现有缓存完全同身份的真实向量，不重试失败来抬分。补算完成后，在仓库/结果目录外保留此输入目录，通过 `--expansion-inputs` 指向它，新建完整四组批次；不要重新生成不同辅助查询。检索尚未执行，因此这里没有 FUSED 比例或回退原因。生成工具的 `--extra-queries` 一次接收一份文件，处理第二组时须沿用前一轮已补好的 seed cache，并保留两轮来源记录。

当前包包含全部原始问题向量，不包含尚未由真实扩展模型生成的辅助问题。辅助问题是新的文本，不能声称已缓存。

完整四组可同时给 `--embedding-cache`、`--embedding-config ../config/ark-embedding.json`、`--expansion-config ../config/answer.json`，保留四组默认 modes。`ark-embedding.json` 复制公共 profile 并仅追加 `apiKey`，放在仓库及输出目录之外。模型公共身份必须与缓存完全一致；文档和原问题复用，只为缺失辅助问题补算，并逐条持久保存成功向量。辅助查询仍由聊天模型生成，其费用另计。

远端没有 Ark Key 时可以先准备扩展问题，将 `SPLIT/expansion/queries.jsonl` 交给持有凭据的环境补算，生成新缓存包后再新建完整对照批次。新批次用 `--expansion-inputs ../原批次目录` 复用原来的扩展 manifest 和问题，配同一 `--expansion-config`；入口验证问题/模型/提示词身份，已生成项不再调用扩展模型，避免重新随机生成不同辅助问题造成缓存不命中。不要把合成辅助主题当真实查询扩展，不将不同题库或模型参数的历史结果拼接成四组对照。

## 独立解压与追加向量

验证并解压缓存（输出必须是新文件，不调用模型）：

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/embedding_cache.py --cache docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215/embedding-cache.json.gz --output ../embedding-cache.json
```

需要重新生成时，设置当前进程环境变量 `ARK_API_KEY`，不要把 Key 放进命令行参数、Git 或公共 profile。生成器默认 150 万 Token 预算上限，使用返回的 usage 记账，每条响应落盘；中断后相同输出目录恢复时跳过已成功的文本。不自动重试，进程在请求已发出但响应未落盘时被强杀，仍可能产生无法从本地日志确认的费用，账单以供应方为准。

```sh
uv run --project agent-runtime-langgraph python scripts/rag400/build-embedding-cache.py --texts docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215/embedding-texts.json.gz --profile scripts/rag400/ark-embedding-profile.json --seed-cache docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215/embedding-cache.json.gz --extra-queries ../batch/dev/expansion/queries.jsonl --output ../extended-ark-cache
```

只生成差量；未改原文或问题不重复收费。生成输出含逐请求日志，应先检查内容再发布三个缓存产物和来源记录，不发布配置或环境变量。改变语料/切块时先用 `run-remote.py --fixture-models --modes vector --export-embedding-texts` 导出新文本清单；合成向量仅用于导出接线，不得混入真实缓存。

缓存是检索输入材料，不是正确率证明；真实向量接入是否提高回答效果，仍需同题、同配置的对照评测。
