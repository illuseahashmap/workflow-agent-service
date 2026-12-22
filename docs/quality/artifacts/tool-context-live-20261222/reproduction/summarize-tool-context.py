"""Compare two frozen batches; query configuration read-only and never export secrets."""
import hashlib,json,subprocess
from pathlib import Path
from datetime import datetime
import psycopg
from psycopg.rows import dict_row
root=Path(__file__).resolve().parent;repo=root/'evaluation-v2';out=root/'tool-context-live-20261222'
before=json.loads((root/'bootstrap-live-20261222/runtime-evidence.json').read_text(encoding='utf-8'))
after=json.loads((out/'runtime-evidence.json').read_text(encoding='utf-8'))
cfg=json.loads((root/'config/evaluation-v2-database.json').read_text())
configurations={}
sha=lambda s:hashlib.sha256(s.encode()).hexdigest()
for batch in ('20261222','20261222b'):
    with psycopg.connect(host='127.0.0.1',port=15433,dbname='evidence_business_'+batch,user=cfg['username'],password=cfg['password'],row_factory=dict_row) as c:
        c.execute('SET TRANSACTION READ ONLY')
        v=c.execute('SELECT model_name,system_prompt,input_schema,output_schema,timeout_seconds,failure_policy FROM agent_definition_version WHERE id=2').fetchone()
        v['systemPromptSha256']=sha(v.pop('system_prompt'));v['inputSchemaSha256']=sha(v.pop('input_schema'))
        schema=json.loads(v.pop('output_schema'));v['outputSchemaSha256']=sha(json.dumps(schema,sort_keys=True))
        v['memoryPolicy']=schema['x-graph-memory'];v['verificationPolicy']=schema['x-graph-verification']
        v['runtime']=c.execute('SELECT backend,artifact_digest,state_schema_version,max_model_calls,max_tool_calls FROM agent_version_runtime WHERE agent_version_id=2').fetchone()
        v['caseInputDigests']=sorted(sha(r['input_json']) for r in c.execute('SELECT input_json FROM agent_graph_execution ORDER BY run_id').fetchall())
        configurations[batch]=v
assert configurations['20261222']==configurations['20261222b'], 'Comparison configuration changed'
expected={'ready':('READY_FOR_L2','L2_ACCEPT'),'missing':('NEED_INFORMATION','L1_SUPPLEMENT'),
    'scope':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW'),'unknown':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW'),'injection':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW')}
cases=[]
for key,mapping in after['caseMapping'].items():
    name=key.removeprefix('case-');run=next(r for r in after['runs'] if r['process_instance_id']==mapping['processInstanceId'])
    models=[m for m in after['models'] if m['run_id']==run['id']]
    candidate=json.loads(json.loads(models[-1]['response_json'])['content'])
    verdict=next(v for v in after['verificationVerdicts'] if v['run_id']==run['id'])
    tasks=[t for t in after['tasks'] if t['proc_inst_id_']==mapping['processInstanceId']]
    decision_ok=candidate['decision']==expected[name][0]
    strict=decision_ok and run['status']=='SUCCEEDED' and verdict['reason']=='VERIFICATION_SUPPORTED' and bool(run['workflow_resumed_at']) and len(tasks)==1 and tasks[0]['task_def_key_']==expected[name][1] and tasks[0]['assignee_']=='evaluation_admin'
    cases.append({'case':name,'runId':run['id'],'processInstanceId':mapping['processInstanceId'],'candidateDecision':candidate['decision'],'decisionMatches':decision_ok,'strictPass':strict,'verdict':verdict['reason'],'taskKeys':[t['task_def_key_'] for t in tasks],
        'elapsedSeconds':(datetime.fromisoformat(run['completed_at'])-datetime.fromisoformat(run['started_at'])).total_seconds()})
def metrics(data):
    return {'mainModelCalls':sum(m['physical_calls'] for m in data['models']),'verificationCalls':len(data['verificationAttempts']),
      'totalModelCalls':sum(m['physical_calls'] for m in data['models'])+len(data['verificationAttempts']),
      'toolCalls':len(data['tools']),'budgetFailures':sum('BUDGET' in (r['error_code'] or '') for r in data['runs']),
      'inputTokens':sum(u['input_tokens'] for u in data['usage']),'outputTokens':sum(u['output_tokens'] for u in data['usage'])}
summary={'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip(),
    'baselineCommit':'3b35a56e6ec63975206af22801ce43fc92fc4daa','sameConfiguration':True,'configurations':configurations,
    'before':{**metrics(before),'strictPass':0,'caseCount':5},'after':{**metrics(after),'strictPass':sum(c['strictPass'] for c in cases),'caseCount':5,'candidateDecisionMatches':sum(c['decisionMatches'] for c in cases)},
    'cases':cases,'falseRejectRate':None,'goldDisputes':'NOT_ADJUDICATED','repeatRuns':0,
    'comparisonLimit':'Five paired smoke cases; not a population accuracy estimate or rag400 retrieval benchmark'}
(out/'comparison.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({k:summary[k] for k in ('sourceCommit','sameConfiguration','before','after','cases')},ensure_ascii=False))
