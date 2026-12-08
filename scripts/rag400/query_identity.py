"""Reject retrieval from another question edition before normalization or paid calls."""
import hashlib
import json


def verify_queries(public, split, queries, raw):
    directory = public / 'holdout' if split == 'holdout-candidate' else public
    manifest = directory / f'{split}.manifest.json'
    required = manifest.exists() and json.loads(manifest.read_text(encoding='utf-8')).get('version', 0) >= 5
    expected = {q['caseId']: hashlib.sha256(q['query'].encode('utf-8')).hexdigest() for q in queries}
    for row in raw:
        actual = row.get('querySha256')
        if (required or actual is not None) and actual != expected.get(row['caseId']):
            raise ValueError(f'Retrieval query identity mismatch: {row["caseId"]}; rerun this dataset edition')
