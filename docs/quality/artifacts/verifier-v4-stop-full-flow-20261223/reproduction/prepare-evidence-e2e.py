"""Create a new isolated deployment; preserve all prior evaluation databases."""
import base64
import json
from pathlib import Path
import secrets
import os
import sys
import httpx
import psycopg
from psycopg import sql
from psycopg.conninfo import make_conninfo
from workflow_agent_runtime.postgres import initialize_checkpoint_store
from workflow_agent_runtime.artifact import build

root=Path(__file__).resolve().parent
repo=Path(os.environ.get('EVALUATION_REPO',str(root/'evaluation-v2')))
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222'
assert batch.replace('_','').isalnum()
path=root/f'config/evidence-e2e-{batch}.json'
assert not path.exists(), 'Do not overwrite deployment identity'
admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
assert admin['purpose']=='ISOLATED_EVALUATION_SERVER'
assert admin['jdbcUrl']=='jdbc:postgresql://127.0.0.1:15433/postgres'
provider=json.loads((root/'config/answer.json').read_text(encoding='utf-8-sig'))
with httpx.Client(timeout=90,follow_redirects=False) as client:
    response=client.get(provider['baseUrl'].rstrip('/')+'/model/info',headers={'Authorization':'Bearer '+provider['apiKey']})
    response.raise_for_status()
    info=next(m['model_info'] for m in response.json()['data'] if m['model_name']==provider['model'])
assert info['max_input_tokens']>=1000000 and info['max_output_tokens']>=8192
cfg={'businessDb':f'evidence_business_{batch}','checkpointDb':f'evidence_graph_{batch}',
     'adminUsername':'evaluation_admin','adminPassword':secrets.token_hex(24),
     'masterKey':base64.b64encode(secrets.token_bytes(32)).decode(),'tokenSecret':secrets.token_hex(32),
     'graphToken':secrets.token_hex(32),'historyToken':secrets.token_hex(32)}
for kind in ('business','checkpoint','worker','reader'):
    cfg[kind+'User']='evidence_'+kind+'_'+batch;cfg[kind+'Password']=secrets.token_hex(24)
def connect(db):return psycopg.connect(host='127.0.0.1',port=15433,dbname=db,user=admin['username'],password=admin['password'],autocommit=True)
with connect('postgres') as conn:
    for kind in ('business','checkpoint','worker','reader'):
        assert not conn.execute('SELECT 1 FROM pg_roles WHERE rolname=%s',(cfg[kind+'User'],)).fetchone()
    for kind in ('business','checkpoint'):
        assert not conn.execute('SELECT 1 FROM pg_database WHERE datname=%s',(cfg[kind+'Db'],)).fetchone()
    path.write_text(json.dumps(cfg,indent=2),encoding='utf-8')
    for kind in ('business','checkpoint','worker','reader'):
        conn.execute(sql.SQL('CREATE ROLE {} LOGIN PASSWORD {} NOSUPERUSER NOCREATEDB NOCREATEROLE').format(sql.Identifier(cfg[kind+'User']),sql.Literal(cfg[kind+'Password'])))
    for kind in ('business','checkpoint'):
        conn.execute(sql.SQL('CREATE DATABASE {} OWNER {}').format(sql.Identifier(cfg[kind+'Db']),sql.Identifier(cfg[kind+'User'])))
        conn.execute(sql.SQL('REVOKE CONNECT ON DATABASE {} FROM PUBLIC').format(sql.Identifier(cfg[kind+'Db'])))
initialize_checkpoint_store(make_conninfo(host='127.0.0.1',port=15433,dbname=cfg['checkpointDb'],user=cfg['checkpointUser'],password=cfg['checkpointPassword']))
with connect(cfg['checkpointDb']) as conn:
    for kind,permissions in [('worker','SELECT,INSERT,UPDATE,DELETE'),('reader','SELECT')]:
        role=sql.Identifier(cfg[kind+'User'])
        conn.execute(sql.SQL('GRANT CONNECT ON DATABASE {} TO {}').format(sql.Identifier(cfg['checkpointDb']),role))
        conn.execute(sql.SQL('GRANT USAGE ON SCHEMA public TO {}').format(role))
        conn.execute(sql.SQL('GRANT '+permissions+' ON ALL TABLES IN SCHEMA public TO {}').format(role))
        conn.execute(sql.SQL('GRANT USAGE,SELECT ON ALL SEQUENCES IN SCHEMA public TO {}').format(role))
models={provider['model']:{'context_tokens':1000000,'output_tokens':8192,'verified_configuration':True}}
manifest=build(repo/'agent-runtime-langgraph',models)
(root/f'config/evidence-graph-manifest-{batch}.json').write_text(json.dumps(manifest,indent=2),encoding='utf-8')
out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'evidence-review-20261222')
out.mkdir(exist_ok=True)
(out/'deployment-provenance.json').write_text(json.dumps({'model':provider['model'],'gatewayReportedLimits':{k:info[k] for k in ('max_input_tokens','max_output_tokens')},'artifact':manifest,'databases':[cfg['businessDb'],cfg['checkpointDb']],'postgres':'17.5','outputCap':8192},indent=2),encoding='utf-8')
print('New databases and restricted checkpoint roles ready; reviewed artifact:',manifest['artifact_digest'])
