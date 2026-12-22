"""Freeze the paired live result and exact-byte provenance, without private configs."""
import hashlib,json,shutil,subprocess,zipfile
from pathlib import Path
import xml.etree.ElementTree as ET
root=Path(__file__).resolve().parent;repo=root/'evaluation-v2';name='tool-context-live-20261222'
live=root/name;offline=root/'tool-context-offline-20261222'
gate=json.loads((offline/'execution.json').read_text())
comparison=json.loads((live/'comparison.json').read_text(encoding='utf-8'))
assert gate['sourceCommit']==comparison['sourceCommit']
assert len(gate['steps'])==4 and all(x.get('exitCode')==0 for x in gate['steps'])
assert 'BUILD SUCCESS' in (live/'followup-tests.log').read_text(encoding='utf-8')
execution={'liveSourceCommit':comparison['sourceCommit'],'followupSourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip(),
    'commands':[
        {'command':'python prepare-evidence-e2e.py --batch 20261222b --output '+name,'exitCode':0},
        {'command':'python prepare-evidence-migration-role.py --batch 20261222b --output '+name+' --before-start','exitCode':0},
        {'command':'python start-evidence-services.py --batch 20261222b --output '+name+' --separate-migrations','exitCode':0},
        {'command':'python install-evidence-demo.py --batch 20261222b --output '+name,'exitCode':0},
        {'command':'python collect-bootstrap-live.py --batch 20261222b --output '+name+' --read-only','exitCode':0},
        {'command':'python summarize-tool-context.py','exitCode':0},
        {'command':'mvnw.cmd -pl agent-engine -am checkstyle:check@verify-java-conventions test -Dtest=MemoryContextAssemblerTest,GraphLoopDetectorTest -Dsurefire.failIfNoSpecifiedTests=false','exitCode':0},
        {'command':'Stop verified evaluation worker and backend; redis-cli -p 16380 shutdown save','exitCode':0}],
    'initialShellInvocation':{'exitCode':1,'reason':'PowerShell split an unquoted Maven property; no tests or model calls executed; corrected by quoting'},
    'followupChange':'Stable READ_PAGE JSON key order only; no second live run',
    'noRetries':True,'configurationFilesExcluded':True}
(live/'execution.json').write_text(json.dumps(execution,indent=2),encoding='utf-8')
dest=repo/'docs/quality/artifacts'/name;dest.mkdir(exist_ok=False)
shutil.copytree(live,dest/'live');shutil.copytree(offline,dest/'offline')
shutil.copy2(repo/'docs/quality/tool-context-live-comparison-20261222.md',dest/'README.md')
scripts=dest/'reproduction';scripts.mkdir()
for script in ['prepare-evidence-e2e.py','prepare-evidence-migration-role.py','start-evidence-services.py','install-evidence-demo.py','collect-bootstrap-live.py','run-evidence-preflight.py','summarize-tool-context.py','package-tool-context.py']:
    shutil.copy2(root/script,scripts/script)
tests=['PlatformAdminBootstrapTest','PlatformAdminBootstrapRlsIntegrationTest','GraphPersistenceIntegrationTest','EvidenceVerificationTest','GraphWorkingMemoryTest','MemoryContextAssemblerTest','GraphLoopDetectorTest','KnowledgeGraphEvidenceBridgeTest','RunEvidenceSnapshotIntegrationTest','GraphCompletionFlowableIntegrationTest','AgentDefinitionServiceImplTest']
reports=dest/'test-reports';reports.mkdir();counts=dict(tests=0,failures=0,errors=0,skipped=0)
for test in tests:
    paths=list(repo.glob('*/target/surefire-reports/TEST-*.'+test+'.xml'));assert len(paths)==1
    shutil.copy2(paths[0],reports/paths[0].name)
    attrs=ET.parse(paths[0]).getroot().attrib
    for key in counts:counts[key]+=int(attrs[key])
assert counts==dict(tests=61,failures=0,errors=0,skipped=0),counts
secrets=[]
def collect(v):
    if isinstance(v,dict):
        for k,x in v.items():
            if isinstance(x,str) and len(x)>=8 and not k.lower().endswith('env') and any(t in k.lower() for t in ['apikey','password','secret','masterkey','token']):secrets.append(x.encode())
            else:collect(x)
    elif isinstance(v,list):
        for x in v:collect(x)
for p in (root/'config').rglob('*.json'):collect(json.loads(p.read_text(encoding='utf-8-sig')))
files=sorted(p for p in dest.rglob('*') if p.is_file())
for p in files:assert not any(s in p.read_bytes() for s in secrets),'Credential found in '+str(p)
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
(dest/'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix():sha(p) for p in files},indent=2),encoding='utf-8')
archive=dest/(name+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for p in files+[dest/'SHA256SUMS.json']:z.write(p,name+'/'+p.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:assert z.testzip() is None
(dest/'archive.json').write_text(json.dumps({'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size},indent=2),encoding='utf-8')
print(json.dumps({'tests':counts,'files':len(files),'archiveSha256':sha(archive)}))
