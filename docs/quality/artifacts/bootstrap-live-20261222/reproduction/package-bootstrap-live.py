"""Archive bootstrap regression and the unmodified live evaluation evidence."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import zipfile
import xml.etree.ElementTree as ET
from datetime import datetime

root = Path(__file__).resolve().parent
repo = root / 'evaluation-v2'
name = 'bootstrap-live-20261222'
live = root / name
offline = root / 'bootstrap-evidence-offline-20261222'
source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=repo, text=True).strip()
gate = json.loads((offline / 'execution.json').read_text())
assert gate['sourceCommit'] == source
assert len(gate['steps']) == 4 and all(s.get('exitCode') == 0 for s in gate['steps'])
dest = repo / 'docs/quality/artifacts' / name
assert not (dest / 'SHA256SUMS.json').exists(), 'Do not overwrite a completed batch'
dest.mkdir(exist_ok=True)
for folder, target in [(live, dest / 'live'), (offline, dest / 'offline')]:
    shutil.copytree(folder, target, dirs_exist_ok=True)
scripts = dest / 'reproduction'
scripts.mkdir(exist_ok=True)
for script in ['run-bootstrap-regression.py', 'run-evidence-preflight.py', 'start-evidence-services.py', 'install-evidence-demo.py', 'collect-bootstrap-live.py', 'package-bootstrap-live.py']:
    shutil.copy2(root / script, scripts / script)
tests = ['PlatformAdminBootstrapTest', 'PlatformAdminBootstrapRlsIntegrationTest', 'GraphPersistenceIntegrationTest', 'EvidenceVerificationTest', 'GraphWorkingMemoryTest', 'MemoryContextAssemblerTest', 'KnowledgeGraphEvidenceBridgeTest', 'RunEvidenceSnapshotIntegrationTest', 'GraphCompletionFlowableIntegrationTest', 'AgentDefinitionServiceImplTest']
reports = dest / 'test-reports'
reports.mkdir(exist_ok=True)
counts = dict(tests=0, failures=0, errors=0, skipped=0)
for test in tests:
    matches = list(repo.glob('*/target/surefire-reports/TEST-*.' + test + '.xml'))
    assert len(matches) == 1, test
    shutil.copy2(matches[0], reports / matches[0].name)
    suite = ET.parse(matches[0]).getroot()
    for key in counts:
        counts[key] += int(suite.attrib[key])
assert counts == dict(tests=50, failures=0, errors=0, skipped=0), counts
data = json.loads((live / 'runtime-evidence.json').read_text(encoding='utf-8'))
assert len(data['runs']) == 5
summary = {
    'sourceCommit': source, 'caseCount': 5, 'strictPass': 0,
    'modelCalls': sum(m['physical_calls'] for m in data['models']),
    'successfulToolCalls': sum(t['status'] == 'SUCCEEDED' for t in data['tools']),
    'budgetFailures': sum(r['error_code'] == 'GRAPH_TOOL_BUDGET_EXHAUSTED' for r in data['runs']),
    'verificationAttempts': len(data['verificationAttempts']), 'verificationVerdicts': len(data['verificationVerdicts']),
    'falseAcceptRate': None, 'falseRejectRate': None, 'goldDisputes': 'NOT_EVALUATED',
    'inputTokens': sum(u['input_tokens'] for u in data['usage']),
    'outputTokens': sum(u['output_tokens'] for u in data['usage']),
    'manualCancellation': data['manualCancellation'], 'javaTests': counts,
    'environment': {'postgresql': '17.5', 'pgvector': '0.8.2', 'java': '25.0.5', 'python': '3.12', 'pythonDependencies': 'uv.lock frozen'},
    'model': 'deepseek/deepseek-v4-flash',
    'runElapsedSeconds': {str(r['id']): (datetime.fromisoformat(r['completed_at']) - datetime.fromisoformat(r['started_at'])).total_seconds() for r in data['runs']},
    'shutdown': 'Own Java, graph worker and Redis stopped after all five Runs terminal; databases preserved',
}
(dest / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
shutil.copy2(repo / 'docs/quality/bootstrap-fix-live-verification-20261222.md', dest / 'README.md')
secrets = []
secret_labels = {}
def collect(value):
    if isinstance(value, dict):
        for key, item in value.items():
            if isinstance(item, str) and len(item) >= 8 and not key.lower().endswith('env') and any(t in key.lower() for t in ['apikey', 'password', 'secret', 'masterkey', 'token']):
                secrets.append(item.encode())
                secret_labels[item.encode()] = key
            else:
                collect(item)
    elif isinstance(value, list):
        for item in value:
            collect(item)
for config in (root / 'config').rglob('*.json'):
    collect(json.loads(config.read_text(encoding='utf-8-sig')))
files = sorted(p for p in dest.rglob('*') if p.is_file())
for path in files:
    matches = [secret_labels[secret] for secret in secrets if secret in path.read_bytes()]
    assert not matches, 'Credential found: ' + str(path) + ' fields: ' + str(matches)
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
(dest / 'SHA256SUMS.json').write_text(json.dumps({p.relative_to(dest).as_posix(): sha(p) for p in files}, indent=2), encoding='utf-8')
archive = dest / (name + '.zip')
with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for path in files + [dest / 'SHA256SUMS.json']:
        z.write(path, name + '/' + path.relative_to(dest).as_posix())
with zipfile.ZipFile(archive) as z:
    assert z.testzip() is None
(dest / 'archive.json').write_text(json.dumps({'file': archive.name, 'sha256': sha(archive), 'bytes': archive.stat().st_size}, indent=2), encoding='utf-8')
print(json.dumps(summary, ensure_ascii=False))
