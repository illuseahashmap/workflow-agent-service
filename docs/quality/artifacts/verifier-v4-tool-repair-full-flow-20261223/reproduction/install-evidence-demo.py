"""Use supported platform APIs and repository installers, with private external state."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import httpx
import psycopg

root=Path(__file__).resolve().parent;repo=root/'evaluation-v2';out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'evidence-review-20261222')
repo=Path(os.environ.get('EVALUATION_REPO',str(repo)))
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222'
assert batch.replace('_','').isalnum()
s=json.loads((root/f'config/evidence-e2e-{batch}.json').read_text())
provider=json.loads((root/'config/answer.json').read_text(encoding='utf-8-sig'))
manifest=root/f'config/evidence-graph-manifest-{batch}.json'
folder=root/f'config/evidence-demo-{batch}';folder.mkdir(exist_ok=True)
config={'baseUrl':'http://127.0.0.1:18180','username':s['adminUsername'],'passwordEnv':'WORKFLOW_DEMO_ADMIN_PASSWORD',
        'model':provider['model'],'firstLineOwner':s['adminUsername'],'secondLineOwner':s['adminUsername'],'serviceOwner':s['adminUsername']}
with httpx.Client(timeout=5,trust_env=False) as c:
    for n in range(60):
        try:
            if c.get(config['baseUrl']+'/actuator/health').json().get('status')=='UP':break
        except (httpx.HTTPError,ValueError):pass
        time.sleep(2)
    else:raise SystemExit('Health never UP; inspect local startup evidence')
admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
with psycopg.connect(host='127.0.0.1',port=15433,dbname=s['businessDb'],user=admin['username'],password=admin['password']) as conn:
    version=conn.execute("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1").fetchone()[0]
    expected=max(int(p.name.split('__')[0][1:]) for p in (repo/'platform-migrations/src/main/resources/db/migration/platform').glob('V*__*.sql'))
    assert version==str(expected)
    print('New isolated business database migrated to V'+version,flush=True)
spec=importlib.util.spec_from_file_location('demo',repo/'scripts/demo/install-support-demo.py')
demo=importlib.util.module_from_spec(spec);spec.loader.exec_module(demo)
api=demo.Api(config)
try:
    api.call('POST','/auth/login',{'username':s['adminUsername'],'password':s['adminPassword']})
    provider_state=folder/'provider-state.json'
    if provider_state.exists():p=json.loads(provider_state.read_text())
    else:
        assert not api.call('GET','/agent-providers/enabled'),'New test deployment expected'
        p=api.call('POST','/agent-providers',{'code':'evidence_eval','name':'Evidence evaluation','type':'OPENAI_COMPATIBLE','baseUrl':provider['baseUrl'],'defaultModel':provider['model'],'credential':provider['apiKey'],'enabled':True})
        provider_state.write_text(json.dumps({'id':p['id']}),encoding='utf-8')
    config['providerId']=p['id']
    response=api.client.put('/agent-runtime/resources',headers={'X-XSRF-TOKEN':api.call('GET','/auth/csrf')},json={'resources':[{'key':'account:evidence-eval','maxCalls':2},{'key':'builtin:evidence-knowledge','maxCalls':2}],
        'bindings':[{'tenant':'default','kind':'PROVIDER','target':str(p['id']),'resource':'account:evidence-eval'},
                    {'tenant':'default','kind':'BUILTIN','target':'knowledge_search','resource':'builtin:evidence-knowledge'}]})
    response.raise_for_status()
    resources=api.client.get('/agent-runtime/resources');resources.raise_for_status()
    (out/'resource-bindings.json').write_text(json.dumps(resources.json(),indent=2),encoding='utf-8')
finally:api.close()
(folder/'native-demo.json').write_text(json.dumps(config,ensure_ascii=False,indent=2),encoding='utf-8')
graph={**config,'artifactDigest':json.loads(manifest.read_text())['artifact_digest']}
if '--tool-argument-repair' in sys.argv:
    graph['toolArgumentRepairVersion']=1
if '--verification-v3' in sys.argv or '--verification-v4' in sys.argv:
    graph.update(verificationVersion=4 if '--verification-v4' in sys.argv else 3, decisionContract=json.loads((repo/'docs/fixtures/demos/support-escalation-v1/decision-contract.json').read_text(encoding='utf-8')))
(folder/'graph-demo.json').write_text(json.dumps(graph,ensure_ascii=False,indent=2),encoding='utf-8')
env=dict(os.environ,PYTHONUTF8='1',WORKFLOW_DEMO_ADMIN_PASSWORD=s['adminPassword'])
path=out/'demo-execution.json';state=json.loads(path.read_text()) if path.exists() else {'steps':[]}
from datetime import datetime
def run(name,args):
    step={'name':name,'command':args,'startedAt':datetime.now().astimezone().isoformat()};state['steps'].append(step)
    path.write_text(json.dumps(state,indent=2),encoding='utf-8')
    log_path=out/(name+'.log')
    if log_path.exists():log_path=out/(name+'-'+str(len(state['steps']))+'.log')
    step['log']=log_path.name
    with log_path.open('x',encoding='utf-8') as f:p=subprocess.run(args,cwd=repo,env=env,stdout=f,stderr=subprocess.STDOUT)
    step.update(exitCode=p.returncode,finishedAt=datetime.now().astimezone().isoformat());path.write_text(json.dumps(state,indent=2),encoding='utf-8')
    print(name,p.returncode,flush=True)
    if p.returncode:raise SystemExit(p.returncode)
run('install-native',[sys.executable,'scripts/demo/install-support-demo.py','--config',str(folder/'native-demo.json'),'--state',str(folder/'native-demo-state.json')])
run('install-and-start-verified',[sys.executable,'scripts/demo/install-support-graph-demo.py','--config',str(folder/'graph-demo.json'),'--source-state',str(folder/'native-demo-state.json'),'--state',str(folder/'verified-state.json'),'--verification-manifest',str(manifest),'--start-cases'])
