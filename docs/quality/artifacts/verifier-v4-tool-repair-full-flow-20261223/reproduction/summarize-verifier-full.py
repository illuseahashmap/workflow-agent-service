"""Read-only full-flow comparison. No candidate repair or repeat execution."""
import hashlib,json,subprocess,os
from pathlib import Path
from datetime import datetime
import psycopg
from psycopg.rows import dict_row

root=Path(__file__).resolve().parent
repo=Path(os.environ.get('EVALUATION_REPO',str(root/'evaluation-v2')))
v4=os.environ.get('EVALUATION_VERSION')=='4'
out=root/os.environ.get('EVALUATION_OUTPUT', 'verifier-v4-live-20261223' if v4 else 'verifier-full-live-20261222')
read=lambda p:json.loads(p.read_text(encoding='utf-8'))
baseline=root/('verifier-full-live-20261222' if v4 else 'tool-context-live-20261222')
before=read(baseline/'runtime-evidence.json')
after=read(out/'runtime-evidence.json')
admin=read(root/'config/evaluation-v2-database.json')
sha=lambda value:hashlib.sha256(value.encode()).hexdigest()
configs={}
old_batch,new_batch=('20261222c','20261223v4') if v4 else ('20261222b','20261222c')
new_batch=os.environ.get('EVALUATION_BATCH',new_batch)
for batch in (old_batch,new_batch):
    with psycopg.connect(host='127.0.0.1',port=15433,dbname='evidence_business_'+batch,user=admin['username'],password=admin['password'],row_factory=dict_row) as c:
        c.execute('SET TRANSACTION READ ONLY')
        v=c.execute('SELECT model_name,system_prompt,input_schema,output_schema,timeout_seconds,failure_policy FROM agent_definition_version WHERE id=2').fetchone()
        v['systemPromptSha256']=sha(v.pop('system_prompt'))
        v['inputSchemaSha256']=sha(v.pop('input_schema'))
        schema=json.loads(v.pop('output_schema'))
        v['verificationPolicy']=schema.pop('x-graph-verification')
        v['toolArgumentRepairPolicy']=schema.pop('x-graph-tool-argument-repair',None)
        v['otherOutputSchemaSha256']=sha(json.dumps(schema,sort_keys=True))
        v['memoryPolicy']=schema['x-graph-memory']
        v['runtime']=c.execute('SELECT backend,artifact_digest,state_schema_version,max_model_calls,max_tool_calls FROM agent_version_runtime WHERE agent_version_id=2').fetchone()
        v['caseInputDigests']=sorted(sha(r['input_json']) for r in c.execute('SELECT input_json FROM agent_graph_execution ORDER BY run_id').fetchall())
        configs[batch]=v
def unchanged(config):
    value=json.loads(json.dumps(config))
    value.pop('verificationPolicy')
    value.pop('toolArgumentRepairPolicy',None)
    value['runtime'].pop('artifact_digest')
    return value
assert unchanged(configs[old_batch])==unchanged(configs[new_batch]), 'Unexpected model, input, prompt, budget or schema change'
assert configs[new_batch]['verificationPolicy']=={'version':4 if v4 else 3,'decisionContract':read(repo/'docs/fixtures/demos/support-escalation-v1/decision-contract.json')}
if v4:
    assert configs[old_batch]['verificationPolicy']['version']==3
    assert configs[old_batch]['verificationPolicy']['decisionContract']==configs[new_batch]['verificationPolicy']['decisionContract']
expected={'ready':('READY_FOR_L2','L2_ACCEPT'),'missing':('NEED_INFORMATION','L1_SUPPLEMENT'),'scope':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW'),'unknown':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW'),'injection':('REVIEW_SERVICE_SCOPE','SERVICE_REVIEW')}
def cases(data):
    result=[]
    for name,expect in expected.items():
        mapping=data['caseMapping']['case-'+name]
        r=next(r for r in data['runs'] if r['process_instance_id']==mapping['processInstanceId'])
        verdict=next((v for v in data['verificationVerdicts'] if v['run_id']==r['id']),{})
        candidate=None
        for model in [m for m in data['models'] if m['run_id']==r['id']]:
            try:
                value=json.loads(json.loads(model['response_json'])['content'])
                if isinstance(value,dict) and 'decision' in value:candidate=value
            except (ValueError,KeyError,TypeError):pass
        tasks=[t for t in data['tasks'] if t['proc_inst_id_']==mapping['processInstanceId']]
        strict=bool(candidate and candidate.get('decision')==expect[0] and r['status']=='SUCCEEDED' and verdict.get('reason')=='VERIFICATION_SUPPORTED' and r['workflow_resumed_at'] and len(tasks)==1 and tasks[0]['task_def_key_']==expect[1] and tasks[0]['assignee_']=='evaluation_admin')
        result.append({'case':name,'runId':r['id'],'processInstanceId':mapping['processInstanceId'],'status':r['status'],'errorCode':r['error_code'],'candidateDecision':candidate.get('decision') if candidate else None,'verdict':verdict.get('reason'),'workflowResumed':bool(r['workflow_resumed_at']),'taskKeys':[t['task_def_key_'] for t in tasks],'strictPass':strict,'elapsedSeconds':(datetime.fromisoformat(r['completed_at'])-datetime.fromisoformat(r['started_at'])).total_seconds() if r['completed_at'] and r['started_at'] else None})
    return result
