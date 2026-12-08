"""Audit a returned batch without modifying or rescoring its original artifacts."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def rows(path):
    return [json.loads(x) for x in path.read_text(encoding='utf-8').splitlines() if x.strip()]


def audit(batch):
    checksums = read(batch/'checksums.json')
    for name, expected in checksums.items():
        target=(batch/name).resolve()
        if batch.resolve() not in target.parents:
            raise ValueError('Checksum path outside batch')
        if hashlib.sha256(target.read_bytes()).hexdigest()!=expected:
            raise ValueError('Artifact hash mismatch: '+name)
    groups=[]; totals={}; disputes={}; budgets=[]; invalid=[]
    for split in ('dev','calibration'):
        for mode in ('keyword','vector','hybrid'):
            base=batch/split/mode
            results=read(base/'model/results.json')
            answers={r['caseId']:r for r in rows(base/'model/answers.jsonl')}
            judges={r['caseId']:r for r in rows(base/'model/judgments.jsonl')}
            retrieval=read(base/'retrieval/summary.json')
            counts=Counter(total=len(results), completeEvidenceAt10=retrieval['completeRequiredGroupsAtK']['10'],
                           automaticPass=sum(r['automaticPass'] for r in results))
            failures=Counter()
            for r in results:
                cid=r['caseId']; a=answers[cid]; j=judges[cid]
                if a['status']!='SUCCESS':
                    failures['answer:'+a['status']]+=1
                    invalid.append(dict(split=split,mode=mode,caseId=cid,status=a['status']))
                elif j['status']!='SUCCESS': failures['judge:'+j['status']]+=1
                if a['status']=='SUCCESS' and not r['citationIdsValid']: failures['invalid_citations']+=1
                if r.get('goldReviewRequired'):
                    disputes.setdefault(cid,[]).append(dict(split=split,mode=mode,reason=j['parsed']['goldReviewReason']))
                if j['status']=='BUDGET_EXHAUSTED':
                    budgets.append(dict(split=split,mode=mode,caseId=cid,usage=j.get('usage'),emptyContent=not j.get('content')))
            groups.append(dict(split=split,mode=mode,**counts,failureCounts=dict(failures)))
            totals.setdefault(mode,Counter()).update(counts)
    return dict(verifiedChecksums=len(checksums),groups=groups,totals={k:dict(v) for k,v in totals.items()},
                judgeBudgetFailures=budgets,answerFailures=invalid,goldDisputes=disputes,
                notes=['Original artifacts and scores unchanged; diagnostic counters may overlap.',
                       'Gold disputes are review candidates, not automatic corrections.',
                       'Fourth mode was not evaluated in this batch.'])


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--batch',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    a=p.parse_args()
    if a.output.resolve()==a.batch.resolve() or a.batch.resolve() in a.output.resolve().parents:
        p.error('Derived audit output must be outside the original batch')
    result=audit(a.batch)
    a.output.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(json.dumps({'verifiedChecksums':result['verifiedChecksums'],'totals':result['totals']},ensure_ascii=False))
