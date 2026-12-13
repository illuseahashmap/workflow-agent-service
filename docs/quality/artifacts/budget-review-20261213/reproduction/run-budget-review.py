"""Execute frozen budget-fix diagnostics without changing benchmark runners."""
import json
import os
from pathlib import Path
import subprocess
import sys
from datetime import datetime
from zoneinfo import ZoneInfo
import httpx

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
record=root/'budget-review-20261213-002'
record.mkdir(exist_ok=False)
env=dict(os.environ,PYTHONUTF8='1',UV_PROJECT_ENVIRONMENT=str(root/'runtime/evaluation-v2-env'),UV_CACHE_DIR=str(root/'runtime/uv-cache'))
state={'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip(),
       'rootCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=root/'merge-review-root',text=True).strip(),
       'steps':[],'timezone':'Asia/Shanghai','models':{},'roleOutputTokens':{'answer':4096,'summary':8192,'relation':8192,'judge':8192}}
manifest=json.loads((root/'merge-review-root/release-manifest.json').read_text(encoding='utf-8'))
assert manifest['repositories']['workflow-agent-service']==state['sourceCommit'], (manifest['repositories']['workflow-agent-service'],state['sourceCommit'])

def save():
    (record/'execution.json').write_text(json.dumps(state,ensure_ascii=False,indent=2),encoding='utf-8')

def run(name,args):
    entry={'name':name,'command':args,'startedAt':datetime.now(ZoneInfo('Asia/Shanghai')).isoformat()}
    state['steps'].append(entry);save()
    with (record/(name+'.log')).open('w',encoding='utf-8') as output:
        result=subprocess.run(args,cwd=repo,env=env,stdout=output,stderr=subprocess.STDOUT)
    entry.update(exitCode=result.returncode,finishedAt=datetime.now(ZoneInfo('Asia/Shanghai')).isoformat());save()
    print(name,'exit',result.returncode,flush=True)
    if result.returncode:raise SystemExit(result.returncode)

for role in ('answer','judge'):
    cfg=json.loads((root/f'config/{role}.json').read_text(encoding='utf-8-sig'))
    assert not cfg.get('requestOptions'), 'Freeze default endpoint reasoning settings; do not mix experiments'
    with httpx.Client(timeout=90,follow_redirects=False) as client:
        response=client.get(cfg['baseUrl'].rstrip('/')+'/model/info',headers={'Authorization':'Bearer '+cfg['apiKey']})
        response.raise_for_status()
        info=next(m for m in response.json()['data'] if m.get('model_name')==cfg['model'])['model_info']
    limits={k:info.get(k) for k in ('max_input_tokens','max_output_tokens','max_tokens')}
    assert limits['max_input_tokens']>=1000000 and limits['max_output_tokens']>=8192
    state['models'][role]={'model':cfg['model'],'baseUrl':cfg['baseUrl'],'gatewayReportedLimits':limits,'requestOptions':{}}
save()
run('dependencies',[str(root/'runtime/python/Scripts/uv.exe'),'sync','--project','agent-runtime-langgraph','--frozen'])
for folder in ('tests','memory-evaluation','adjacent-evaluation'):
    run(folder+'-tests',[sys.executable,'-m','unittest','discover','-s','scripts/'+folder,'-v'])
common=['--context-tokens','1000000','--output-tokens','4096','--judge-output-tokens','8192',
        '--total-tokens','131072','--answer-reserve-tokens','8192']
memory=[sys.executable,'scripts/memory-evaluation/paired.py','--retrieval','../memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl',
        '--split','dev',*common,'--summary-output-tokens','8192','--summary-characters','2048']
selected=['--case-ids','scripts/memory-evaluation/selection-dev-60-v1.json','--repeats','3']
adjacent=[sys.executable,'scripts/adjacent-evaluation/compare.py',*common,'--relation-output-tokens','8192',
          '--max-calls','4','--direct-bytes','4096','--page-chars','1024','--max-pages','32','--repeats','3']
live=['--config','../config/answer.json','--judge-config','../config/judge.json','--live']
run('memory-preflight',memory+selected+['--output','../budget-memory-preflight-20261213'])
run('adjacent-preflight',adjacent+['--output','../budget-adjacent-preflight-20261213'])
run('memory-smoke',memory+['--limit','6','--repeats','1','--output','../budget-memory-smoke-20261213']+live)
smoke=[json.loads(x) for x in (root/'budget-memory-smoke-20261213/scored.jsonl').read_text(encoding='utf-8').splitlines()]
calls=[c for r in smoke for c in r.get('calls',[])]
assert not any(c.get('httpStatus') in (401,402,403,429) or c.get('status')=='PROVIDER_BLOCKED' for c in calls), 'Provider blocked; no full batch'
state['smokeAudit']={'calls':len(calls),'roles':{}}
for role in ('answer','summary','judge'):
    selected_calls=[c for c in calls if c.get('role')==role]
    assert selected_calls and any(c.get('status')=='SUCCESS' for c in selected_calls), 'Role has no successful probe'
    assert all(c.get('requestedOutputTokens')==state['roleOutputTokens'][role] for c in selected_calls)
    state['smokeAudit']['roles'][role]={'calls':len(selected_calls),'outputLimits':sorted({c['requestedOutputTokens'] for c in selected_calls}),
        'reasoningTokensReported':sum(c.get('reasoningTokens') or 0 for c in selected_calls),
        'visibleResponses':sum(bool(c.get('content')) for c in selected_calls)}
save()
run('memory-live',memory+['--case-ids','scripts/memory-evaluation/selection-dev-60-v1.json','--repeats','3','--output','../budget-memory-live-20261213']+live)
run('adjacent-observe',adjacent+['--relation-mode','observe','--output','../budget-adjacent-observe-20261213']+live)
report=json.loads((root/'budget-adjacent-observe-20261213/report.json').read_text(encoding='utf-8'))
state['observeFilterEnablement']=report['filterEnablement']
state['apply']='AWAITING_REVIEW'
state['completedPrimary']=True
save()
