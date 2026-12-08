"""Verify extension only in an owned random database on dedicated port 15433."""
import json
import math
from pathlib import Path
import secrets
from urllib.parse import urlsplit
import psycopg
from psycopg import sql

root = Path(__file__).resolve().parent
cfg = json.loads((root / 'config/evaluation-v2-database.json').read_text(encoding='utf-8'))
url = urlsplit(cfg['jdbcUrl'].removeprefix('jdbc:'))
assert cfg['purpose'] == 'ISOLATED_EVALUATION_SERVER'
assert (url.hostname, url.port, url.path) == ('127.0.0.1', 15433, '/postgres')
params = dict(host=url.hostname, port=url.port, user=cfg['username'], password=cfg['password'])
name = 'vector_preflight_' + secrets.token_hex(8)
report = {'host': url.hostname, 'port': url.port, 'database': name,
          'scope': 'extension SQL wiring only; not embedding quality', 'created': False, 'dropped': False}
with psycopg.connect(**params, dbname='postgres', autocommit=True) as admin:
    report['serverVersion'] = admin.execute('SHOW server_version').fetchone()[0]
    assert report['serverVersion'].startswith('17.')
    before = [r[0] for r in admin.execute('SELECT datname FROM pg_database ORDER BY datname')]
    try:
        admin.execute(sql.SQL('CREATE DATABASE {}').format(sql.Identifier(name)))
        report['created'] = True
        with psycopg.connect(**params, dbname=name, autocommit=True) as db:
            db.execute('CREATE EXTENSION vector')
            report['extensionVersion'] = db.execute(
                "SELECT extversion FROM pg_extension WHERE extname='vector'").fetchone()[0]
            distance = db.execute("SELECT '[1,2,3]'::vector <-> '[4,5,6]'::vector").fetchone()[0]
            assert math.isclose(distance, math.sqrt(27))
            report['distanceSmokePass'] = True
    finally:
        if report['created']:
            admin.execute(sql.SQL('DROP DATABASE {}').format(sql.Identifier(name)))
            report['dropped'] = True
        after = [r[0] for r in admin.execute('SELECT datname FROM pg_database ORDER BY datname')]
        report['existingDatabaseNamesUnchanged'] = before == after
        (root / 'logs/pgvector-preflight.json').write_text(
            json.dumps(report, indent=2), encoding='utf-8')
print(json.dumps(report, indent=2))
