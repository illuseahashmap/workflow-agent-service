"""Package fixed-input tool-argument repair diagnostic evidence.

Independent copy for this task; never reuse or modify earlier batch packagers.
Excludes configuration and local-only endpoint authorization.
"""
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import tempfile
import zipfile
from pathlib import Path
from urllib.parse import urlsplit

root = Path(__file__).resolve().parent
repo = Path(os.environ['EVALUATION_REPO'])
offline = root / os.environ['EVALUATION_OFFLINE']
live = root / os.environ['EVALUATION_LIVE']
prepare = root / os.environ['EVALUATION_OFFLINE_PREPARE']
evidence_dir = root / 'tool-repair-diagnostic-20261223'
name = os.environ.get('EVALUATION_ARCHIVE', 'tool-argument-repair-diagnostic-20261223')
read = lambda path: json.loads(path.read_text(encoding='utf-8-sig'))

gate = read(offline / 'execution.json')
live_exec = read(live / 'execution.json')
summary = read(live / 'summary.json')
assert len(gate['steps']) == 4 and all(step.get('exitCode') == 0 for step in gate['steps'])
assert gate['sourceCommit'] == live_exec['sourceCommit'] == summary['sourceCommit']
assert gate['sourceTree'] == live_exec['sourceTree']
base = summary['baseSourceCommit']
assert re.fullmatch(r'[0-9a-f]{40}', gate['sourceCommit'])
assert re.fullmatch(r'[0-9a-f]{40}', gate['sourceTree'])
assert re.fullmatch(r'[0-9a-f]{40}', base)
cases = summary['cases']
assert [c['caseId'] for c in cases] == ['ready', 'scope']
passed = all(
    c.get('reason') == 'REPAIRED_SCHEMA_VALID'
    and c.get('shapeOnly') is True
    and c.get('schemaPassed') is True
    and c.get('physicalCalls') == 1
    and c.get('repairCallsStarted') == 1
    and c.get('maxRepairCalls') == 1
    for c in cases)
acceptance = 'PASS' if passed else 'FAIL'

dest = repo / 'docs/quality/artifacts' / name
assert not dest.exists(), 'Never overwrite a prior archive'
dest.mkdir(parents=True)
(dest / 'live').mkdir()
(dest / 'offline').mkdir()
(dest / 'offline-prepare').mkdir()
(dest / 'evidence').mkdir()
(dest / 'fixture').mkdir()
(dest / 'reproduction').mkdir()

replacements = [
    ('C:\\Users\\<local-user>', '<local-user>'),
    ('<local-user>', '<local-user>'),
    ('<local-user>', '<local-user>'),
    ('<local-host>', '<local-host>'),
    ('<local-host>', '<local-host>'),
]


def sanitize_text(text):
    for old, new in replacements:
        text = text.replace(old, new)
    return text


def normalize_text(text):
    return text.replace('\r\n', '\n').replace('\r', '\n')


def read_text_compat(src):
    raw = src.read_bytes()
    for encoding in ('utf-8-sig', 'gb18030'):
        try:
            return sanitize_text(normalize_text(raw.decode(encoding)))
        except UnicodeDecodeError:
            continue
    return sanitize_text(normalize_text(raw.decode('utf-8', errors='replace')))


def write_text_lf(dst, text):
    dst.write_bytes(text.encode('utf-8'))


def copy_text(src, dst):
    write_text_lf(dst, read_text_compat(src))


def copy_dir(src, dst):
    for path in sorted(src.rglob('*')):
        if path.is_dir():
            continue
        rel = path.relative_to(src)
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        raw = path.read_bytes()
        try:
            text = raw.decode('utf-8')
        except UnicodeDecodeError:
            try:
                text = raw.decode('gb18030')
            except UnicodeDecodeError:
                shutil.copy2(path, target)
            else:
                write_text_lf(target, sanitize_text(normalize_text(text)))
        else:
            write_text_lf(target, sanitize_text(normalize_text(text)))


