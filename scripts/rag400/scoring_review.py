"""Versioned, source-bound scoring amendments; never mutate historical cases."""
from copy import deepcopy
import hashlib
import json

NAME = 'scoring-review-v1.json'


def load_review(public, split, cases):
    path=public/NAME
    if not path.exists(): return {}
    value=json.loads(path.read_text(encoding='utf-8'))
    if value.get('version')!=1 or value.get('independentReview') is not False:
        raise ValueError('Invalid scoring review identity')
    data=public/'holdout' if split=='holdout-candidate' else public
    if value['caseHashes'][split]!=hashlib.sha256((data/f'{split}.cases.jsonl').read_bytes()).hexdigest():
        raise ValueError('Scoring review case identity changed')
    if value['snapshotSha256']!=hashlib.sha256((public/'knowledge-snapshot.json').read_bytes()).hexdigest():
        raise ValueError('Scoring review source identity changed')
    dependencies={r['caseId']:r for r in map(json.loads,(data/f'{split}.dependencies.jsonl').read_text(encoding='utf-8').splitlines())}
    for cid,rule in value['amendments'].items():
        if rule['split']!=split: continue
        if cid not in cases or not rule.get('reason') or not rule.get('sourceSections'):
            raise ValueError('Unbound scoring amendment')
        if rule['sourceSections'] != dependencies[cid]['sourceSections']:
            raise ValueError('Scoring review source sections changed')
        allowed={'split','reason','sourceSections','optionalClaimCodes','claimReplacements','acceptedActions','referenceAnswer','scoringNotes'}
        if set(rule)-allowed: raise ValueError('Unknown scoring amendment field')
        codes={c['claimCode'] for c in cases[cid]['expectedClaims']}
        if not set(rule.get('optionalClaimCodes',[]))<=codes or not set(rule.get('claimReplacements',{}))<=codes:
            raise ValueError('Unknown claim in scoring amendment')
        if codes and codes <= set(rule.get('optionalClaimCodes', [])):
            raise ValueError('Cannot remove every required claim')
        if any(not isinstance(t,str) or not t.strip() for t in rule.get('claimReplacements',{}).values()):
            raise ValueError('Empty replacement claim')
        if 'acceptedActions' in rule and (not rule['acceptedActions'] or not set(rule['acceptedActions'])<={'ANSWER','ABSTAIN','HUMAN_REVIEW'}):
            raise ValueError('Invalid amended actions')
    return value


def apply_review(case, review):
    result=deepcopy(case)
    rule=review.get('amendments',{}).get(case['caseId'],{})
    optional=set(rule.get('optionalClaimCodes',[]))
    result['optionalClaims']=[c for c in result['expectedClaims'] if c['claimCode'] in optional]
    result['expectedClaims']=[c for c in result['expectedClaims'] if c['claimCode'] not in optional]
    for claim in result['expectedClaims']:
        if claim['claimCode'] in rule.get('claimReplacements',{}):
            text=rule['claimReplacements'][claim['claimCode']]
            claim['displayText']=text;claim['attributes']={'assertion':text}
    if 'referenceAnswer' in rule: result['expectedAnswer']=rule['referenceAnswer']
    result['scoringNotes']=rule.get('scoringNotes',[])
    return result
