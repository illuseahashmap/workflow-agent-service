"""Generate real Ark vectors once, journal each response, then publish a keyless cache.

Reads exact production-exported chunks/query texts, never gold. One text per request:
multimodal input arrays are NOT treated as independent embedding batches.
"""
import argparse
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import struct
import time
import httpx
from embedding_cache import PUBLIC_KEYS, load_bundle, read_json, sha, text_key, validate, write_bundle

ROOT = Path(__file__).resolve().parents[2]


def generate(texts_path, config_path, output, api_key, max_tokens=1_500_000, seed=None, extra_queries=None):
    cfg = read_json(config_path)
    if set(cfg)-PUBLIC_KEYS:
        raise ValueError('Use a public model profile; credentials belong only in ARK_API_KEY')
    if cfg.get('provider') != 'VOLCENGINE_ARK' or cfg.get('baseUrl') != 'https://ark.cn-beijing.volces.com/api/v3':
        raise ValueError('This generator targets the verified Beijing Ark endpoint only')
    if not api_key:
        raise ValueError('ARK_API_KEY is missing')
    if not all(isinstance(cfg.get(k),str) and cfg[k] for k in ('queryInstruction','corpusInstruction','model','modelVersion')):
        raise ValueError('Pin explicit model/version and both query/corpus instructions')
    if cfg.get('dimension') not in (1024,2048):
        raise ValueError('Ark profile requires 1024 or 2048 dimensions')
    texts = read_json(texts_path)
    if extra_queries:
        for row in Path(extra_queries).read_text(encoding='utf-8').splitlines():
            entry=json.loads(row)
            if entry.get('status','SUCCESS')=='SUCCESS':
                text=entry.get('auxiliaryQuery',entry.get('query'))
                if not isinstance(text,str) or not text.strip(): raise ValueError('Empty extra query')
                texts[text_key(text,True)]=text
    for key,text in texts.items():
        if not isinstance(text,str) or not text.strip() or key != text_key(text,key.startswith('q:')):
            raise ValueError('Text inventory hash mismatch')
    output=Path(output).resolve()
    if output==ROOT or ROOT in output.parents:
        raise ValueError('Paid generation journal must be outside the checkout')
    output.mkdir(parents=True,exist_ok=True)
    identity=output/'generation-profile.json'
    if identity.exists() and read_json(identity)!=cfg:
        raise ValueError('Generation identity changed; choose a new cache directory')
    identity.write_text(json.dumps(cfg,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    cache=load_bundle(seed) if seed else {'identity':cfg,'vectors':{}}
    if cache['identity']!=cfg: raise ValueError('Seed model identity differs')
    journal=output/'responses.jsonl'
    used=0; completed=0
    if journal.exists():
        for line in journal.read_text(encoding='utf-8').splitlines():
            row=json.loads(line)
            validate({'identity':cfg,'vectors':{row['key']:row['embedding']}})
            cache['vectors'][row['key']]=row['embedding']
            used+=row['usage']['total_tokens'];completed+=1
    started=time.monotonic()
    with httpx.Client(timeout=60,follow_redirects=False) as client, journal.open('a',encoding='utf-8',newline='\n') as saved:
        for key,text in sorted(texts.items()):
            if key in cache['vectors']: continue
            instruction=cfg['queryInstruction'] if key.startswith('q:') else cfg['corpusInstruction']
            # Conservative UTF-8 byte reservation; observed provider usage is the accounting source.
            reserve=len((text+instruction).encode('utf-8'))+256
            if used+reserve>max_tokens:
                raise RuntimeError('Embedding token budget guard reached; completed vectors remain journaled')
            try:
                response=client.post(cfg['baseUrl']+'/embeddings/multimodal',
                    headers={'Authorization':'Bearer '+api_key},json={'model':cfg['model'],
                    'dimensions':cfg['dimension'],'encoding_format':'float','instructions':instruction,
                    'input':[{'type':'text','text':text}]})
            except httpx.HTTPError as exc:
                raise RuntimeError('Embedding transport failure: '+type(exc).__name__+'; no automatic retry') from None
            if response.status_code!=200:
                raise RuntimeError(f'Embedding HTTP {response.status_code}; completed vectors retained, no automatic retry')
            body=response.json()
            if body.get('model')!=cfg['model']:
                raise ValueError('Provider returned a different model revision')
            vector=body.get('data',{}).get('embedding')
            validate({'identity':cfg,'vectors':{key:vector}})
            # Match the production EmbeddingModelPort Float representation exactly.
            vector=[struct.unpack('!f',struct.pack('!f',v))[0] for v in vector]
            usage=body.get('usage',{})
            if type(usage.get('total_tokens')) is not int or usage['total_tokens']<0:
                raise ValueError('Provider did not report token usage')
            record={'key':key,'embedding':vector,'usage':usage,'model':body['model'],'requestId':body.get('id')}
            saved.write(json.dumps(record,separators=(',',':'),allow_nan=False)+'\n')
            saved.flush();os.fsync(saved.fileno())
            cache['vectors'][key]=vector;used+=usage['total_tokens'];completed+=1
            if completed%25==0: print(json.dumps({'completedRequests':completed,'cachedVectors':len(cache['vectors']),'requestedTexts':len(texts),'totalTokens':used}),flush=True)
    provenance={'modelCallsInJournal':completed,'usage':{'total_tokens':used},'textInventorySha256':sha(texts_path),
                'extraQueriesSha256':sha(extra_queries) if extra_queries else None,
                'seedCacheSha256':sha(seed) if seed else None,'elapsedSecondsThisInvocation':round(time.monotonic()-started,2),
                'source':'Real Ark API, one text per request, explicit retrieval instructions; no answer/judge calls',
                'limits':'Published synthetic corpus/query vectors only. No live business data or production authorization acceptance.'}
    path=write_bundle(output,cache,provenance)
    (output/'embedding-texts.json.gz').write_bytes(gzip.compress(json.dumps(texts,ensure_ascii=False,separators=(',',':')).encode(),mtime=0))
    print(json.dumps({'cache':str(path),'vectors':len(cache['vectors']),'totalTokens':used}),flush=True)
    return path


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--texts',type=Path,required=True)
    p.add_argument('--profile',type=Path,required=True)
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--max-tokens',type=int,default=1_500_000)
    p.add_argument('--seed-cache',type=Path)
    p.add_argument('--extra-queries',type=Path)
    args=p.parse_args()
    generate(args.texts,args.profile,args.output,os.environ.get('ARK_API_KEY'),args.max_tokens,args.seed_cache,args.extra_queries)
