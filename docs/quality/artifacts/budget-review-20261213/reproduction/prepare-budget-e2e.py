"""Provision only newly named, isolated databases for the budget review."""
import base64
import json
from pathlib import Path
import secrets
import psycopg
from psycopg import sql

root = Path(__file__).resolve().parent
target = root / 'config/budget-e2e-20261213.json'
if target.exists():
    raise SystemExit('Configuration already exists; inspect before resuming')
admin = json.loads((root / 'config/evaluation-v2-database.json').read_text())
assert admin['purpose'] == 'ISOLATED_EVALUATION_SERVER'
assert admin['jdbcUrl'] == 'jdbc:postgresql://127.0.0.1:15433/postgres'
cfg = {'businessDb': 'budget_business_20261213', 'checkpointDb': 'budget_graph_20261213',
       'businessUser': 'budget_business_20261213', 'checkpointUser': 'budget_graph_20261213',
       'businessPassword': secrets.token_hex(24), 'checkpointPassword': secrets.token_hex(24),
       'masterKey': base64.b64encode(secrets.token_bytes(32)).decode(),
       'tokenSecret': secrets.token_hex(32), 'graphToken': secrets.token_hex(32),
       'adminUsername': 'evaluation_admin', 'adminPassword': secrets.token_hex(24)}
with psycopg.connect(host='127.0.0.1', port=15433, dbname='postgres',
                      user=admin['username'], password=admin['password'], autocommit=True) as conn:
    for kind in ('business', 'checkpoint'):
        name, role = cfg[kind+'Db'], cfg[kind+'User']
        assert not conn.execute('SELECT 1 FROM pg_database WHERE datname=%s', (name,)).fetchone()
        assert not conn.execute('SELECT 1 FROM pg_roles WHERE rolname=%s', (role,)).fetchone()
    target.write_text(json.dumps(cfg, indent=2), encoding='utf-8')
    for kind in ('business', 'checkpoint'):
        name, role = cfg[kind+'Db'], cfg[kind+'User']
        conn.execute(sql.SQL('CREATE ROLE {} LOGIN PASSWORD {} NOSUPERUSER NOCREATEDB NOCREATEROLE').format(
            sql.Identifier(role), sql.Literal(cfg[kind+'Password'])))
        conn.execute(sql.SQL('CREATE DATABASE {} OWNER {}').format(sql.Identifier(name), sql.Identifier(role)))
        conn.execute(sql.SQL('REVOKE CONNECT ON DATABASE {} FROM PUBLIC').format(sql.Identifier(name)))
    version = conn.execute('SELECT version()').fetchone()[0]
print(json.dumps({'postgres': version, 'createdDatabases': [cfg['businessDb'], cfg['checkpointDb']]}))
