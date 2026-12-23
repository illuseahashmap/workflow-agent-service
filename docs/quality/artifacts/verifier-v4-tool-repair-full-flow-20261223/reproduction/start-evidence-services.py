"""Launch loopback-only test services with credentials passed only via environment."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
from psycopg.conninfo import make_conninfo

root=Path(__file__).resolve().parent
repo=Path(os.environ.get('EVALUATION_REPO',str(root/'evaluation-v2')))
python_env=Path(os.environ.get('EVALUATION_PYTHON_ENV',str(root/'runtime/evaluation-v2-env')))
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222'
assert batch.replace('_','').isalnum()
s=json.loads((root/f'config/evidence-e2e-{batch}.json').read_text())
manifest=root/f'config/evidence-graph-manifest-{batch}.json'
digest=json.loads(manifest.read_text())['artifact_digest']
out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'evidence-review-20261222')
backend_only='--backend-only' in sys.argv
for port in ((18180,) if backend_only else (18180,16380,18091)):
    with socket.socket() as sock:sock.bind(('127.0.0.1',port))
base=dict(os.environ,PYTHONUTF8='1')
java=dict(base,SPRING_PROFILES_ACTIVE='local',SERVER_ADDRESS='127.0.0.1',SERVER_PORT='18180',
    WORKFLOW_DB_URL='jdbc:postgresql://127.0.0.1:15433/'+s['businessDb'],WORKFLOW_DB_USERNAME=s['businessUser'],WORKFLOW_DB_PASSWORD=s['businessPassword'],
    WORKFLOW_MASTER_KEY_BASE64=s['masterKey'],WORKFLOW_AUTH_TOKEN_SECRET=s['tokenSecret'],
    WORKFLOW_BOOTSTRAP_ADMIN_ENABLED='true',WORKFLOW_BOOTSTRAP_ADMIN_USERNAME=s['adminUsername'],WORKFLOW_BOOTSTRAP_ADMIN_PASSWORD=s['adminPassword'],
    WORKFLOW_SELF_REGISTRATION_ENABLED='false',WORKFLOW_AUTH_COOKIE_SECURE='false',
    SPRING_DATA_REDIS_HOST='127.0.0.1',SPRING_DATA_REDIS_PORT='16380',MANAGEMENT_HEALTH_REDIS_ENABLED='false',
    WORKFLOW_AGENT_PROVIDER_ALLOW_PRIVATE_NETWORKS='false',WORKFLOW_AGENT_PROVIDER_ALLOW_HTTP='false',
    WORKFLOW_KNOWLEDGE_VECTOR_ENABLED='false',WORKFLOW_KNOWLEDGE_INGESTION_ENABLED='true',WORKFLOW_KNOWLEDGE_RETRIEVAL_ENABLED='true',
    WORKFLOW_KNOWLEDGE_RETRIEVAL_ADJACENT_ENABLED='true',SPRING_FLYWAY_BASELINE_ON_MIGRATE='false',
    WORKFLOW_GRAPH_ENABLED='true',WORKFLOW_GRAPH_WORKER_TOKEN=s['graphToken'],WORKFLOW_GRAPH_ARTIFACT_DIGEST=digest,
    GRAPH_MEMORY_MANIFEST=str(manifest),WORKFLOW_GRAPH_LOOPBACK_HTTP='true',
    WORKFLOW_GRAPH_HISTORY_URL='http://127.0.0.1:18091',WORKFLOW_GRAPH_HISTORY_TOKEN=s['historyToken'])
if backend_only or '--separate-migrations' in sys.argv:
    admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
    java.update(WORKFLOW_MIGRATION_DB_URL=java['WORKFLOW_DB_URL'],WORKFLOW_MIGRATION_DB_USERNAME=admin['username'],WORKFLOW_MIGRATION_DB_PASSWORD=admin['password'])
def dsn(kind):return make_conninfo(host='127.0.0.1',port=15433,dbname=s['checkpointDb'],user=s[kind+'User'],password=s[kind+'Password'])
worker=dict(base,GRAPH_GATEWAY_URL='http://127.0.0.1:18180',GRAPH_WORKER_TOKEN=s['graphToken'],GRAPH_ARTIFACT_DIGEST=digest,
    GRAPH_MEMORY_MANIFEST=str(manifest),GRAPH_LOOPBACK_HTTP='true',GRAPH_WORKER_ID='evidence-worker-20261222',GRAPH_WORKER_SLOTS='2',
    WORKFLOW_LANGGRAPH_CHECKPOINT_DSN=dsn('worker'),GRAPH_HISTORY_PORT='18091',GRAPH_HISTORY_HOST='127.0.0.1',
    GRAPH_HISTORY_DSN=dsn('reader'),GRAPH_HISTORY_TOKEN=s['historyToken'])
redis_dir=root/f'data/evidence-redis-{batch}'
if not backend_only:redis_dir.mkdir(exist_ok='--resume-deployment' in sys.argv)
pids=json.loads((out/'service-pids.json').read_text()) if backend_only else {}
def start(name,args,env):
    with (out/(name+'.out.log')).open('wb') as stdout,(out/(name+'.err.log')).open('wb') as stderr:
        p=subprocess.Popen(args,cwd=root,env=env,stdout=stdout,stderr=stderr,creationflags=subprocess.CREATE_NO_WINDOW)
    pids[name]=p.pid
if not backend_only:start('redis',[str(root/'runtime/redis/redis-server.exe'),'--bind','127.0.0.1','--port','16380','--appendonly','yes','--dir',str(redis_dir)],base)
start('backend',[str(root/'runtime/jdk25.0.5_1/bin/java.exe'),'-Xms256m','-Xmx1536m','-jar',str(repo/'workflow-boot/target/workflow-boot-0.1.0-SNAPSHOT.jar')],java)
if not backend_only:start('worker',[str(python_env/'Scripts/python.exe'),'-m','workflow_agent_runtime'],worker)
(out/'service-pids.json').write_text(json.dumps(pids,indent=2),encoding='utf-8')
print(json.dumps(pids))
