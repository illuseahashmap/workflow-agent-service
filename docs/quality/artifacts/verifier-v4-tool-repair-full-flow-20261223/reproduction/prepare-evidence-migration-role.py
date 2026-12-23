"""Grant normal application DML in this new test database; no RLS bypass for runtime."""
import json
from pathlib import Path
import shutil
import sys
import psycopg
from psycopg import sql
root=Path(__file__).resolve().parent
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222'
assert batch.replace('_','').isalnum()
s=json.loads((root/f'config/evidence-e2e-{batch}.json').read_text())
admin=json.loads((root/'config/evaluation-v2-database.json').read_text())
assert s['businessDb']=='evidence_business_'+batch
out=root/(sys.argv[sys.argv.index('--output')+1] if '--output' in sys.argv else 'evidence-review-20261222')
for name in (() if '--before-start' in sys.argv else ('backend.out.log','backend.err.log')):
    target=out/('first-boot-'+name)
    assert not target.exists()
    shutil.copy2(out/name,target)
with psycopg.connect(host='127.0.0.1',port=15433,dbname=s['businessDb'],user=admin['username'],password=admin['password'],autocommit=True) as conn:
    role=sql.Identifier(s['businessUser'])
    conn.execute(sql.SQL('GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO {}').format(role))
    conn.execute(sql.SQL('GRANT USAGE,SELECT,UPDATE ON ALL SEQUENCES IN SCHEMA public TO {}').format(role))
    conn.execute(sql.SQL('ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO {}').format(role))
    conn.execute(sql.SQL('ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public GRANT USAGE,SELECT,UPDATE ON SEQUENCES TO {}').format(role))
    flags=conn.execute('SELECT rolsuper,rolbypassrls FROM pg_roles WHERE rolname=%s',(s['businessUser'],)).fetchone()
    assert flags==(False,False)
print('Dedicated migration identity configured; runtime remains non-superuser without BYPASSRLS')
