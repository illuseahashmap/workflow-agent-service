"""Freeze v3 comparison; no local authorization implementation or configuration is copied."""
import hashlib,json,shutil,zipfile,socket
from pathlib import Path
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
name='verifier-unique-sources-20261222'
live=root/'verifier-unique-live-20261222'
offline=root/'verifier-unique-offline-20261222'
read=lambda path:json.loads(path.read_text(encoding='utf-8'))
gate=read(offline/'execution.json')
result=read(live/'comparison.json')
assert gate['sourceCommit']==result['sourceCommit']
assert len(gate['steps'])==4 and all(s.get('exitCode')==0 for s in gate['steps'])
assert result['physicalCalls']==2 and result['strictPass']==2 and result['budgetFailures']==0
dest=repo/'docs/quality/artifacts'/name
dest.mkdir(exist_ok=False)
shutil.copytree(live,dest/'live')
shutil.copytree(offline,dest/'offline')
shutil.copy2(repo/'docs/quality/verifier-unique-sources-20261222.md',dest/'README.md')
repro=dest/'reproduction'
repro.mkdir()
for filename in ['run-evidence-preflight.py','summarize-verifier-unique.py','package-verifier-unique.py']:
    shutil.copy2(root/filename,repro/filename)
shutil.copy2(repo/'scripts/demo/DiagnoseFixedVerifier.java',repro/'DiagnoseFixedVerifier.java')
tests=['PlatformAdminBootstrapTest','PlatformAdminBootstrapRlsIntegrationTest','GraphPersistenceIntegrationTest',
       'EvidenceVerificationTest','VerificationDecisionContractTest','VerificationQuoteContractTest','GraphWorkingMemoryTest',
       'MemoryContextAssemblerTest','GraphLoopDetectorTest','KnowledgeGraphEvidenceBridgeTest','RunEvidenceSnapshotIntegrationTest',
       'GraphCompletionFlowableIntegrationTest','AgentDefinitionServiceImplTest']
reports=dest/'test-reports'
reports.mkdir()
counts=dict(tests=0,failures=0,errors=0,skipped=0)
for test in tests:
    paths=list(repo.glob('*/target/surefire-reports/TEST-*.'+test+'.xml'))
    assert len(paths)==1
    shutil.copy2(paths[0],reports/paths[0].name)
    attrs=ET.parse(paths[0]).getroot().attrib
    for key in counts:counts[key]+=int(attrs[key])
assert counts==dict(tests=75,failures=0,errors=0,skipped=0),counts
secrets=[]
def collect(value):
    if isinstance(value,dict):
        for key,item in value.items():
            if isinstance(item,str) and len(item)>=8 and not key.lower().endswith('env') and any(t in key.lower() for t in ['apikey','password','secret','masterkey','token']):
                secrets.append(item.encode())
            else:collect(item)
    elif isinstance(value,list):
        for item in value:collect(item)
for path in (root/'config').rglob('*.json'):collect(json.loads(path.read_text(encoding='utf-8-sig')))
host=urlsplit(read(root/'config/answer.json')['baseUrl']).hostname
secrets.extend([host.encode(),socket.gethostbyname(host).encode()])
files=sorted(p for p in dest.rglob('*') if p.is_file())
for path in files:
    assert not any(s in path.read_bytes() for s in secrets), 'Private configuration detected in '+str(path)
    assert path.name not in ['ProviderEndpointValidator.java','run-local.py','answer.json']
sha=lambda path:hashlib.sha256(path.read_bytes()).hexdigest()
(dest/'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix():sha(p) for p in files},indent=2),encoding='utf-8')
archive=dest/(name+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for path in files+[dest/'SHA256SUMS.json']:z.write(path,name+'/'+path.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:assert z.testzip() is None
(dest/'archive.json').write_text(json.dumps({'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size},indent=2),encoding='utf-8')
print(json.dumps({'tests':counts,'files':len(files),'archiveSha256':sha(archive)}))
