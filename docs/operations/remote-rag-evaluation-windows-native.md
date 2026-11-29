# Windows 原生 RAG 四组评测环境

> 本页负责环境安装。正式四组运行、配置文件命名及回传以 [固定执行入口](remote-rag-evaluation.md) 为准；已有真实扩展缓存，不再要求提供 Ark Key。

本文补充 [远端评测说明](remote-rag-evaluation.md)，不替代其公平性、出站校验和结果回传约束。

2026-11-29 本机预检：pgvector 0.8.2 已在 PostgreSQL 17.5 随机库验证成功，临时库已删除；400 题结构校验、30 项 Python / 10 项 Node 工具测试、7 项 Embedding 适配器单元测试通过。真实 Embedding 模型身份/授权配置缺失，四组正式评测尚未开始。完整证据见 [预检产物](../quality/artifacts/rag400-v2-matrix-preflight-001/report.json)。

## 数据库边界

- 本机专用评测服务器为 `127.0.0.1:15433`，PostgreSQL 17.5；不连接业务端口 15432。
- 管理连接仅使用 `postgres` 管理库；测试创建带随机后缀的独立数据库，结束只删除本次创建的数据库。
- 数据库配置在仓库外，必须声明 `purpose=ISOLATED_EVALUATION_SERVER`。不重置已有数据库、用户或密码。
- 安装扩展文件不等于在已有数据库执行 `CREATE EXTENSION`；扩展验收也只在独立随机库内进行。

## pgvector 构建

本机采用 PostgreSQL 17.5 开发头文件和导入库，编译官方 pgvector v0.8.2（`cab9da72c04353f143bb06b42ab70a403daac64a`）。不将依赖 PostgreSQL 16 的 Windows 二进制包混装到 17。

1. 从微软签名的 Build Tools 安装器安装 Visual C++ x64 工具及 Windows SDK；无需 Docker 或虚拟机。
2. 从 EDB 官方 PostgreSQL 17.5 Windows 二进制包提取 `pgsql/include` 和 `pgsql/lib/postgres.lib` 到独立 SDK 目录，不覆盖运行服务器的二进制或数据目录。
3. 在 x64 编译环境设置 `PGROOT` 为 SDK 的 `pgsql` 目录，执行 `nmake /F Makefile.win`。
4. 仅将构建的 `vector.dll`、`vector.control` 与版本 SQL 文件安装到对应 PostgreSQL 17 的 `lib`、`share/extension`。若目标文件已存在，先检查来源及哈希，不盲目覆盖。
5. 在专用实例新建随机测试库，验证 `CREATE EXTENSION vector`、扩展版本和基本向量运算，关闭连接后删除该库，检查已有数据库列表不变。

本次微软安装器返回 3010（安装成功、建议重启），没有自动重启机器；随后 x64 编译退出 0、扩展加载及运算均成功。若后续系统维护安排重启，应先正常停止本地服务，不将该安装器状态计为评测失败或模型成绩。

官方来源：[pgvector](https://github.com/pgvector/pgvector/tree/v0.8.2)、[PostgreSQL 17.5 开发包](https://get.enterprisedb.com/postgresql/postgresql-17.5-3-windows-x64-binaries.zip)。包和生成 DLL 的本次 SHA-256 见预检产物；本地计算的哈希用于复现追踪，不冒充发布方签名。

## 真实模型预检

`GET /models` 不能单独证明 Embedding 可用或不可用。必须持有实际可用的 Embedding 模型/部署 ID，再以少量文本调用对应接口，检查向量数量、实际维度、有限数值以及项目生产适配器兼容性。

- `OPENAI_COMPATIBLE` 使用 OpenAI 兼容 Embedding 接口；生产适配器还会发送配置的 dimensions。
- `VOLCENGINE_ARK` 使用项目 Ark 多模态 Embedding 适配器；queryInstruction/corpusInstruction 按模型要求配置。
- 固定 modelVersion、dimension、模型身份和指令；不得使用聊天模型、随机/合成向量替代真实 Embedding。
- 生产 `ProviderEndpointValidator(false, false)` 保持开启；遇到网络问题修复网络，不改检查。
- 密钥只存仓库及结果目录之外的私有配置文件，不在命令行传递，不进入日志或归档。

当前授权网关的 `/embeddings` 路由返回了缺少有效 model 的 400。该证据仅证明路由响应，不能证明实际 Embedding 模型调用成功。尚需有效模型 ID、固定版本及对应授权；维度可在拿到模型后实测。已有聊天配置可复用于查询扩展，一条非题库问题的真实预检成功不等于完整扩展融合验收。

## 正式批次

所有必要配置及真实适配器验收齐全后，新建输出目录，一次运行四组，不拼接历史关键词成绩：

```powershell
uv run --project agent-runtime-langgraph python scripts/rag400/run-remote.py `
  --output ../rag400-v2-matrix-001 `
  --database-config ../config/evaluation-v2-database.json `
  --embedding-config ../config/embedding-provider.json `
  --expansion-config ../config/model-provider.json `
  --config ../config/model-provider.json `
  --modes keyword vector hybrid hybrid-expansion `
  --splits dev calibration --live `
  --answer-max-tokens 4096 --judge-max-tokens 4096 --workers 3
```

这是待执行命令，不是已完成的评测记录。未独立配置 judge 时，按入口约定复用回答模型，报告注明同模型评分的局限。固定最终 K=10、RRF k=60 和生产查询扩展策略，不根据题库调优。

缺少 Embedding 时四组批次保持 NOT_RUN，不再次付费运行关键词后冒充同批对照；历史关键词成绩独立保留。RRF 逐题新增成功/退步、查询扩展 FUSED 比例与回退原因均须等待本批实际结果，不能填零代替缺测。

## v3 向量缓存更新

当前入口默认 rag400-v3；新批次请明确 --dataset rag400-v3。文档和原问题的真实向量可从分支缓存复用，无需再为这部分提供 Key，见 [缓存与初始化说明](reusable-rag-embeddings.md)。上文 v2 的缺少模型记录保留为历史；完整第四组仍需辅助问题向量，不能把三组执行称为四组完成。
