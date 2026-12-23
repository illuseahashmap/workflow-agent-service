"""Run the repository's mandatory offline gates on the isolated test server."""
import json
import os
from pathlib import Path
import subprocess
import sys
from datetime import datetime

root=Path(__file__).resolve().parent
repo=Path(os.environ.get('EVALUATION_REPO',str(root/'evaluation-v2')))
python_env=Path(os.environ.get('EVALUATION_PYTHON_ENV',str(root/'runtime/evaluation-v2-env')))
out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'evidence-review-20261222')
out.mkdir(exist_ok=False)
cfg=json.loads((root/'config/evaluation-v2-database.json').read_text())
assert cfg['purpose']=='ISOLATED_EVALUATION_SERVER'
assert cfg['jdbcUrl']=='jdbc:postgresql://127.0.0.1:15433/postgres'
env=dict(os.environ,PYTHONUTF8='1',JAVA_HOME=str(root/'runtime/jdk25.0.5_1'),
    UV_PROJECT_ENVIRONMENT=str(python_env),UV_CACHE_DIR=str(root/'runtime/uv-cache'),
    WORKFLOW_LANGGRAPH_JDBC_URL=cfg['jdbcUrl'],WORKFLOW_LANGGRAPH_JDBC_USER=cfg['username'],WORKFLOW_LANGGRAPH_JDBC_PASSWORD=cfg['password'])
env['PATH']=str(root/'runtime/jdk25.0.5_1/bin')+os.pathsep+env['PATH']
def git_identity(args):
    for _ in range(3):
        value=subprocess.check_output(['git',*args],cwd=repo,text=True).strip()
        if len(value)==40 and all(c in '0123456789abcdef' for c in value):return value
    raise RuntimeError('Git did not return a valid source identity')

state={'sourceCommit':git_identity(['rev-parse','HEAD']),
       'sourceTree':git_identity(['write-tree']),'steps':[]}
def run(name,args):
    step={'name':name,'command':args,'startedAt':datetime.now().astimezone().isoformat()}
    state['steps'].append(step)
    (out/'execution.json').write_text(json.dumps(state,indent=2),encoding='utf-8')
    with (out/(name+'.log')).open('w',encoding='utf-8') as log:
        p=subprocess.run(args,cwd=repo,env=env,stdout=log,stderr=subprocess.STDOUT)
    step.update(exitCode=p.returncode,finishedAt=datetime.now().astimezone().isoformat())
    (out/'execution.json').write_text(json.dumps(state,indent=2),encoding='utf-8')
    print(name,p.returncode,flush=True)
    if p.returncode:raise SystemExit(p.returncode)
run('dependencies',[str(root/'runtime/python/Scripts/uv.exe'),'sync','--project','agent-runtime-langgraph','--frozen'])
run('offline-java',[str(python_env/'Scripts/python.exe'),'scripts/demo/check-evidence-verification.py'])
run('offline-python',[str(python_env/'Scripts/python.exe'),'-m','pytest','-q','agent-runtime-langgraph/tests/test_graph.py','agent-runtime-langgraph/tests/test_memory_v2.py','agent-runtime-langgraph/tests/test_http_gateway.py'])
run('backend-package',[str(repo/'mvnw.cmd'),'-pl','workflow-boot','-am','-DskipTests','package'])
