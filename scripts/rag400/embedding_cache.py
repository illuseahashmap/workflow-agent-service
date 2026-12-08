"""Portable, integrity-checked embedding bundles. Contains no credentials or database IDs."""
import gzip
import hashlib
import json
import math
from pathlib import Path
import re

PUBLIC_KEYS = {'provider','baseUrl','model','modelVersion','dimension','batchSize','timeoutSeconds',
               'maxResponseBytes','queryInstruction','corpusInstruction'}


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def text_key(text, query=False):
    return ('q:' if query else 'd:') + hashlib.sha256(text.encode('utf-8')).hexdigest()


def read_json(path):
    raw = Path(path).read_bytes()
    if str(path).endswith('.gz'):
        raw = gzip.decompress(raw)
    return json.loads(raw)


def validate(cache):
    if set(cache) != {'identity','vectors'}:
        raise ValueError('Invalid embedding cache envelope')
    ident = cache['identity']
    if not set(ident) <= PUBLIC_KEYS:
        raise ValueError('Unknown or secret configuration in cache identity')
    for key in ('provider','baseUrl','model','modelVersion'):
        if not isinstance(ident.get(key),str) or not ident[key]:
            raise ValueError('Missing embedding identity: '+key)
    from urllib.parse import urlsplit
    url = urlsplit(ident['baseUrl'])
    if url.scheme != 'https' or not url.hostname or url.username or url.password or url.query or url.fragment:
        raise ValueError('Invalid public endpoint')
    dimension = ident.get('dimension')
    if type(dimension) is not int or not 1 <= dimension <= 4096:
        raise ValueError('Invalid embedding dimension')
    if not isinstance(cache['vectors'],dict) or not cache['vectors']:
        raise ValueError('Empty embedding cache')
    for key, vector in cache['vectors'].items():
        if not re.fullmatch('[dq]:[0-9a-f]{64}', key):
            raise ValueError('Invalid text hash key')
        if (not isinstance(vector,list) or len(vector)!=dimension
                or not all(type(x) in (int,float) and math.isfinite(x) for x in vector)
                or not any(x != 0 for x in vector)):
            raise ValueError('Invalid embedding vector: '+key)
    return cache


def load_bundle(path):
    path = Path(path)
    manifest = json.loads(path.with_name('embedding-cache.manifest.json').read_text(encoding='utf-8'))
    if manifest['cacheSha256'] != sha(path):
        raise ValueError('Embedding archive checksum mismatch')
    cache = validate(read_json(path))
    if manifest['identity'] != cache['identity'] or manifest['vectors'] != len(cache['vectors']):
        raise ValueError('Embedding bundle metadata mismatch')
    return cache


def write_bundle(directory, cache, provenance):
    validate(cache)
    directory = Path(directory)
    directory.mkdir(parents=True,exist_ok=True)
    path = directory/'embedding-cache.json.gz'
    data = json.dumps(cache,ensure_ascii=False,separators=(',',':'),allow_nan=False).encode()
    temporary = path.with_suffix('.tmp')
    temporary.write_bytes(gzip.compress(data,compresslevel=9,mtime=0))
    temporary.replace(path)
    manifest = {**provenance,'schemaVersion':1,'identity':cache['identity'],
                'vectors':len(cache['vectors']),'documentVectors':sum(k.startswith('d:') for k in cache['vectors']),
                'queryVectors':sum(k.startswith('q:') for k in cache['vectors']),
                'cacheSha256':sha(path),'uncompressedBytes':len(data)}
    (directory/'embedding-cache.manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n',encoding='utf-8',newline='\n')
    return path


if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser(description='Verify and materialize a portable embedding bundle without model calls')
    p.add_argument('--cache',type=Path,required=True)
    p.add_argument('--output',type=Path,required=True)
    args=p.parse_args()
    cache=load_bundle(args.cache)
    args.output.parent.mkdir(parents=True,exist_ok=True)
    with args.output.open('x',encoding='utf-8',newline='\n') as stream:
        json.dump(cache,stream,ensure_ascii=False,separators=(',',':'),allow_nan=False)
    print(json.dumps({'vectors':len(cache['vectors']),'dimension':cache['identity']['dimension'],'modelCalls':0}))
