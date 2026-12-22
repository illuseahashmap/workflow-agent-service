"""Read-only diagnosis of the actual startup blocker, never seed business records."""
import json
from pathlib import Path
import psycopg
from psycopg.rows import dict_row
root=Path(__file__).resolve().parent
s=json.loads((root/'config/evidence-e2e-20261222.json').read_text())
admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
def connect(user,password):return psycopg.connect(host='127.0.0.1',port=15433,dbname=s['businessDb'],user=user,password=password,row_factory=dict_row)
with connect(admin['username'],admin['password']) as conn:
    conn.execute('SET TRANSACTION READ ONLY')
    migrations=conn.execute('SELECT version,description,success FROM flyway_schema_history ORDER BY installed_rank').fetchall()
    tenant=conn.execute("SELECT tenant_code,enabled FROM workflow_tenant WHERE tenant_code='default'").fetchall()
    role=conn.execute('SELECT rolsuper,rolbypassrls FROM pg_roles WHERE rolname=%s',(s['businessUser'],)).fetchone()
    counts={t:conn.execute('SELECT count(*) AS n FROM '+t).fetchone()['n'] for t in ['agent_run','agent_graph_verification_attempt','agent_graph_verification_verdict','auth_user']}
with connect(s['businessUser'],s['businessPassword']) as conn:
    conn.execute('SET TRANSACTION READ ONLY')
    hidden=conn.execute("SELECT tenant_code,enabled FROM workflow_tenant WHERE tenant_code='default'").fetchall()
    conn.execute("SELECT set_config('app.system_worker','true',true)")
    visible=conn.execute("SELECT tenant_code,enabled FROM workflow_tenant WHERE tenant_code='default'").fetchall()
    conn.rollback()
assert tenant and not hidden and visible==tenant and not role['rolsuper'] and not role['rolbypassrls']
report={'status':'BLOCKED','stage':'PlatformAdminBootstrap','sourceCommit':'2d65f68','migrations':migrations,
    'defaultTenantExists':tenant,'runtimeRole':role,'runtimeWithoutContext':hidden,'runtimeTrustedContextReadOnly':visible,
    'businessRecordCounts':counts,'liveModelCalls':0,'liveCasesExecuted':0,
    'startupSequenceFix':'PASS: platform V89 migrates before Flowable engine startup with baseline=false',
    'firstBootIssue':'Restricted runtime user cannot seed later migrations due to RLS; separated migration identity as documented, kept runtime restrictions.',
    'blockingIssue':'PlatformAdminBootstrap.run is transactional but does not establish trusted context before tenant lookup and administrator creation; deny-by-default RLS hides existing tenant.',
    'recommendedFix':'Establish the reviewed trusted bootstrap context before the transaction borrows a connection; test fresh database with non-superuser/no-BYPASSRLS runtime. Do not merely wrap a query after the transaction has already obtained a connection.',
    'liveMatrix':{k:'NOT_RUN' for k in ['ready','missing','scope','unknown','injection','wrong_service_commitment','ignored_deadline','document_injection','budget_denied','revocation','checkpoint_idempotency']},
    'falseAcceptRate':None,'falseRejectRate':None,'rateReason':'No real candidate reached verification; zero denominators, not 0% error.',
    'pgVersion':'17.5 (not PostgreSQL 18 validation)','newEmbeddings':0,'holdoutExecuted':False}
(root/'evidence-review-20261222/startup-diagnosis.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps({k:report[k] for k in ['status','defaultTenantExists','runtimeRole','runtimeWithoutContext','runtimeTrustedContextReadOnly','businessRecordCounts']},ensure_ascii=False))
