"""Collect read-only evidence and cancel only a deadline-expired unstarted evaluation Run."""
import importlib.util,json,time,sys,os
from pathlib import Path
import psycopg
from psycopg.rows import dict_row
root=Path(__file__).resolve().parent;repo=root/'evaluation-v2'
repo=Path(os.environ.get('EVALUATION_REPO',str(repo)))
out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'bootstrap-live-20261222')
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222'
assert batch.replace('_','').isalnum()
s=json.loads((root/f'config/evidence-e2e-{batch}.json').read_text());admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
state=json.loads((root/f'config/evidence-demo-{batch}/verified-state.json').read_text())
spec=importlib.util.spec_from_file_location('demo',repo/'scripts/demo/install-support-demo.py');demo=importlib.util.module_from_spec(spec);spec.loader.exec_module(demo)
api=demo.Api({'baseUrl':'http://127.0.0.1:18180'})
api.call('POST','/auth/login',{'username':s['adminUsername'],'password':s['adminPassword']})
def conn():return psycopg.connect(host='127.0.0.1',port=15433,dbname=s['businessDb'],user=admin['username'],password=admin['password'],row_factory=dict_row)
with conn() as c:
    c.execute('SET TRANSACTION READ ONLY')
    pre=c.execute('SELECT id,status,error_code,deadline_at,created_at,workflow_resumed_at FROM agent_run ORDER BY id').fetchall()
    expired=c.execute("SELECT id FROM agent_run WHERE status='QUEUED' AND current_attempt_id IS NULL AND deadline_at<clock_timestamp()").fetchall()
(out/'before-cleanup.json').write_text(json.dumps(pre,default=str,indent=2),encoding='utf-8')
cancel=[]
for r in ([] if '--read-only' in sys.argv else expired):
    assert r['id']==5,'Only the known fifth isolated evaluation Run may be cancelled'
    response=api.client.post('/agent-runs/'+str(r['id'])+'/cancel',headers={'X-XSRF-TOKEN':api.call('GET','/auth/csrf')},json={'reason':'Evaluation deadline exceeded while unstarted; preserve failure, do not retry'})
    cancel.append({'runId':r['id'],'httpStatus':response.status_code})
    response.raise_for_status()
if cancel:time.sleep(5)
with conn() as c:
    c.execute('SET TRANSACTION READ ONLY')
    data={
      'runs':c.execute('SELECT id,agent_version_id,status,error_code,process_instance_id,created_at,started_at,completed_at,deadline_at,workflow_resumed_at,output_snapshot_json FROM agent_run ORDER BY id').fetchall(),
      'models':c.execute('SELECT run_id,ordinal,operation_id,generation,physical_calls,response_json,candidate_ref FROM agent_graph_v2_model_call ORDER BY run_id,ordinal').fetchall(),
      'verificationAttempts':c.execute('SELECT * FROM agent_graph_verification_attempt ORDER BY run_id').fetchall(),
      'verificationVerdicts':c.execute('SELECT * FROM agent_graph_verification_verdict ORDER BY run_id').fetchall(),
      'deliveries':c.execute('SELECT run_id,operation_id,manifest_json FROM agent_graph_memory_delivery ORDER BY run_id,operation_id').fetchall(),
      'memoryOperations':c.execute('SELECT run_id,operation_id,operation_type,limited FROM agent_graph_memory_operation ORDER BY run_id,operation_id').fetchall(),
      'loopPolicies':c.execute('SELECT run_id,policy_json FROM agent_graph_loop_policy ORDER BY run_id').fetchall(),
      'corrections':c.execute('SELECT * FROM agent_graph_correction ORDER BY run_id').fetchall(),
      'correctionResults':c.execute('SELECT * FROM agent_graph_correction_result ORDER BY run_id').fetchall(),
      'loopVerdicts':c.execute('SELECT run_id,operation_id,pattern FROM agent_graph_loop_verdict ORDER BY run_id,operation_id').fetchall(),
      'usage':c.execute('SELECT * FROM agent_graph_budget_usage ORDER BY run_id').fetchall(),
      'dispatch':c.execute('SELECT run_id,status,completion_status,completion_reason,available_at,observation_json FROM agent_graph_dispatch ORDER BY run_id').fetchall(),
      'tools':c.execute('SELECT id,idempotency_key,tool_code,status,error_code,output_snapshot FROM agent_tool_execution_audit ORDER BY id').fetchall(),
      'tasks':c.execute('SELECT id_,proc_inst_id_,task_def_key_,assignee_,name_ FROM act_ru_task ORDER BY proc_inst_id_,id_').fetchall(),
      'migration':c.execute('SELECT version,success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1').fetchone(),
      'runtimeRole':c.execute('SELECT rolsuper,rolbypassrls FROM pg_roles WHERE rolname=%s',(s['businessUser'],)).fetchone(),
      'manualCancellation':cancel,'caseMapping':{k:v for k,v in state.items() if k.startswith('case-')},
      'runtimeVersion':c.execute('SELECT * FROM agent_version_runtime_binding WHERE version_id=%s',(state['versionId'],)).fetchall() if False else {'versionId':state['versionId']}}
    # Inspect only assembled tool-delivery fields, never export private prompts or capability tokens.
    requests=c.execute('SELECT run_id,ordinal,request_json FROM agent_graph_v2_model_call ORDER BY run_id,ordinal').fetchall()
    (out/'model-request-shapes.json').write_text(json.dumps([{'runId':r['run_id'],'ordinal':r['ordinal'],'keys':list(json.loads(r['request_json']))} for r in requests],indent=2),encoding='utf-8')
histories={}
for r in data['runs']:
    pages=[];cursor=None
    for _ in range(20):
        path=f"/agent-runs/{r['id']}/graph-checkpoints?limit=50"+(('&before='+cursor) if cursor else '')
        page=api.call('GET',path);pages.append(page);cursor=page.get('nextCursor')
        if not cursor:break
    histories[str(r['id'])]=pages
api.close()
(out/'runtime-evidence.json').write_text(json.dumps(data,default=str,ensure_ascii=False,indent=2),encoding='utf-8')
(out/'checkpoint-history.json').write_text(json.dumps(histories,default=str,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({'runs':[{k:r[k] for k in ['id','status','error_code']} for r in data['runs']],
    'modelCalls':sum(r['physical_calls'] for r in data['models']),'verificationCalls':len(data['verificationAttempts']),
    'inputTokens':sum(r['input_tokens'] for r in data['usage']),'outputTokens':sum(r['output_tokens'] for r in data['usage']),
    'taskKeys':[r['task_def_key_'] for r in data['tasks']]},ensure_ascii=False))