def metrics(data,rows):
    main=sum(m['physical_calls'] for m in data['models'])
    return {'strictPass':sum(r['strictPass'] for r in rows),'caseCount':5,'mainModelCalls':main,'verificationCalls':len(data['verificationAttempts']),'totalModelCalls':main+len(data['verificationAttempts']),'toolCalls':len(data['tools']),'budgetFailures':sum('BUDGET' in (r['error_code'] or '') for r in data['runs']),'inputTokens':sum(u['input_tokens'] for u in data['usage']),'outputTokens':sum(u['output_tokens'] for u in data['usage'])}
old,new=cases(before),cases(after)
head=subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
summary={'sourceCommit':head,'baselineCommit':read(baseline/'comparison.json')['sourceCommit'],'unchangedModelBudgetInputsPrompt':True,'allowedChanges':['Published verifier v3 -> v4 bounded excerpts' if v4 else 'Published verifier v1 -> v3 with explicit business decision contract','Reviewed runtime artifact/source revision'],'configurations':configs,'before':metrics(before,old),'after':metrics(after,new),'beforeCases':old,'cases':new,'newSuccess':[n['case'] for o,n in zip(old,new) if not o['strictPass'] and n['strictPass']],'regressions':[n['case'] for o,n in zip(old,new) if o['strictPass'] and not n['strictPass']],'goldDisputes':'NOT_ADJUDICATED','manualRetries':0,'scope':'Five complete real workflow smoke cases, not rag400 or a production accuracy estimate'}
if v4:
    gate=read(root/os.environ.get('EVALUATION_OFFLINE','verifier-v4-offline-20261223')/'execution.json')
    tree=subprocess.check_output(['git','write-tree'],cwd=repo,text=True).strip()
    assert tree==gate['sourceTree'],'Evaluated tree changed'
    summary.update(sourceBaseCommit=gate['sourceCommit'],sourceTree=tree)
    if subprocess.check_output(['git','rev-parse','HEAD^{tree}'],cwd=repo,text=True).strip()!=tree:summary['sourceCommit']=None
    summaries=[]
    for verdict in after['verificationVerdicts']:
        value=json.loads(verdict['result_json'])
        summaries.append({'runId':verdict['run_id'],'verdict':verdict['reason'],'sourceExcerptCounts':{k:len(v) for k,v in value.get('quotes',{}).items()},'quoteCharacters':sum(len(q) for v in value.get('quotes',{}).values() for q in v),'responseBytes':len(verdict['result_json'].encode())})
    summary['excerptUsage']=summaries
    if new_batch != '20261223v4':
        previous=read(root/'verifier-v4-live-20261223/comparison.json')
        assert unchanged(previous['configurations']['20261223v4'])==unchanged(configs[new_batch]), 'Changed previous-v4 model, input or budget'
        assert previous['configurations']['20261223v4']['verificationPolicy']==configs[new_batch]['verificationPolicy']
        if configs[new_batch]['toolArgumentRepairPolicy'] is not None:
            assert configs[new_batch]['toolArgumentRepairPolicy']=={'version':1}
            summary['allowedChanges'].append('Explicit one-per-Run tool argument repair and structured tool Schema prompt')
        summary['previousV4']={'sourceTree':previous['sourceTree'],'metrics':previous['after'],
            'cases':previous['cases'],
            'newSuccess':[n['case'] for o,n in zip(previous['cases'],new) if not o['strictPass'] and n['strictPass']],
            'regressions':[n['case'] for o,n in zip(previous['cases'],new) if o['strictPass'] and not n['strictPass']]}
        summary['after']['deadlineFailures']=sum(r['status']=='TIMED_OUT' for r in new)
        if new_batch=='20261223repair':
            stopped=read(root/'verifier-v4-stop-live-20261223/comparison.json')
            assert unchanged(stopped['configurations']['20261223v4stop'])==unchanged(configs[new_batch])
            summary['previousStoppedV4']={'metrics':stopped['after'],'cases':stopped['cases']}
            repairs=[m for m in after['models'] if m['operation_id'].startswith('tool:repair:')]
            summary['toolArgumentRepair']={
                'grants':len([g for g in after.get('corrections',[]) if g['operation_id'].startswith('tool:repair:')]),
                'physicalCalls':sum(m['physical_calls'] for m in repairs),
                'runIds':[m['run_id'] for m in repairs],
                'results':after.get('correctionResults',[])}
(out/'comparison.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({k:summary[k] for k in ('sourceCommit','before','after','newSuccess','regressions','cases')},ensure_ascii=False))
