# 版本运行引擎与未知调用核销

V82 将运行引擎配置绑定到 Agent 草稿版本，V83 增加未知外部调用的人工证据审计。它们与 V80 容量配置、V81 持久工具失败收尾组成同一升级序列。旧版本没有配置记录时固定使用 NATIVE；不会因为宿主启用了图运行而自动迁移。

## 发布与提交

在版本管理中打开“运行引擎”。LANGGRAPH 仅支持 PLATFORM_AGENT，必须填写当前宿主已部署 artifact 的 SHA-256，并设置每个 Run 的模型、工具调用预算。宿主未启用或指纹不匹配时拒绝配置或提交。发布后不可修改；新草稿继承上一版本的引擎配置。切换到 MODEL_ONLY 前先将草稿引擎设回 NATIVE。

对应 API 是 `GET/PUT /agents/versions/{versionId}/runtime`，沿用 `agent:manage` 权限及写操作 CSRF 校验。API 的字段、范围见 [OpenAPI](../api/openapi.yaml)。发布冻结、克隆继承和执行模式约束也由数据库实施，不能通过直接更新绕过。

手动提交和 Flowable 派发均通过版本路由。Run、图预算、资源绑定和 dispatch 在同一事务中预约；外层事务失败会全部回滚。全局容量锁在插入 Run 前取得。内部图记账仅在已授权的租户事务内临时使用 worker 数据范围，并在返回前恢复，非超级用户验收覆盖此边界。

暂停立即撤销当前 capability；恢复沿用同一 Run、业务 Attempt 和截止时间，下一次 claim 增加执行代次。取消写入不可逆停止记录，由图完成轮询持久提交 CANCELLED 和完成事件。完成轮询必须运行；不能将“取消请求已接受”解释为外部调用已终止。历史终态图 Run 不支持原地重试扩展预算，应明确提交新 Run。

## 未知外部调用

只有可核实的未发送或已返回事实允许自动释放许可。超时、租约过期、进程退出和取消业务 Run 都不能证明外部调用已终止；未知状态继续占用隔离容量。

### 旧版双人核销

