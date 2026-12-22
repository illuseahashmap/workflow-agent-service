"""One-shot fixed-candidate diagnosis using production verifier and provider classes."""
import json
import subprocess
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
gate=json.loads((root/'verifier-contract-offline-20261222b/execution.json').read_text())
assert len(gate['steps'])==4 and all(s.get('exitCode')==0 for s in gate['steps']), 'Offline gates incomplete'
source=subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
changed=subprocess.check_output(['git','diff','--name-only',gate['sourceCommit'],source],cwd=repo,text=True).splitlines()
assert set(changed) <= {'scripts/demo/DiagnoseFixedVerifier.java'}, 'Production classes changed after offline gates'
report=repo/'workflow-boot/target/surefire-reports/TEST-io.github.illuseahashmap.workflow.agent.graph.KnowledgeGraphEvidenceBridgeTest.xml'
cp=next(p.attrib['value'] for p in ET.parse(report).getroot().find('properties') if p.attrib['name']=='java.class.path')
output=root/(sys.argv[1] if len(sys.argv)>1 else 'verifier-fixed-live-20261222')
assert not output.exists(), 'Never overwrite or retry a live diagnosis'
command=[str(root/'runtime/jdk25.0.5_1/bin/java.exe'),'-cp',cp,
         str(repo/'scripts/demo/DiagnoseFixedVerifier.java'),str(root/'verifier-fixed-input-20261222.json'),
         str(repo/'docs/fixtures/demos/support-escalation-v1/decision-contract.json'),str(output),source,
         str(root/'config/answer.json'),'--live']
result=subprocess.run(command,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding='utf-8',errors='replace')
if output.exists():
    (output/'execution.log').write_text(result.stdout,encoding='utf-8')
    safe_command=command.copy()
    safe_command[2]='<Surefire java.class.path>'
    (output/'execution.json').write_text(json.dumps({'sourceCommit':source,'offlineSourceCommit':gate['sourceCommit'], 'changesSinceOffline':changed,
        'command':safe_command,'exitCode':result.returncode,
        'versions':{'java':'25.0.5+1','postgresql':'17.5','pgvector':'0.8.2'},
        'scope':'Fixed synthetic candidates only; no Run/Flowable mutations; one verifier call per candidate',
        'configurationExcluded':True},indent=2),encoding='utf-8')
print(result.stdout)
print('Exit code:',result.returncode)
raise SystemExit(result.returncode)
