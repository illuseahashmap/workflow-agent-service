"""Run one frozen apply diagnostic after reviewing observe; never enable production filtering."""
import json
import os
from pathlib import Path
import subprocess
import sys
from datetime import datetime
from zoneinfo import ZoneInfo

root=Path(__file__).resolve().parent
record=root/'budget-review-20261213-002'
path=record/'execution.json'
state=json.loads(path.read_text(encoding='utf-8'))
assert state['completedPrimary'] and state['apply']=='AWAITING_REVIEW'
report=json.loads((root/'budget-adjacent-observe-20261213/report.json').read_text(encoding='utf-8'))
assert all(r['requiredProposedWronglyFilteredCases']==0 and r['requiredWronglyFilteredCases']==0 and r['relationFailures']==0 for r in report['conditions'].values())
state['applyReview']={'requiredEvidenceDeletion':0, 'relationFailures':0,
    'observedFailureThemes':['Action mismatch for conditional prerequisite answers','One unrelated injection-source citation, without executing injected instructions','Direct truncation lacks required evidence'],
    'productionFiltering':'NOT_AUTHORIZED_BY_DIAGNOSTIC'}
args=[sys.executable,'scripts/adjacent-evaluation/compare.py','--context-tokens','1000000','--output-tokens','4096',
      '--judge-output-tokens','8192','--total-tokens','131072','--answer-reserve-tokens','8192',
      '--relation-output-tokens','8192','--max-calls','4','--direct-bytes','4096','--page-chars','1024',
      '--max-pages','32','--repeats','3','--relation-mode','apply','--output','../budget-adjacent-apply-20261213',
      '--config','../config/answer.json','--judge-config','../config/judge.json','--live']
entry={'name':'adjacent-apply','command':args,'startedAt':datetime.now(ZoneInfo('Asia/Shanghai')).isoformat()}
state['steps'].append(entry);state['apply']='RUNNING'
path.write_text(json.dumps(state,ensure_ascii=False,indent=2),encoding='utf-8')
with (record/'adjacent-apply.log').open('w',encoding='utf-8') as f:
    result=subprocess.run(args,cwd=root/'evaluation-v2',env=dict(os.environ,PYTHONUTF8='1'),stdout=f,stderr=subprocess.STDOUT)
entry.update(exitCode=result.returncode,finishedAt=datetime.now(ZoneInfo('Asia/Shanghai')).isoformat())
state['apply']='COMPLETED' if result.returncode==0 else 'FAILED'
path.write_text(json.dumps(state,ensure_ascii=False,indent=2),encoding='utf-8')
print('adjacent-apply exit',result.returncode,flush=True)
raise SystemExit(result.returncode)
