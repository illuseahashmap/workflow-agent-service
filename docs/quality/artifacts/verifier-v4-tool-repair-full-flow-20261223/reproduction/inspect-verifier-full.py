"""Read-only progress and business-key reconciliation for the isolated batch."""
import json,sys
from pathlib import Path
import psycopg
from psycopg.rows import dict_row
root=Path(__file__).resolve().parent
cfg=json.loads((root/'config/evaluation-v2-database.json').read_text())
batch=sys.argv[sys.argv.index('--batch')+1] if '--batch' in sys.argv else '20261222c'
assert batch.replace('_','').isalnum()
with psycopg.connect(host='127.0.0.1',port=15433,dbname='evidence_business_'+batch,user=cfg['username'],password=cfg['password'],row_factory=dict_row) as c:
    c.execute('SET TRANSACTION READ ONLY')
    result={'instances':c.execute('SELECT business_key_,proc_inst_id_ FROM act_hi_procinst ORDER BY start_time_').fetchall(),'runs':c.execute('SELECT id,status,error_code FROM agent_run ORDER BY id').fetchall()}
print(json.dumps(result,ensure_ascii=False))