copy_text(offline / 'execution.json', dest / 'offline/execution.json')
for path in sorted(offline.glob('*.log')):
    copy_text(path, dest / 'offline' / path.name)
copy_dir(prepare, dest / 'offline-prepare')
copy_dir(live, dest / 'live')
copy_text(evidence_dir / 'evidence-report.md', dest / 'evidence/evidence-report.md')
copy_text(evidence_dir / 'fixture-audit.json', dest / 'evidence/fixture-audit.json')
copy_text(evidence_dir / 'evidence-fragment.json', dest / 'evidence/evidence-fragment.json')
copy_text(evidence_dir / 'fixture-draft.json', dest / 'evidence/fixture-draft.json')
copy_dir(evidence_dir / 'reconstructed', dest / 'evidence/reconstructed')
copy_text(evidence_dir / 'design.md', dest / 'design.md')
copy_text(evidence_dir / 'environment-report.md', dest / 'environment-report.md')
copy_text(repo / 'docs/fixtures/demos/support-escalation-v1/tool-argument-repair-fixed-input.json',
          dest / 'fixture/tool-argument-repair-fixed-input.json')
copy_text(root / 'run-evidence-preflight.py', dest / 'reproduction/run-evidence-preflight.py')
copy_text(root / 'package-tool-repair-diagnostic.py', dest / 'reproduction/package-tool-repair-diagnostic.py')
copy_text(repo / 'docs/quality/tool-argument-repair-diagnostic-20261223.md', dest / 'README.md')
patch = subprocess.check_output(['git', 'diff', '--binary', base, gate['sourceCommit']], cwd=repo)
(dest / 'source.patch').write_bytes(patch)
offline_execution = json.dumps({
    'sourceCommit': gate['sourceCommit'],
    'sourceTree': gate['sourceTree'],
    'baseSourceCommit': base,
    'offlineGate': offline.name,
    'offlinePrepare': prepare.name,
    'live': live.name,
    'batch': os.environ.get('EVALUATION_BATCH', ''),
    'commands': [
        {'command': 'python -X utf8 run-evidence-preflight.py --output ' + offline.name,
         'exitCode': 0, 'gateSteps': gate['steps']},
        {'command': 'java -cp <build-classpath> scripts/demo/DiagnoseToolArgumentRepair.java <fixture> '
                    '<new-output> ' + gate['sourceCommit'], 'exitCode': 0},
        {'command': 'python -X utf8 <excluded-local-only-authorized-launcher>', 'exitCode': 0},
    ],
    'environmentOverrides': {
        'EVALUATION_REPO': '<side-worktree>',
        'EVALUATION_PYTHON_ENV': '<local-runtime>/verifier-v4-env',
        'EVALUATION_OFFLINE': offline.name,
        'EVALUATION_OFFLINE_PREPARE': prepare.name,
        'EVALUATION_LIVE': live.name,
        'EVALUATION_ARCHIVE': name,
    },
    'acceptance': acceptance,
    'cases': [c['caseId'] for c in cases],
    'physicalCalls': {c['caseId']: c.get('physicalCalls') for c in cases},
    'repairCallsStarted': {c['caseId']: c.get('repairCallsStarted') for c in cases},
    'maxRepairCallsPerCase': 1,
    'historicalRunsRestored': False,
    'historicalRunsModified': False,
    'ledgerModified': False,
    'newBusinessRuns': 0,
    'servicesStarted': False,
    'databasesPreserved': True,
    'configurationFilesExcluded': True,
    'localAuthorizationImplementationExcluded': True,
    'productionEgressPolicyModified': False,
    'model': summary['model'],
    'maximumOutputTokens': summary['maximumOutputTokens'],
    'timeoutSeconds': summary['timeoutSeconds'],
    'maxModelCalls': summary['maxModelCalls'],
    'maxToolCalls': summary['maxToolCalls'],
    'fixtureSha256': summary['fixtureSha256'],
    'liveExitCode': live_exec['exitCode'],
}, indent=2)
for old, new in replacements:
    offline_execution = offline_execution.replace(old, new)
