import json,os,subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parent;repo=root/'evaluation-v2';out=root/'bootstrap-live-20261222';out.mkdir(exist_ok=False)
cfg=json.loads((root/'config/evaluation-v2-database.json').read_text());assert cfg['purpose']=='ISOLATED_EVALUATION_SERVER'
env=dict(os.environ,PYTHONUTF8='1',JAVA_HOME=str(root/'runtime/jdk25.0.5_1'),WORKFLOW_TEST_DATABASE_URL=cfg['jdbcUrl'],WORKFLOW_TEST_DATABASE_USER=cfg['username'],WORKFLOW_TEST_DATABASE_PASSWORD=cfg['password'])
env['PATH']=env['JAVA_HOME']+'/bin;'+env['PATH']
steps=[]
for name,args in [('regression',[str(repo/'mvnw.cmd'),'-pl','workflow-boot','-am','checkstyle:check@verify-java-conventions','test','-Dtest=PlatformAdminBootstrapTest,PlatformAdminBootstrapRlsIntegrationTest','-Dsurefire.failIfNoSpecifiedTests=false']),('package',[str(repo/'mvnw.cmd'),'-pl','workflow-boot','-am','-DskipTests','package'])]:
    with (out/(name+'.log')).open('w',encoding='utf-8') as f:r=subprocess.run(args,cwd=repo,env=env,stdout=f,stderr=subprocess.STDOUT)
    steps.append({'name':name,'command':args,'exitCode':r.returncode});(out/'execution.json').write_text(json.dumps(steps,indent=2),encoding='utf-8')
    print(name,r.returncode,flush=True)
    if r.returncode:raise SystemExit(r.returncode)
