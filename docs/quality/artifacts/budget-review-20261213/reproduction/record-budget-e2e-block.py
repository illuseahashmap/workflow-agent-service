"""Record startup evidence without database contents or credentials."""
import json
from pathlib import Path
import shutil
import psycopg

root = Path(__file__).resolve().parent
cfg = json.loads((root/'config/budget-e2e-20261213.json').read_text())
with psycopg.connect(host='127.0.0.1', port=15433, dbname=cfg['businessDb'],
                      user=cfg['businessUser'], password=cfg['businessPassword']) as conn:
    tables = [r[0] for r in conn.execute("SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename")]
    version = conn.execute('SELECT version()').fetchone()[0]
assert tables and 'flyway_schema_history' not in tables
assert all(t.startswith('act_') or t.startswith('flw_') for t in tables)
out = root/'budget-e2e-20261213'
out.mkdir(exist_ok=False)
for name in ('backend.out.log', 'backend.err.log'):
    shutil.copy2(root/'logs'/('budget-'+name), out/name)
manifest = json.loads((root/'config/budget-graph-manifest.json').read_text())
report = {'status': 'BLOCKED', 'stage': 'JAVA_FIRST_BOOT', 'sourceCommit': '45e792f705f325cf8a076d7ce1515e32a8940639',
          'postgres': version, 'artifactDigest': manifest['artifact_digest'], 'businessDatabaseIsNewAndIsolated': True,
          'tableNamesAtFailure': tables, 'migrationHistoryPresent': False, 'modelCalls': 0,
          'cause': 'Flowable creates engine tables before Flyway. baseline-on-migrate=false rejects the now non-empty public schema without history.',
          'mitigationNotApplied': 'No baseline/repair/SQL migration bypass; source remains unchanged.',
          'environmentLimitations': ['Portable PostgreSQL 17.5, while current local deployment guide recommends 18; no claim of PostgreSQL 18 validation.'],
          'prepared': ['Java 25 Maven package succeeded (tests skipped)', 'Isolated business and checkpoint databases', 'Official saver setup', 'Separate restricted checkpoint worker/reader roles', 'Reviewed model artifact manifest'],
          'matrix': {s: 'NOT_RUN' for s in ['three_business_branches', 'zero_one_repeated_compression', 'output_truncation', 'adjacent_continuation', 'history_and_cross_page_negation', 'checkpoint_restart', 'total_budget', 'revocation_and_hard_stop']}}
(out/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2), encoding='utf-8')
shutil.copy2(root/'config/budget-graph-manifest.json',out/'artifact-manifest.json')
print(json.dumps({'status': report['status'], 'engineTableCount': len(tables), 'modelCalls': 0}))
