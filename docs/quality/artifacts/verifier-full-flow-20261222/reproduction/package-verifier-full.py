"""Archive an allowlist of full-flow evidence; exclude local network authorization."""
import hashlib,json,shutil,socket,zipfile
from pathlib import Path
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
name='verifier-full-flow-20261222'
live=root/'verifier-full-live-20261222'
offline=root/'verifier-full-offline-20261222'
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
gate=read(offline/'execution.json')
result=read(live/'comparison.json')
assert gate['sourceCommit']==result['sourceCommit']
assert len(gate['steps'])==4 and all(s.get('exitCode')==0 for s in gate['steps'])
execution={'sourceCommit':result['sourceCommit'],'batch':'20261222c','commands':[
    {'command':'python run-evidence-preflight.py --output verifier-full-offline-20261222','exitCode':0},
    {'command':'python prepare-evidence-e2e.py --batch 20261222c --output verifier-full-live-20261222','exitCode':0},
    {'command':'python prepare-evidence-migration-role.py --batch 20261222c --output verifier-full-live-20261222','exitCode':0},
    {'command':'python <excluded-local-authorization-launcher> --backend-only','exitCode':0},
    {'command':'python install-evidence-demo.py --batch 20261222c --output verifier-full-live-20261222 --verification-v3','exitCodes':[1,0]},
    {'command':'python -X utf8 collect-bootstrap-live.py --batch 20261222c --output verifier-full-live-20261222 --read-only','exitCode':0},
    {'command':'python -X utf8 summarize-verifier-full.py','exitCode':0},
    {'command':'Stop verified test worker process tree and backend; redis-cli -h 127.0.0.1 -p 16380 shutdown save','exitCode':0}],
    'setupFailuresBeforeCases':['Local Popen wrapper incompatible with asyncio subclassing','Spring constructor annotation missing in local overlay','Local profile overrode placeholder egress properties; canonical properties explicitly set false','New database runtime DML grants needed with separate migration identity','Transient empty git stdout caused source-gate refusal; successful retry confirmed exact SHA'],
    'installerResume':'Windows atomic state replace failed before sending case-scope; database reconciliation found only ready/missing. Existing state skipped these and started remaining three exactly once.',
    'collectorInitialExitCode':1,'collectorInitialFailure':'Windows default GBK could not decode UTF-8 state; re-executed read-only collector with -X utf8; no model calls',
    'finalExitCode':0,'modelCaseRetries':0,'configurationFilesExcluded':True,'productionEgressPolicyModified':False,
    'localAuthorization':'Explicit local-only single endpoint authorization, TLS and connection-time DNS checks retained; implementation and destination excluded',
    'servicesStopped':True,'databasesPreserved':True}
(live/'execution.json').write_text(json.dumps(execution,indent=2),encoding='utf-8')
dest=repo/'docs/quality/artifacts'/name
assert not dest.exists(),'Never overwrite prior artifacts'
dest.mkdir()
(dest/'live').mkdir()
names=['deployment-provenance.json','resource-bindings.json','demo-execution.json','before-cleanup.json','runtime-evidence.json','checkpoint-history.json','model-request-shapes.json','comparison.json','execution.json']
for filename in names:shutil.copy2(live/filename,dest/'live'/filename)
for path in live.glob('install-*.log'):shutil.copy2(path,dest/'live'/path.name)
shutil.copytree(offline,dest/'offline')
shutil.copy2(repo/'docs/quality'/f'{name}.md',dest/'README.md')
repro=dest/'reproduction';repro.mkdir()
for filename in ['prepare-evidence-e2e.py','prepare-evidence-migration-role.py','start-evidence-services.py','install-evidence-demo.py','collect-bootstrap-live.py','run-evidence-preflight.py','summarize-verifier-full.py','inspect-verifier-full.py','package-verifier-full.py']:
    shutil.copy2(root/filename,repro/filename)
tests=['PlatformAdminBootstrapTest','PlatformAdminBootstrapRlsIntegrationTest','GraphPersistenceIntegrationTest','EvidenceVerificationTest','VerificationDecisionContractTest','VerificationQuoteContractTest','GraphWorkingMemoryTest','MemoryContextAssemblerTest','GraphLoopDetectorTest','KnowledgeGraphEvidenceBridgeTest','RunEvidenceSnapshotIntegrationTest','GraphCompletionFlowableIntegrationTest','AgentDefinitionServiceImplTest']
reports=dest/'test-reports';reports.mkdir()
counts=dict(tests=0,failures=0,errors=0,skipped=0)
for test in tests:
    paths=list(repo.glob('*/target/surefire-reports/TEST-*.'+test+'.xml'));assert len(paths)==1
    shutil.copy2(paths[0],reports/paths[0].name)
    attrs=ET.parse(paths[0]).getroot().attrib
    for key in counts:counts[key]+=int(attrs[key])
assert counts==dict(tests=75,failures=0,errors=0,skipped=0),counts
secrets=[]
def collect(value):
    if isinstance(value,dict):
        for key,item in value.items():
            if isinstance(item,str) and len(item)>=8 and not key.lower().endswith('env') and any(t in key.lower() for t in ['apikey','password','secret','masterkey','token']):secrets.append(item.encode())
            else:collect(item)
    elif isinstance(value,list):
        for item in value:collect(item)
for path in (root/'config').rglob('*.json'):collect(read(path))
host=urlsplit(read(root/'config/answer.json')['baseUrl']).hostname
secrets.extend([host.encode(),socket.gethostbyname(host).encode()])
files=sorted(p for p in dest.rglob('*') if p.is_file())
for path in files:
    assert not any(s in path.read_bytes() for s in secrets),'Private configuration detected in '+str(path)
    assert path.name not in ['ProviderEndpointValidator.java','run-full.py','answer.json']
sha=lambda path:hashlib.sha256(path.read_bytes()).hexdigest()
(dest/'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix():sha(p) for p in files},indent=2),encoding='utf-8')
archive=dest/(name+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for path in files+[dest/'SHA256SUMS.json']:z.write(path,name+'/'+path.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:assert z.testzip() is None
(dest/'archive.json').write_text(json.dumps({'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size},indent=2),encoding='utf-8')
print(json.dumps({'tests':counts,'files':len(files),'archiveSha256':sha(archive)}))
