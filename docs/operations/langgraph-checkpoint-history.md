# LangGraph 检查点历史

详情页的“检查点历史”直接读取官方 PostgresSaver 的持久历史，按检查点 ID 从新到旧分页；当前图只有根命名空间，覆盖初始化、各节点及跨 Worker 重启的全部已保留检查点。每页 20 条，可继续加载到最早一条，不用 Java 最近交接摘要代替历史。已被数据库清理的记录不能凭空恢复。

每条展示图步数、保存时间、图状态、父检查点、后续节点和状态快照。快照展示当前意图、工具队列、调用计数和回执引用；输入文档及模型正文仍在对应执行步骤中查看。绑定、执行凭据和任意内部元数据不返回浏览器；状态正文上限 32,768 字符，截断会明确提示。官方当前格式未写入节点名称时显示“未记录”，不推测执行事实。页面保留单独的最近平台交接摘要。

## 部署

1. 先按 Worker 指南初始化独立检查点数据库（`PostgresSaver.setup()`）。已有库不重建。
2. 使用检查点数据库 owner 执行 [只读角色脚本](../../scripts/langgraph-checkpoint-reader.sql)，通过部署秘密设置 psql 的 `reader_role` / `reader_password`。已有角色不会重置密码。只授予 checkpoints、checkpoint_blobs、checkpoint_writes 的 SELECT 权限，不授予写权限。
3. Python Worker 配置 `GRAPH_HISTORY_PORT=8091`、`GRAPH_HISTORY_HOST=127.0.0.1`、`GRAPH_HISTORY_DSN`（只读账号连接）、`GRAPH_HISTORY_TOKEN`（至少 32 字符的独立随机秘密），然后启动 Worker。未配置端口时保留原有执行方式。
4. Java 配置 `WORKFLOW_GRAPH_HISTORY_URL=http://127.0.0.1:8091` 和同值的 `WORKFLOW_GRAPH_HISTORY_TOKEN`，重新启动。非本机地址必须使用 HTTPS；Python HTTP 服务需位于私有网络的 TLS 反向代理之后，不公开到浏览器。

Java 不获得检查点数据库凭据；Python 不获得用户登录 Cookie。平台首先执行 `agent:run:read`/平台管理员权限和当前租户 Run 所属校验，再将可信租户和 Run ID 发送内部服务；调用方不能指定 thread ID。Python 用与执行器相同的租户/Run 指纹推导 thread ID，官方 Saver 只读解码，不获取执行锁、不恢复图、不调用模型。

历史读服务与当前 Worker 同进程，Worker 停机时历史显示暂不可用；已加载内容保留，可重试。未配置、不可用、无检查点分别显示，不把连接失败当成空历史。读取有连接/SQL/HTTP 超时，不影响其他运行详情页签。

## API 与验收

`GET /agent-runs/{runId}/graph-checkpoints?limit=20&before=<checkpointId>`，limit 范围 1–50，before 省略时读取最新一页。返回 `availability`、`items`、`nextCursor`、`order`；`nextCursor=null` 才表示本次遍历已到最早记录。刷新重新读取最新一页，加载旧页不重复记录。

在 `agent-runtime-langgraph` 目录执行 `python -m pytest tests/test_history.py tests/test_graph.py tests/test_postgres.py -q`，设置 `WORKFLOW_LANGGRAPH_TEST_DATABASE_URL` 为独立测试库，严禁指向业务检查点库。Java 执行 `./mvnw -pl workflow-boot -am -Dtest=GraphCheckpointHistoryControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`。前端执行类型检查、单元测试和构建；浏览器检查历史分页、展开和切换 Run。
