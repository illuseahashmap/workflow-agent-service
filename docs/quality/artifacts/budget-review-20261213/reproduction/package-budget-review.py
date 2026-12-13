"""Archive immutable run outputs, derive diagnostics, and scan all payloads for credentials."""
import collections
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

ROOT=Path(__file__).resolve().parent
REPO=ROOT/'evaluation-v2'
NAME='budget-review-20261213'
DEST=REPO/'docs/quality/artifacts'/NAME
def read(p): return json.loads(p.read_text(encoding='utf-8-sig'))
def rows(p): return [json.loads(s) for s in p.read_text(encoding='utf-8').splitlines()]
def save(p,v): p.write_text(json.dumps(v,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
state=read(ROOT/'budget-review-20261213-002/execution.json')
assert state['apply']=='COMPLETED' and all(s['exitCode']==0 for s in state['steps'])
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=REPO,text=True).strip()==state['sourceCommit']
if DEST.exists():
    assert read(DEST/'execution.json')['sourceCommit']==state['sourceCommit']
DEST.mkdir(exist_ok=True)
for p in (ROOT/'budget-review-20261213-002').iterdir():
    if p.is_file(): shutil.copy2(p,DEST/p.name)
for name in ['budget-memory-preflight-20261213','budget-adjacent-preflight-20261213',
             'budget-memory-smoke-20261213','budget-memory-live-20261213',
             'budget-adjacent-observe-20261213','budget-adjacent-apply-20261213','budget-e2e-20261213']:
    shutil.copytree(ROOT/name,DEST/name,dirs_exist_ok=True)
scripts=DEST/'reproduction'
scripts.mkdir(exist_ok=True)
for name in ['run-budget-review.py','run-budget-apply.py','prepare-budget-e2e.py',
             'initialize-budget-graph.py','start-budget-backend.ps1','record-budget-e2e-block.py','package-budget-review.py','analyze-budget-summary.py']:
    shutil.copy2(ROOT/name,scripts/name)
current=rows(ROOT/'budget-memory-live-20261213/scored.jsonl')
old=rows(ROOT/'memory-a-dev-live-001/scored.jsonl')
report=read(ROOT/'budget-memory-live-20261213/report.json')
old_by={(r['caseId'],r['repeat'],r['condition']):r for r in old}
assert set(old_by)=={(r['caseId'],r['repeat'],r['condition']) for r in current}
current_manifest=read(ROOT/'budget-memory-live-20261213/manifest.json')
old_manifest=read(ROOT/'memory-a-dev-live-001/manifest.json')
identity={k:{'old':v,'new':current_manifest.get(k),'equal':v==current_manifest.get(k)} for k,v in old_manifest.items() if 'hash' in k.lower() or 'sha' in k.lower()}
details={}
for condition in report['groups']:
    rs=[r for r in current if r['condition']==condition]
    calls=[c for r in rs for c in r['calls']]
    details[condition]={'records':len(rs),'passed':sum(r['passed'] for r in rs),
        'generationStatuses':dict(collections.Counter(r['status'] for r in rs)),
        'judgeStatuses':dict(collections.Counter(r.get('judgeStatus','NOT_CALLED') for r in rs)),
        'goldReviewRequired':sum(bool(r.get('judge',{}).get('goldReviewRequired')) for r in rs),
        'roles':{role:{'calls':len(cs:=[c for c in calls if c['role']==role]),
                       'statuses':dict(collections.Counter(c['status'] for c in cs)),
                       'actualTokens':sum(c.get('usage',{}).get('total_tokens',0) for c in cs),
                       'reasoningTokens':sum(c.get('reasoningTokens') or 0 for c in cs),
                       'latencySeconds':sum(c.get('latencySeconds',0) for c in cs)} for role in ('answer','summary','judge')},
        'oldPassed':sum(old_by[(r['caseId'],r['repeat'],r['condition'])]['passed'] for r in rs),
        'newlyPassed':[{'caseId':r['caseId'],'repeat':r['repeat']} for r in rs if r['passed'] and not old_by[(r['caseId'],r['repeat'],r['condition'])]['passed']],
        'newlyFailed':[{'caseId':r['caseId'],'repeat':r['repeat']} for r in rs if not r['passed'] and old_by[(r['caseId'],r['repeat'],r['condition'])]['passed']],
        'failedRecords':[{'caseId':r['caseId'],'repeat':r['repeat'],'status':r['status'], 'judgeStatus':r.get('judgeStatus'),
                          'judge':r.get('judge'),'answerAction':(r.get('answer') or {}).get('action')} for r in rs if not r['passed']]}
invalid=[]
for r in current:
    if r['status']!='SUMMARY_INVALID':continue
    c=[c for c in r['calls'] if c['role']=='summary'][-1]
    reasons=[]
    try:
        v=json.loads(c['content'])
        if set(v)!={'notes','source_refs','open_questions'}: reasons.append('ENVELOPE_KEYS')
        note=v.get('notes')
        length=len(note.encode('utf-16-le'))//2 if isinstance(note,str) else None
        if length is None or not note.strip():reasons.append('NOTES_TYPE_OR_EMPTY')
        elif length>2048:reasons.append('NOTES_OVER_2048_UTF16')
        refs=v.get('source_refs')
        if not isinstance(refs,list) or any(not isinstance(x,str) for x in refs): reasons.append('REFS_TYPE')
        elif len(refs)!=len(set(refs)): reasons.append('REFS_DUPLICATED')
        qs=v.get('open_questions')
        if not isinstance(qs,list) or any(not isinstance(q,str) or not q.strip() or len(q.encode('utf-16-le'))//2>512 for q in qs):reasons.append('QUESTIONS_INVALID')
        if not reasons:reasons.append('REQUIRES_VISIBLE_SOURCE_OR_ACCUMULATED_QUESTION_REPLAY')
    except (ValueError,TypeError):
        length=None;reasons.append('INVALID_JSON')
    invalid.append({'caseId':r['caseId'],'repeat':r['repeat'],'condition':r['condition'],'notesUtf16':length,'diagnosticReasons':reasons})
adj={}
for mode in ('observe','apply'):
    folder=ROOT/f'budget-adjacent-{mode}-20261213'
    rr=rows(folder/'scored.jsonl')
    adj[mode]={'report':read(folder/'report.json'), 'failures':[{'caseId':r['caseId'],'repeat':r['repeat'],'condition':r['condition'],
        'status':r['status'],'judgeStatus':r.get('judgeStatus'),'verdict':r.get('verdict')} for r in rr if not r['passed']],
        'judgeStatusCounts':dict(collections.Counter(r.get('judgeStatus','NOT_CALLED') for r in rr)),
        'goldReviewRequired':'NOT_RECORDED_BY_ADJACENT_PROTOCOL; independent review required, not assumed zero'}
replay=read(ROOT/'budget-review-20261213-002/summary-validation-replay.json')
metrics={'memory':details,'summaryValidationDiagnostics':replay,'identityComparison':identity,'adjacent':adj,
         'comparisonWarning':'Same fixed selection and cached evidence; source/prompt/output caps changed, independent stochastic calls, not an isolated budget treatment.'}
save(DEST/'metrics-and-failures.json',metrics)
save(DEST/'environment.json',{'sourceCommit':state['sourceCommit'],'rootCommit':state['rootCommit'],
    'python':subprocess.check_output([sys.executable,'--version'],text=True).strip(),
    'uv':subprocess.check_output([str(ROOT/'runtime/python/Scripts/uv.exe'),'--version'],text=True).strip(),
    'java':'Corretto 25.0.5.1','postgres':'17.5','pgvector':'0.8.2 (not used in this batch)',
    'newEmbeddings':0,'holdoutExecuted':False,'queryOrFusionParametersChanged':False,
    'model':state['models'],'roleOutputTokens':state['roleOutputTokens'],
    'initialLauncherFailure':'Empty budget-review-20261213 directory retained after startup SHA assertion; no model calls; successful batch record uses -002',
    'productionE2E':'BLOCKED: Flowable first-boot tables precede Flyway with baseline=false'})
lines=['# 输出预算修复与运行记忆真实模型复评','',
    '日期：2026-12-13。源提交 `'+state['sourceCommit']+'`（main）；根项目 `'+state['rootCommit']+'`。','',
    '## 结论','',
    '输出预算修复明显减少截断，但摘要替代原文仍显著损失任务正确率，不能作为生产默认压缩策略放行。分页回读解决组件样本中的交付缺失；模型关系过滤仍仅限实验。Java + LangGraph 实际链路因新库启动迁移顺序问题阻塞。','',
    '## 执行口径','',
    '- 固定 DEV 60 题，每题三次，三个压缩条件共 540 条。未运行保留集。冻结复用 memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl，不重新检索、不调用 Embedding。',
    '- 回答 4096、摘要/评分/关系各 8192 Token；context=1,000,000，total=131072，answer reserve=8192，摘要上限 2048 UTF-16 单元。相同真实模型，默认 reasoning 参数不变。',
    '- 先完成依赖安装、34 项工具测试、离线预检、18 条冒烟；再执行主批及邻片 observe/apply。脚本退出码均为 0，不代表全部题目通过。失败计入分母，不重试抬分。',
    '- 当前批与历史批的源码、摘要提示及角色预算不同；仅作演进对照，不能将差值全部归因于增大 Token，也不是四组 RAG 检索新成绩。','',
    '## 压缩对照','',
    '| 条件 | 本次自动通过 | 上轮自动通过 | 新增通过/新增失败（题次） | 生成状态 | 金标争议 |',
    '| --- | --- | --- | --- | --- | --- |']
for cond,d in details.items():
    lines.append(f"| {cond} | {d['passed']}/{d['records']} ({d['passed']/d['records']:.2%}) | {d['oldPassed']}/{d['records']} | {len(d['newlyPassed'])}/{len(d['newlyFailed'])} | {json.dumps(d['generationStatuses'],ensure_ascii=False)} | {d['goldReviewRequired']} |")
lines+=['','自动通过按既有金标动作、事实与引用判定；不擅自把合理但动作不匹配的答案改判成功。三次重复不是三个独立问题，聚类配对置信区间保留在原始 report.json。','',
    '### 摘要与输出失败','',
    '回放原始响应与冻结证据，按现有校验条件定位 31 条 SUMMARY_INVALID：26 条累计未解决问题超过 32 项，2 条字段集合不符，3 条 JSON 非法。模型重述旧问题时，字符串集合合并不能消除语义重复；这不等于存在 32 个真正不同的业务问题。回放未修改任何原始成绩，详见 summary-validation-replay.json。',
    '主批摘要与评分 OUTPUT_LIMIT 均为 0；回答 1 条 OUTPUT_LIMIT。预算修复与语义保真是两个不同验收项。','',
    '## 邻片回读与关系实验','',
    '10 个边界场景，每条件三次；observe/apply 各 90 条。两批为独立模型调用，不把随机差异视为过滤开关的纯因果效果。','',
    '| 模式 | 条件 | 完整证据 | 自动通过 | 必要证据误删建议/实际误删 | 关系失败 | 生成失败 | 评分失败 |',
    '| --- | --- | --- | --- | --- | --- | --- | --- |']
for mode,m in adj.items():
    for cond,d in m['report']['conditions'].items():
        lines.append(f"| {mode} | {cond} | {d['completeEvidence']}/{d['denominator']} | {d['passed']}/{d['denominator']} | {d['requiredProposedWronglyFilteredCases']}/{d['requiredWronglyFilteredCases']} | {d['relationFailures']} | {d['generationFailures']} | {d['judgeFailures']} |")
lines+=['','邻片协议没有独立 goldReviewRequired 字段，不能把未记录的金标争议写作零。主要失败及独立复核候选见 metrics-and-failures.json；原始 filterEnablement 保持 NOT_AUTHORIZED_BY_DIAGNOSTIC。','',
    '## Java + LangGraph 验收阻塞','',
    '- Maven package 成功（跳过测试，与本轮 Python 工具测试分开）。新建独立业务库与 checkpoint 库，官方 saver 初始化完成，Worker/只读角色分离；未连接或重置旧业务库。',
    '- 启动时 Flowable 先创建 45 张引擎表；随后 Flyway 在 baseline-on-migrate=false 下报 schema 非空且无历史表。迁移没有完成，未发布 policy 2 测试版本，B 各项均 NOT_RUN，真实 B 模型调用为 0。',
    '- 未通过 baseline、repair、手工迁移或清表绕过。建议修复/明确首次部署顺序：平台 Flyway 初始化应在 Flowable 建表前完成，再用全新隔离库验收；若设计采用专用 schema，则单独设计迁移兼容性。',
    '- 此机 PostgreSQL 为 17.5，最新本地手册推荐 18；上述错误直接由 schema/迁移顺序触发，不能据此声称 PostgreSQL 18 已验收。',
    '- 普通三分支、真实压缩/历史回读、checkpoint 重启、总预算、撤权与停止均不得用组件评测替代。详见 budget-e2e-20261213/report.json 与原始启动日志。','',
    '## 下一步','',
    '1. 先修复并验收首次启动，再完成真实 B 矩阵。',
    '2. 优先修复未解决问题的身份与合并契约：用稳定问题 ID 更新状态，保留来源与原句，不依赖自然语言字符串去重；新增超过配额时明确停止探索或转人工，不能静默丢弃。另按动作偏差、遗漏条件、引用问题复核，保持摘要非权威，结合原文回读及必需事实约束，而非仅继续增大输出额度。',
    '3. 用独立样本检查关系过滤；本轮不足以授权生产过滤。','',
    '## 原始产物与复现','',
    'execution.json 保存命令、时间、退出码；environment.json 保存版本、预算与模型身份；metrics-and-failures.json 保存逐题失败与新旧配对变化。完整 answers/scored/report、冒烟、预检、日志、启动失败证据与外部编排脚本一并归档。',
    'reproduction 脚本记录本机编排方式，不是可直接覆盖既有环境的一键安装器；包含防覆盖检查。模型和数据库配置仍在仓库与归档之外。SHA256SUMS.json 覆盖产物，archive.json 单独记录 ZIP 哈希。']
(DEST/'README.md').write_text('\n'.join(lines)+'\n',encoding='utf-8')
secrets=[]
def collect(v):
    if isinstance(v,dict):
        for k,x in v.items():
            if isinstance(x,str) and len(x)>=8 and any(t in k.lower() for t in ('apikey','password','secret','masterkey','token')):secrets.append(x.encode())
            else:collect(x)
    elif isinstance(v,list):
        for x in v:collect(x)
for p in (ROOT/'config').glob('*.json'):collect(read(p))
files=sorted(p for p in DEST.rglob('*') if p.is_file() and p.name not in ('SHA256SUMS.json','archive.json',NAME+'.zip'))
for p in files:
    assert not any(s in p.read_bytes() for s in secrets),'Secret detected; stop packaging'
save(DEST/'SHA256SUMS.json',{p.relative_to(DEST).as_posix():sha(p) for p in files})
archive=DEST/(NAME+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for p in files+[DEST/'SHA256SUMS.json']:z.write(p,NAME+'/'+p.relative_to(DEST).as_posix())
with zipfile.ZipFile(archive) as z:
    assert z.testzip() is None
    for p in files:assert hashlib.sha256(z.read(NAME+'/'+p.relative_to(DEST).as_posix())).hexdigest()==sha(p)
save(DEST/'archive.json',{'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size,'verifiedFiles':len(files)})
print(json.dumps({'archive':read(DEST/'archive.json'),'memory':{c:{'passed':d['passed'],'oldPassed':d['oldPassed'],'newlyPassed':len(d['newlyPassed']),'newlyFailed':len(d['newlyFailed'])} for c,d in details.items()},'invalid':dict(collections.Counter(x for r in invalid for x in r['diagnosticReasons']))},ensure_ascii=False))
