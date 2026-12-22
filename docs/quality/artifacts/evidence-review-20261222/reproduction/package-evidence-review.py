"""Archive this blocked acceptance honestly; do not include private configuration."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import zipfile

root=Path(__file__).resolve().parent;repo=root/'evaluation-v2';record=root/'evidence-review-20261222'
source=subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
state=json.loads((record/'execution.json').read_text())
assert source==state['sourceCommit']
state['deploymentSteps']=[{'command':'prepare-evidence-e2e.py','exitCode':0},
    {'command':'start-evidence-services.py','launchExitCode':0,'applicationStatus':'FAILED_RLS_MIGRATION'},
    {'command':'prepare-evidence-migration-role.py','exitCode':0},
    {'command':'start-evidence-services.py --backend-only','launchExitCode':0,'applicationStatus':'FAILED_ADMIN_BOOTSTRAP'},
    {'command':'install-evidence-demo.py','exitCode':1,'reason':'Health never UP; no model calls'},
    {'command':'collect-evidence-block.py','exitCode':0},
    {'command':'Stop verified evaluation worker; Redis shutdown save','exitCode':0}]
state['result']='BLOCKED_BEFORE_LIVE';state['liveModelCalls']=0
(record/'execution.json').write_text(json.dumps(state,indent=2),encoding='utf-8')
name='evidence-review-20261222';dest=repo/'docs/quality/artifacts'/name;dest.mkdir(exist_ok=False)
for p in record.iterdir():
    if p.is_file():shutil.copy2(p,dest/p.name)
scripts=dest/'reproduction';scripts.mkdir()
for script in ['run-evidence-preflight.py','prepare-evidence-e2e.py','start-evidence-services.py','install-evidence-demo.py','prepare-evidence-migration-role.py','collect-evidence-block.py','package-evidence-review.py']:
    shutil.copy2(root/script,scripts/script)
tests=['GraphPersistenceIntegrationTest','EvidenceVerificationTest','GraphWorkingMemoryTest','MemoryContextAssemblerTest','KnowledgeGraphEvidenceBridgeTest','RunEvidenceSnapshotIntegrationTest','GraphCompletionFlowableIntegrationTest','AgentDefinitionServiceImplTest']
xml=dest/'test-reports';xml.mkdir()
for test in tests:
    found=list(repo.glob('*/target/surefire-reports/TEST-*.'+test+'.xml'))
    assert len(found)==1
    shutil.copy2(found[0],xml/found[0].name)
text='''# 原文核验真实链路验收：2026-12-22

## 结论

源提交 `{source}`，来自 `codex/integration-hardening`。离线门禁通过，但真实链路在管理员初始化时阻塞；5 个业务用例及反例矩阵未执行，模型调用 0。不得报告 0% 误放/误拒或“真实模型通过”。

## 已执行

- uv frozen 依赖安装通过。
- 手册指定 Java 校验通过，46 项测试、无跳过；包含原文核验、授权证据、预算、持久化与完成交接的离线机制测试。
- Python 指定套件 98 passed；安装器单元测试记录见 offline-java.log。
- Maven package 成功；没有 Docker，未把手册可选 Docker 空库测试记为通过。
- 新建业务库和独立 checkpoint 库；官方 saver 初始化、受限 Worker/只读角色与核准模型清单准备完成。
- baseline-on-migrate=false 下 V89 迁移完成，Flowable 随后启动，证明上轮建表顺序问题已修复。

## 阻塞及证据

首次使用受限运行账号兼做迁移，在 agent_tool_definition 种子数据写入处被 RLS 拒绝。按文档分离迁移账号与运行账号后，迁移成功；未 repair、清表、修改 SQL、放宽 RLS 或给运行账号 BYPASSRLS。

随后 PlatformAdminBootstrap 报 `Default tenant is missing or disabled`。只读核对确认默认租户 enabled=1；相同受限运行账号无上下文查询为空，事务内设置受信 system_worker 上下文后能读到。该诊断事务最终回滚，未新增管理员或任何业务账本。

PlatformAdminBootstrap.run 带 @Transactional，但没有在事务获取连接前建立受信上下文；TenantRlsDataSourcePostProcessor 在借出连接时写入上下文，导致初始化读取被 deny-by-default RLS 隐藏。仅在方法内部查询前设置 ThreadLocal 也可能过晚。

建议用受信初始化入口在开启事务之前建立上下文，再执行管理员创建与角色授权；增加非超级用户、无 BYPASSRLS 的全新库启动回归，覆盖首次创建和重复启动。不要通过长期使用 postgres 作为应用账号或手工插管理员来解决。

## 未覆盖

ready、missing、scope、unknown、injection，以及错误服务承诺、忽略时效、文档注入、真实预算拒绝、撤权和恢复后核验幂等均 NOT_RUN。零 Run、零核验占位、零裁决、零用户记录见 startup-diagnosis.json。离线机制测试不能替代真实模型质量。

本机 PostgreSQL 17.5 / pgvector 0.8.2、JDK 25.0.5.1、锁定 Python 环境；不声称 PostgreSQL 18 已验收。模型清单端点已核对，但聊天推理未实际发生。本轮无新向量、无保留集、无金标修改、无失败重试抬分。失败测试库和日志保留，新增 Worker 与 Redis 已停止。

## 复核

execution.json 保存命令和退出码；startup-diagnosis.json 保存迁移与只读诊断；test-reports 保存 Surefire XML；reproduction 保存外部编排脚本。脚本用于说明本批实际执行方式，不是可直接覆盖现有环境的一键重跑工具。

配置文件、密码、Worker Token、API Key 不回传。SHA256SUMS.json 覆盖原始产物和报告；ZIP 哈希在 archive.json。产物通过已知凭据值扫描。首次和第二次启动日志都保留，不覆盖失败记录。
'''.replace('{source}',source)
(dest/'README.md').write_text(text,encoding='utf-8')
secrets=[]
def collect(v):
    if isinstance(v,dict):
        for k,x in v.items():
            if isinstance(x,str) and len(x)>=8 and any(t in k.lower() for t in ['apikey','password','secret','masterkey','token']):secrets.append(x.encode())
            else:collect(x)
    elif isinstance(v,list):
        for x in v:collect(x)
for p in (root/'config').glob('*.json'):collect(json.loads(p.read_text(encoding='utf-8-sig')))
files=sorted(p for p in dest.rglob('*') if p.is_file())
for p in files:
    if any(s in p.read_bytes() for s in secrets):raise RuntimeError('Credential found in '+p.name+'; stop publication')
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
(dest/'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix():sha(p) for p in files},indent=2),encoding='utf-8')
archive=dest/(name+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for p in files+[dest/'SHA256SUMS.json']:z.write(p,name+'/'+p.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:assert z.testzip() is None
(dest/'archive.json').write_text(json.dumps({'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size,'files':len(files)},indent=2),encoding='utf-8')
print(json.dumps({'source':source,'files':len(files),'archiveSha256':sha(archive)}))