以下接口适用于未绑定的旧许可。已经在 V94 绑定请求的记录请使用[签名核销](#v94-签名核销)。

1. `GET /agent-runtime/call-reconciliations` 查看隔离调用及提案，按最早调用返回最多 200 行。
2. 在 Provider/MCP 对端核对实际请求与终态，保存受控的证据原件及 SHA-256。记录必须能对应页面中的 tenant、Run、operation、request digest 和 generation。
3. `POST /agent-runtime/call-reconciliations` 提交 `token`、`externalRequestId`、`outcome`（COMPLETED/CANCELLED/NOT_ACCEPTED）、HTTPS `evidenceUri` 和 `evidenceSha256`。此步骤只保存不可变提案，不释放容量。
4. 另一位平台管理员独立检查证据，再向 `POST /agent-runtime/call-reconciliations/{id}/approve` 提交相同摘要。禁止提案人自批；身份或状态变化会拒绝操作。审批审计与指定许可释放原子提交，重复审批返回 false。

这是**双人人工核验记录**，不是平台自动验证了外部回执。服务不会访问证据 URL，也不会仅凭 URL 或摘要判定远端状态。没有可独立验证的终态证据时保留隔离。核销不修改 Run 结果，不恢复工具执行，不重新派发流程。旧内部可信 recovery 端口保持兼容，不对浏览器或 worker capability 暴露任意字符串释放接口。

## V94 签名核销

适用范围为启用发送绑定的 LangGraph v2 主模型、子 Agent 模型和独立证据核验模型的 HTTP 请求。默认关闭。没有网关签发能力时继续使用原有部署配置。设计与两轮审查见[可信对账](../architecture/trusted-call-reconciliation.md)。

### 上线和回退

1. 先升级数据库到 V94，按既有流程给运行角色授予新表访问权限。应用账号应为普通角色，禁止直接向浏览器开放数据库。V71 用量写入限制到系统 Worker，同租户读权限保留。先部署带 V94 的全部 Java 实例和前端，核对实例版本一致，再统一启用。旧版工具、未绑定请求和原有 V83 提案保留。
2. 在受控出站网关配置可信的上游账号映射和独立 Ed25519 签发密钥。网关须在可信通道确认是本平台向该账号发出的请求，按实际收到的 `X-Client-Request-Id`、请求正文原始字节摘要和上游终态签发，禁止从上传者提供的字段直接签发。私钥、真实回执与模型 Key 不进入仓库、前端或普通日志。
3. 给每个 Java 实例设置相同的 `WORKFLOW_GRAPH_RECEIPT_AUDIENCE` 和 `WORKFLOW_GRAPH_RECEIPT_KEYS`。前者为本环境专用名称，不能跨生产、预发布和测试复用。后者为 JSON 数组，最多 64 项，按账户实际的 `resourceKey` 和 `providerId` 配置，公钥使用 X.509 SubjectPublicKeyInfo DER 标准 Base64。以下是格式示例，替换占位内容后再使用。

```json
[{"keyId":"edge-1","resourceKey":"account:physical","providerId":1,"publicKey":"<DER-BASE64>","validFromMs":1798761600000,"validUntilMs":1830297600000}]
```

4. 两个变量都为空才是关闭。只配一项、重复 keyId 或配置格式错误会拒绝启动。启用后该部署所有适用的模型外呼都会登记。上线前必须核对每个实际账号和 Provider 都能签发及验证，未配置匹配公钥的请求仍可能发送但无法用该公钥核销。多实例要统一配置和校时。密钥轮换使用新 keyId，保留未结算记录的有效旧公钥至完成复核。吊销时移除对应公钥并重启全部实例。
5. 停用时先停止接收新流量，清点未核销记录，再统一清空两项并重启。保留 V94 数据和触发器。停用后已经绑定的记录继续受保护，导入需要恢复相同受众和有效公钥。禁止降级到 V83 强制解锁。启用期间适配器不在同一许可内做第二次 HTTP 发送，包括 SDK 自动重试和兼容回退。

### 网关文件协议 v1

文件为 UTF-8 JSON，最多 8192 字节，仅有 `payload` 和 `signature` 两个字符串，均使用带规范填充的标准 Base64。`payload` 解码为下列 UTF-8 JSON 对象的原始字节，不能重新排版或规范化后再验签。

```json
{
  "keyId": "edge-1",
  "evidenceId": "terminal-1842",
  "audience": "isolated-uat",
  "clientRequestId": "13e85f0a-8abf-414b-8a59-563fc501047e",
  "resourceKey": "account:physical",
  "providerId": 1,
  "bodySha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
  "observedAtMs": 1798848000000,
  "outcome": "COMPLETED",
  "inputTokens": 12,
  "outputTokens": 7
}
```

签名消息是 ASCII 文本 `workflow-agent/model-call/v1`、一个 LF 字节 `0x0A` 和解码后的原始载荷字节的顺序拼接。签名算法为 Ed25519。`signature` 是原始签名字节的 Base64。部署中只安装公钥。测试内的 `TestCallIssuer` 为一次性独立签发示例。

- 不允许额外字段、重复字段、尾随第二段 JSON 或数字字符串。`keyId`、`evidenceId`、`audience` 允许 1 至 128 个英文字母、数字或 `._:-`。同一 keyId 下证据编号唯一，争议中使用过的编号也禁止转给另一笔许可。
- 请求号为规范小写 UUID，正文摘要为原请求体字节 SHA-256 的 64 位小写十六进制。`resourceKey` 与发送时冻结的账户一致。`providerId` 为正整数。签发方必须确认终态，只允许 `COMPLETED`、`REJECTED`、`CANCELLED`。未找到、已申请取消、推测未计费均不合格。
- `observedAtMs` 为 UTC 毫秒整数，不能早于本地登记或密钥生效，不能晚于平台当前时间，导入时公钥仍须有效。输入输出 Token 同时给出 0 到 2147483647 的整数，或同时显式写 `null`。缺失用量不得填零。

### 操作与验收

平台管理员登录后打开「租户管理 → 外呼对账」，可用主任务或子任务 ID 过滤。查看请求关联号、原始正文摘要、资源和尝试编号。等待主子任务都结束后，在「待导入回执」里选择网关原始文件，执行「验签并核销」。无需上传提示词、响应正文、地址或模型凭据。

| 接口（应用前缀按环境添加） | 约束和结果 |
| --- | --- |
| `GET /agent-runtime/call-reconciliations/page?tenantCode=alpha&pageNum=1&pageSize=20` | 必填租户，可选 `runId` 和 `status`。每页最多 100 条。只显示隔离、签名核销和争议记录。状态支持 `WAITING_TERMINAL`、`PENDING`、`SETTLED`、`LEGACY`、`DISPUTED` |
| `POST /agent-runtime/call-reconciliations/{token}/settle` | 真实用户平台管理员、登录态及 CSRF，`application/octet-stream`，请求体为文件原始字节。成功返回 `data.status` 为 `SETTLED` 或 `DUPLICATE`。仅前者改变许可 |
| 错误与重试 | 400 文件或参数错误，403 权限不足，413 超限，415 文件类型错误。409 时先刷新状态，核对绑定、密钥、任务终态及争议。遇到断连先刷新，必要时用同一文件重试。冲突须独立复核双方证据，不得修改原记录 |

离线复验使用[主子验收的隔离数据库配置](remote-agent-delegation.md#1-检出确定版本)，需要 JDK 25、Docker、可丢弃的 PostgreSQL 与独立检查点库。后端在服务仓库执行，前端在 Web 仓库执行。

首次使用空的测试检查点库时，`--init-test-checkpoints` 显式运行官方表迁移。已由迁移账号初始化时可省略此参数。此选项仅限隔离测试库，运行时 Worker 不执行建表。

```sh
uv run --project agent-runtime-langgraph --frozen python scripts/demo/check-evidence-verification.py --with-delegation --init-test-checkpoints
```

```sh
corepack pnpm check
```

远端接入受信网关后再做真实联调。选择专用测试账户与隔离租户，确保平台与网关有独立测试受众和公钥，按[远端主子流程](remote-agent-delegation.md)执行一次。让测试网关只对一笔请求模拟下游断连，同时保留准确的上游终态，并从网关导出这笔请求的有效回执。记录脱敏的 Run、根 Run、尝试编号、请求号、状态和计量变化。

1. 确认网关看到的请求号和摘要与平台一致。同一尝试只有一次发送。仍在运行时不允许核销。换租户、换账户、改文件或撤去平台管理员权限均不能误放。
2. 主子都结束后，在两个实例同时提交同一文件。一个成功、一个重复。用量只记录一次，未知用量保持未知，预算次数不返还。仅目标许可释放，原 Run 结果、委派数和流程交接次数不变。
3. 对于冲突、拒绝、晚到和没有可信终态的情形，优先用受控模拟网关复验。争议必须可查，未结算时继续隔离。无受信网关、公钥或明确上游终态时记录为未验收，不能以人工编造的证明替代。

## 验收入口

`AgentRuntimeBindingIntegrationTest` 覆盖冻结、继承、租户隔离、非超级用户提交、权限恢复、外层回滚、排队取消、无模型收尾及双人核销。`GraphCallReconciliationControllerTest` 使用 Spring 安全链验证平台角色与 CSRF。

`AgentBusinessHttpIntegrationTest` 启动独立 TCP 服务和 PostgreSQL，验证真实登录、CSRF、Provider/版本发布、提交、worker 执行及结果查询。模型固定为 MOCK，因此不代表模型质量。

真实 P-17 原生入口保持显式启用；图入口为 `-Dworkflow.rag.live-p17-graph=true -Dtest=P17GraphJointRunTest#liveGraphRunsUseThePublishedFixture`。可加 `-Dworkflow.p17.case=P17-OK` 限定单场景，报告分母按实际选择计算，绝不能将单场景结果记为 7/7。模型凭据从环境读取，报告只保存合成验收的模型响应及 token/耗时，不保存凭据。

## 输出契约兼容边界

正常生成阶段同时提供已发布输出 Schema。原生与图端复用的最终校验现在执行 `enum`、`const`、`additionalProperties`，嵌套对象/数组同样适用，并拒绝尾随第二段 JSON。未配置 Schema 的旧版纯文本输出保持兼容。过去依赖这些约束被忽略的响应会被拒绝或进入已有的一次有界格式修复，不再作为成功业务结果继续路由。这里仍是受限 Schema 子集，并非完整 JSON Schema 实现。
