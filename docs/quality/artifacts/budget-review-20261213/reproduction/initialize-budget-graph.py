"""Initialize the official saver and separate its migration and runtime roles."""
import json
from pathlib import Path
import secrets
import psycopg
from psycopg import sql
from psycopg.conninfo import make_conninfo
from workflow_agent_runtime.postgres import initialize_checkpoint_store
from workflow_agent_runtime.artifact import build

root = Path(__file__).resolve().parent
path = root / 'config/budget-e2e-20261213.json'
cfg = json.loads(path.read_text())
dsn = make_conninfo(host='127.0.0.1', port=15433, dbname=cfg['checkpointDb'],
                   user=cfg['checkpointUser'], password=cfg['checkpointPassword'])
initialize_checkpoint_store(dsn)
admin = json.loads((root / 'config/evaluation-v2-database.json').read_text())
with psycopg.connect(host='127.0.0.1', port=15433, dbname=cfg['checkpointDb'],
                      user=admin['username'], password=admin['password'], autocommit=True) as conn:
    for suffix, permissions in [('worker', 'SELECT, INSERT, UPDATE, DELETE'), ('reader', 'SELECT')]:
        role = 'budget_graph_' + suffix + '_20261213'
        assert not conn.execute('SELECT 1 FROM pg_roles WHERE rolname=%s', (role,)).fetchone()
        password = secrets.token_hex(24)
        cfg[suffix+'User'], cfg[suffix+'Password'] = role, password
        path.write_text(json.dumps(cfg, indent=2), encoding='utf-8')
        conn.execute(sql.SQL('CREATE ROLE {} LOGIN PASSWORD {} NOSUPERUSER NOCREATEDB NOCREATEROLE').format(sql.Identifier(role), sql.Literal(password)))
        conn.execute(sql.SQL('GRANT CONNECT ON DATABASE {} TO {}').format(sql.Identifier(cfg['checkpointDb']), sql.Identifier(role)))
        conn.execute(sql.SQL('GRANT USAGE ON SCHEMA public TO {}').format(sql.Identifier(role)))
        conn.execute(sql.SQL('GRANT '+permissions+' ON ALL TABLES IN SCHEMA public TO {}').format(sql.Identifier(role)))
        conn.execute(sql.SQL('GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO {}').format(sql.Identifier(role)))
        conn.execute(sql.SQL('REVOKE CREATE ON SCHEMA public FROM {}').format(sql.Identifier(role)))
audit = json.loads((root / 'budget-review-20261213-002/execution.json').read_text())
model = audit['models']['answer']
assert model['gatewayReportedLimits']['max_input_tokens'] >= 1000000
assert model['gatewayReportedLimits']['max_output_tokens'] >= 8192
models = {model['model']: {'context_tokens': 1000000, 'output_tokens': 8192, 'verified_configuration': True}}
(root/'config/budget-reviewed-models.json').write_text(json.dumps(models), encoding='utf-8')
manifest = build(root/'evaluation-v2/agent-runtime-langgraph', models)
(root/'config/budget-graph-manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
print(json.dumps({'checkpointSetup': 'official_saver', 'artifactDigest': manifest['artifact_digest'], 'runtimeRoles': 'restricted separate worker and reader'}))