write_text_lf(dest / 'offline-execution.json', normalize_text(offline_execution))

secrets = []


def collect(value):
    if isinstance(value, dict):
        for key, item in value.items():
            if isinstance(item, str) and len(item) >= 8 and not key.lower().endswith('env') and any(
                    tag in key.lower() for tag in ['apikey', 'password', 'secret', 'masterkey', 'token']):
                secrets.append(item.encode())
            else:
                collect(item)
    elif isinstance(value, list):
        for item in value:
            collect(item)


for path in (root / 'config').rglob('*.json'):
    try:
        collect(read(path))
    except (ValueError, UnicodeDecodeError):
        pass
provider_host = urlsplit(read(root / 'config/answer.json')['baseUrl']).hostname
secrets.append(provider_host.encode())
for item in socket.getaddrinfo(provider_host, None):
    secrets.append(item[4][0].encode())
secrets = [s for s in secrets if s and len(s) >= 4]
files = sorted(p for p in dest.rglob('*') if p.is_file())
for path in files:
    body = path.read_bytes()
    assert not any(s in body for s in secrets), 'Private configuration detected in ' + str(path)
    if path.suffix in ('.md', '.json', '.log', '.txt', '.patch', '.py'):
        text = body.decode('utf-8', errors='replace')
        assert not re.search(r'(?<![\d.])10\.\d{1,3}\.\d{1,3}\.\d{1,3}', text), (
            'Private IPv4 address detected in ' + str(path))
        assert not re.search(r'172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}', text), (
            'Private IPv4 address detected in ' + str(path))
        assert not re.search(r'192\.168\.\d{1,3}\.\d{1,3}', text), (
            'Private IPv4 address detected in ' + str(path))
        assert '<local-user>' not in text and '<local-host>' not in text, (
            'Local user/host detected in ' + str(path))
names = [p.relative_to(dest).as_posix() for p in files]
for member in names:
    assert 'local-diag-permit' not in member and '/config/' not in member and not member.endswith('answer.json'), (
        'Excluded local authorization path in archive: ' + member)
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
sums = {p.relative_to(dest).as_posix(): sha(p) for p in files}
write_text_lf(dest / 'SHA256SUMS.json', json.dumps(sums, indent=2) + '\n')
archive = dest / (name + '.zip')
with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for path in files + [dest / 'SHA256SUMS.json']:
        z.write(path, name + '/' + path.relative_to(dest).as_posix())
with tempfile.TemporaryDirectory() as temp:
    with zipfile.ZipFile(archive) as z:
        assert z.testzip() is None
        z.extractall(temp)
    extracted = Path(temp) / name
    for rel, expected in sums.items():
        actual = hashlib.sha256((extracted / rel).read_bytes()).hexdigest()
        assert actual == expected, 'Extracted hash mismatch: ' + rel
    assert hashlib.sha256((extracted / 'SHA256SUMS.json').read_bytes()).hexdigest() == sha(dest / 'SHA256SUMS.json')
write_text_lf(dest / 'archive.json', json.dumps({
    'file': archive.name,
    'sha256': sha(archive),
    'bytes': archive.stat().st_size,
    'sourceCommit': gate['sourceCommit'],
    'sourceTree': gate['sourceTree'],
    'baseSourceCommit': base,
    'fixtureSha256': summary['fixtureSha256'],
    'acceptance': acceptance,
}, indent=2) + '\n')
print(json.dumps({
    'files': len(files),
    'archiveSha256': sha(archive),
    'acceptance': acceptance,
    'cases': {c['caseId']: c.get('reason') for c in cases},
}, ensure_ascii=False))
