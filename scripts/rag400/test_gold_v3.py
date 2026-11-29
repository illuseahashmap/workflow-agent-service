import hashlib
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from query_identity import verify_queries

spec = importlib.util.spec_from_file_location('curate_v3', Path(__file__).with_name('curate-v3.py'))
curate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(curate)
DATA = curate.BASE.with_name('rag400-v3')


class BusinessGold(unittest.TestCase):
    def test_all_400_are_reproducible_from_explicit_plan_and_frozen_sources(self):
        with TemporaryDirectory() as folder:
            output = Path(folder) / 'edition'
            curate.build(output)
            for file in output.rglob('*'):
                if file.is_file():
                    self.assertEqual(file.read_bytes(), (DATA / file.relative_to(output)).read_bytes(), str(file))
        review = json.loads((DATA / 'gold-review.json').read_text(encoding='utf-8'))
        self.assertEqual(len(review['changes']), 400)
        self.assertEqual(review['overrides'], {})
        self.assertFalse(review['independentReview'])
        self.assertEqual(curate.sha(DATA / 'knowledge-snapshot.json'), curate.sha(curate.BASE / 'knowledge-snapshot.json'))

    def test_questions_and_gold_have_no_authoring_suffixes_or_answer_pointer_obligations(self):
        cases = [c for path in DATA.rglob('*.cases.jsonl') for c in curate.rows(path)]
        self.assertEqual(len(cases), 400)
        for c in cases:
            self.assertNotIn('有什么条件或限制也说一下', c['query'])
            self.assertNotIn('请结合两类依据', c['query'])
            self.assertNotIn('题面约定', c['query'])
            self.assertEqual(c['factsGiven'], [c['query']])
            self.assertEqual(c['annotation']['status'], 'DRAFT')
            for claim in c['expectedClaims']:
                self.assertNotIn('关联细则：', claim['displayText'])
        self.assertLess(sum('吗' in c['query'] for c in cases), 30)

    def test_rule_lookup_is_answerable_but_unknown_business_quantity_is_not(self):
        cases = {c['caseId']: c for path in DATA.rglob('*.cases.jsonl') for c in curate.rows(path)}
        fee = cases['R400-ADM-7bd79e543f-1']
        checklist = cases['R400-ADM-7bd79e543f-2']
        self.assertEqual(fee['expectedDisposition']['action'], 'ABSTAIN')
        self.assertTrue(fee['factsMissing'])
        self.assertEqual(checklist['expectedDisposition']['action'], 'ANSWER')
        self.assertEqual(len(checklist['requiredEvidenceGroups']), 1)
        self.assertIn('公里数', checklist['expectedClaims'][0]['displayText'])
        move = cases['R400-ADM-e59e2543f7-2']
        self.assertEqual([c['displayText'] for c in move['expectedClaims']], ['换车需注销原绑定并登记新车牌。'])
        self.assertEqual(sum(c['scenarioType'] == 'INSUFFICIENT' for c in cases.values()), 31)

    def test_invalid_source_selection_fails_before_creating_output(self):
        from unittest.mock import patch
        plan = curate.read_plan()
        plan['R400-ADM-e59e2543f7-1']['selection'] = '99.0'
        with TemporaryDirectory() as folder, patch.object(curate, 'read_plan', return_value=plan):
            out = Path(folder) / 'invalid'
            with self.assertRaises(ValueError):
                curate.build(out)
            self.assertFalse(out.exists())


class RetrievalEditionIdentity(unittest.TestCase):
    def test_v3_rejects_old_retrieval_even_when_case_ids_and_corpus_are_the_same(self):
        queries = curate.rows(DATA / 'dev.queries.jsonl')
        old = {'caseId': queries[0]['caseId']}
        with self.assertRaises(ValueError):
            verify_queries(DATA, 'dev', queries, [old])
        old['querySha256'] = hashlib.sha256(b'previous question').hexdigest()
        with self.assertRaises(ValueError):
            verify_queries(DATA, 'dev', queries, [old])
        old['querySha256'] = hashlib.sha256(queries[0]['query'].encode()).hexdigest()
        verify_queries(DATA, 'dev', queries, [old])

    def test_historical_v2_without_query_hash_still_loads_but_wrong_hash_is_rejected(self):
        queries = curate.rows(curate.BASE / 'dev.queries.jsonl')
        raw = [{'caseId': queries[0]['caseId']}]
        verify_queries(curate.BASE, 'dev', queries, raw)
        raw[0]['querySha256'] = 'wrong'
        with self.assertRaises(ValueError):
            verify_queries(curate.BASE, 'dev', queries, raw)


if __name__ == '__main__':
    unittest.main()
