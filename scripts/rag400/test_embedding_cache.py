import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from embedding_cache import load_bundle, text_key, validate, write_bundle

spec=importlib.util.spec_from_file_location('build_cache',Path(__file__).with_name('build-embedding-cache.py'))
builder=importlib.util.module_from_spec(spec);spec.loader.exec_module(builder)
PROFILE=json.loads(Path(__file__).with_name('ark-embedding-profile.json').read_text(encoding='utf-8'))


class PortableEmbeddings(unittest.TestCase):
    def test_bundle_roundtrip_rejects_corruption_bad_vectors_and_secrets(self):
        cache={'identity':PROFILE,'vectors':{text_key('document'):[0.125]*2048}}
        with TemporaryDirectory() as folder:
            file=write_bundle(folder,cache,{'testOnly':True})
            self.assertEqual(load_bundle(file),cache)
            file.write_bytes(file.read_bytes()+b'corrupt')
            with self.assertRaises(ValueError):load_bundle(file)
        for vector in ([0.0]*2048,[float('nan')]*2048,[0.1]*1024):
            with self.assertRaises(ValueError):validate({'identity':PROFILE,'vectors':{text_key('x'):vector}})
        with self.assertRaises(ValueError):validate({'identity':{**PROFILE,'apiKey':'fake'},'vectors':cache['vectors']})

    def test_query_and_document_hashes_are_distinct(self):
        self.assertNotEqual(text_key('same'),text_key('same',True))

    def test_one_text_per_request_usage_accounting_and_zero_call_resume(self):
        calls=[]
        class Response:
            status_code=200
            def json(self):return {'model':PROFILE['model'],'data':{'embedding':[0.125]*2048},'usage':{'total_tokens':11}}
        class Client:
            def __init__(self,**kwargs):pass
            def __enter__(self):return self
            def __exit__(self,*args):pass
            def post(self,url,**kwargs):calls.append(kwargs['json']);return Response()
        with TemporaryDirectory() as folder,patch.object(builder.httpx,'Client',Client):
            p=Path(folder);texts=p/'texts.json';cfg=p/'profile.json';out=p/'cache'
            texts.write_text(json.dumps({text_key('alpha'):'alpha',text_key('beta',True):'beta'}))
            cfg.write_text(json.dumps(PROFILE))
            file=builder.generate(texts,cfg,out,'fake-key-only',10000)
            first=file.read_bytes()
            builder.generate(texts,cfg,out,'fake-key-only',10000)
            self.assertEqual(len(calls),2)
            self.assertEqual(first,file.read_bytes())
            self.assertTrue(all(len(c['input'])==1 for c in calls))
            self.assertEqual({c['instructions'] for c in calls},{PROFILE['queryInstruction'],PROFILE['corpusInstruction']})
            manifest=json.loads((out/'embedding-cache.manifest.json').read_text(encoding='utf-8'))
            self.assertEqual(manifest['usage']['total_tokens'],22)
            self.assertNotIn('fake-key-only',(out/'responses.jsonl').read_text(encoding='utf-8'))
            # An altered model profile cannot reuse a journal with the old semantic identity.
            cfg.write_text(json.dumps({**PROFILE,'queryInstruction':'different'}))
            with self.assertRaises(ValueError):builder.generate(texts,cfg,out,'fake-key-only',10000)

    def test_budget_guard_sends_no_request(self):
        with TemporaryDirectory() as folder,patch.object(builder.httpx.Client,'post') as post:
            p=Path(folder);t=p/'texts.json';c=p/'profile.json'
            t.write_text(json.dumps({text_key('x'):'x'}));c.write_text(json.dumps(PROFILE))
            with self.assertRaises(RuntimeError):builder.generate(t,c,p/'output','fake',1)
            post.assert_not_called()


if __name__=='__main__':unittest.main()
