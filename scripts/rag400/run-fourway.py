"""Stable four-way entry point for the frozen v3 corpus and expansion cache."""
import argparse
from pathlib import Path
import subprocess
import sys

ROOT=Path(__file__).resolve().parents[2]


def command(config_dir, output, live=False, resume=False, adjacent=False):
    config_dir=Path(config_dir).resolve()
    answer=config_dir/'answer.json'
    expansion=config_dir/'expansion.json'
    if not expansion.exists():expansion=answer
    if not expansion.exists() or (live and not answer.exists()):
        raise ValueError('Provide external answer.json (or expansion.json for retrieval-only); see docs/operations/remote-rag-evaluation.md')
    cmd=[sys.executable,str(ROOT/'scripts/rag400/run-remote.py'),
         '--dataset','rag400-v3','--output',str(Path(output).resolve()),
         '--splits','dev','calibration','--modes','keyword','vector','hybrid','hybrid-expansion',
         '--embedding-cache',str(ROOT/'docs/fixtures/knowledge/rag400-v3/embeddings/ark-vision-251215-expanded/embedding-cache.json.gz'),
         '--expansion-inputs',str(ROOT/'docs/quality/artifacts/rag400-v3-cached-threeway-001/prepared-expansion'),
         '--expansion-config',str(expansion),'--answer-max-tokens','4096','--judge-max-tokens','8192','--workers','3']
    database=config_dir/'evaluation-database.json'
    if database.exists():cmd+=['--database-config',str(database)]
    if live:
        cmd+=['--live','--config',str(answer)]
        judge=config_dir/'judge.json'
        if judge.exists():cmd+=['--judge-config',str(judge)]
    if resume:cmd+=['--resume']
    if adjacent:cmd+=['--adjacent']
    return cmd


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--config-dir',type=Path,default=ROOT.parent/'config')
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--live',action='store_true',help='Enable paid answer and judge requests')
    p.add_argument('--resume',action='store_true')
    p.add_argument('--adjacent',action='store_true',help='Enable production bounded neighbor expansion')
    a=p.parse_args()
    try:cmd=command(a.config_dir,a.output,a.live,a.resume,a.adjacent)
    except ValueError as error:p.error(str(error))
    raise SystemExit(subprocess.run(cmd,cwd=ROOT,check=False).returncode)
