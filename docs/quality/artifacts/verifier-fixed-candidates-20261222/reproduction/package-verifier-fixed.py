"""Archive fixed diagnostic evidence without rewriting any previous evaluation."""
import hashlib
import json
import shutil
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
name='verifier-fixed-candidates-20261222'
dest=repo/'docs/quality/artifacts'/name
dest.mkdir(exist_ok=False)
for source,target in [('verifier-contract-offline-20261222','offline-initial-failure'),
                      ('verifier-contract-offline-20261222b','offline'),
                      ('verifier-fixed-live-20261222','initial-attempt'),
                      ('verifier-fixed-preflight-20261222','invalid-shell-prepare'),
                      ('verifier-fixed-egress-20261222','egress-check')]:
    shutil.copytree(root/source,dest/target)
gate=json.loads((dest/'offline/execution.json').read_text())
assert len(gate['steps'])==4 and all(x.get('exitCode')==0 for x in gate['steps'])
diagnosis=json.loads((dest/'egress-check/summary.json').read_text())
assert len(diagnosis['cases'])==2 and all(c['errorCode']=='PROVIDER_PRIVATE_ENDPOINT_REJECTED' and c['physicalCalls']==0 for c in diagnosis['cases'])
assert diagnosis['exitCode']==1
reproduction=dest/'reproduction'
reproduction.mkdir()
for script in ['run-evidence-preflight.py','export-verifier-fixed.py','run-verifier-fixed.py','package-verifier-fixed.py']:
    shutil.copy2(root/script,reproduction/script)
shutil.copy2(repo/'scripts/demo/DiagnoseFixedVerifier.java',reproduction/'DiagnoseFixedVerifier.java')
shutil.copy2(repo/'docs/quality/verifier-fixed-candidates-20261222.md',dest/'README.md')
tests=['PlatformAdminBootstrapTest','PlatformAdminBootstrapRlsIntegrationTest','GraphPersistenceIntegrationTest',
       'EvidenceVerificationTest','VerificationDecisionContractTest','GraphWorkingMemoryTest','MemoryContextAssemblerTest',
       'GraphLoopDetectorTest','KnowledgeGraphEvidenceBridgeTest','RunEvidenceSnapshotIntegrationTest',
       'GraphCompletionFlowableIntegrationTest','AgentDefinitionServiceImplTest']
reports=dest/'test-reports'
reports.mkdir()
counts=dict(tests=0,failures=0,errors=0,skipped=0)
for test in tests:
    paths=list(repo.glob('*/target/surefire-reports/TEST-*.'+test+'.xml'))
    assert len(paths)==1
    shutil.copy2(paths[0],reports/paths[0].name)
    attrs=ET.parse(paths[0]).getroot().attrib
    for key in counts: counts[key]+=int(attrs[key])
assert counts==dict(tests=68,failures=0,errors=0,skipped=0),counts
secrets=[]
def collect(value):
    if isinstance(value,dict):
        for key,item in value.items():
            if isinstance(item,str) and len(item)>=8 and not key.lower().endswith('env') and any(t in key.lower() for t in ['apikey','password','secret','masterkey','token']):
                secrets.append(item.encode())
            else:collect(item)
    elif isinstance(value,list):
        for item in value:collect(item)
for path in (root/'config').rglob('*.json'):
    collect(json.loads(path.read_text(encoding='utf-8-sig')))
files=sorted(p for p in dest.rglob('*') if p.is_file())
for path in files:
    assert not any(secret in path.read_bytes() for secret in secrets), 'Credential detected: '+str(path)
sha=lambda path:hashlib.sha256(path.read_bytes()).hexdigest()
(dest/'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix():sha(p) for p in files},indent=2),encoding='utf-8')
archive=dest/(name+'.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
    for path in files+[dest/'SHA256SUMS.json']:z.write(path,name+'/'+path.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:assert z.testzip() is None
(dest/'archive.json').write_text(json.dumps({'file':archive.name,'sha256':sha(archive),'bytes':archive.stat().st_size},indent=2),encoding='utf-8')
print(json.dumps({'tests':counts,'files':len(files),'archiveSha256':sha(archive)}))
