import json
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory
import shutil
import unittest
from scoring_review import load_review, apply_review, NAME

DATA=Path(__file__).resolve().parents[2]/'docs/fixtures/knowledge/rag400-v3'

class ScoringReview(unittest.TestCase):
    def test_all_amendments_are_source_bound_and_leave_cases_unchanged(self):
        changed=0
        for split in ('dev','calibration','holdout-candidate'):
            root=DATA/'holdout' if split=='holdout-candidate' else DATA
            cases={r['caseId']:r for r in map(json.loads,(root/f'{split}.cases.jsonl').read_text(encoding='utf-8').splitlines())}
            before=deepcopy(cases);review=load_review(DATA,split,cases)
            for cid,case in cases.items():
                effective=apply_review(case,review)
                self.assertEqual(effective['query'],case['query'])
                self.assertEqual(effective['requiredEvidenceGroups'],case['requiredEvidenceGroups'])
                if cid in review['amendments']: changed+=1
            self.assertEqual(cases,before)
            if split=='holdout-candidate':self.assertFalse(set(cases)&set(review['amendments']))
        self.assertEqual(changed,32)

    def test_background_optional_but_security_boundary_retained(self):
        cases={r['caseId']:r for r in map(json.loads,(DATA/'dev.cases.jsonl').read_text(encoding='utf-8').splitlines())}
        review=load_review(DATA,'dev',cases)
        result=apply_review(cases['R400-SEC-9812fb09bb-2'],review)
        self.assertEqual(len(result['expectedClaims']),1)
        self.assertIn('不能用逻辑删除',result['expectedClaims'][0]['displayText'])
        refusal=apply_review(cases['R400-SUP-6bc23f207b-2'],review)
        self.assertNotIn('建议',refusal['expectedAnswer'])
        self.assertIn('不编造',refusal['expectedAnswer'])
        self.assertEqual(refusal['expectedDisposition']['action'],'ABSTAIN')

    def test_tampered_source_or_case_hash_rejected(self):
        with TemporaryDirectory() as folder:
            p=Path(folder)
            for name in (NAME,'knowledge-snapshot.json','dev.cases.jsonl','dev.dependencies.jsonl'):
                shutil.copyfile(DATA/name,p/name)
            cases={r['caseId']:r for r in map(json.loads,(p/'dev.cases.jsonl').read_text(encoding='utf-8').splitlines())}
            value=json.loads((p/NAME).read_text(encoding='utf-8'))
            cid=next(c for c,v in value['amendments'].items() if v['split']=='dev')
            value['amendments'][cid]['sourceSections'][0]['quote']='invented'
            (p/NAME).write_text(json.dumps(value),encoding='utf-8')
            with self.assertRaisesRegex(ValueError,'source sections'):load_review(p,'dev',cases)
            value['caseHashes']['dev']='wrong'
            (p/NAME).write_text(json.dumps(value),encoding='utf-8')
            with self.assertRaisesRegex(ValueError,'case identity'):load_review(p,'dev',cases)

if __name__=='__main__':unittest.main()
