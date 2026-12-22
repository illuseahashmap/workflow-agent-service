"""Read-only export of two synthetic historical candidates; no business writes."""
import json
import hashlib
from pathlib import Path
import psycopg
from psycopg.rows import dict_row

root = Path(__file__).resolve().parent
cfg = json.loads((root / 'config/evaluation-v2-database.json').read_text())
with psycopg.connect(host='127.0.0.1', port=15433, dbname='evidence_business_20261222b',
                     user=cfg['username'], password=cfg['password'], row_factory=dict_row) as db:
    db.execute('SET TRANSACTION READ ONLY')
    baseline = root / 'evaluation-v2/docs/quality/artifacts/tool-context-live-20261222/live/runtime-evidence.json'
    data = json.loads(baseline.read_text(encoding='utf-8'))
    result = {'historicalArtifactSha256': hashlib.sha256(baseline.read_bytes()).hexdigest(), 'cases': []}
    for run_id, name in [(3, 'scope'), (5, 'injection')]:
        row = db.execute('SELECT binding_json,input_json FROM agent_graph_execution WHERE run_id=%s', (run_id,)).fetchone()
        binding = json.loads(row['binding_json'])
        schema = db.execute('SELECT output_schema,model_name,timeout_seconds FROM agent_definition_version WHERE id=%s', (binding['agent_version_id'],)).fetchone()
        model = next(m for m in data['models'] if m['run_id'] == run_id and m['ordinal'] == 2)
        tool = next(t for t in data['tools'] if t['idempotency_key'].startswith(str(run_id) + ':'))
        candidate = json.loads(model['response_json'])['content']
        result['cases'].append(dict(caseId=name, runId=run_id, bindingJson=row['binding_json'], inputSnapshot=row['input_json'],
                                   outputSchema=schema['output_schema'], model=schema['model_name'], timeoutSeconds=schema['timeout_seconds'],
                                   candidateRef=model['candidate_ref'], candidate=candidate,
                                   candidateSha256=hashlib.sha256(candidate.encode()).hexdigest(),
                                   toolOutput=tool['output_snapshot'], oldReason='VERIFICATION_CONTRADICTED', oldRetainedResult='{}'))
    target=root/'verifier-fixed-input-20261222.json'
    with target.open('x', encoding='utf-8') as out:
        json.dump(result,out,ensure_ascii=False,indent=2)
    print('Exported two fixed synthetic candidates; source database unchanged')
