"""Compare fixed candidate batches without changing either batch."""
import hashlib,json
from pathlib import Path

root=Path(__file__).resolve().parent
repo=root/'evaluation-v2'
out=root/'verifier-unique-live-20261222'
previous=repo/'docs/quality/artifacts/verifier-fixed-authorized-20261222'
read=lambda path:json.loads(path.read_text(encoding='utf-8'))
old=read(previous/'summary.json')
new=read(out/'summary.json')
fixed=read(out/'fixed-input.json')
result={'sourceCommit':new['sourceCommit'],'previousSourceCommit':old['sourceCommit'],
        'historicalFullFlowResult':'3/5 unchanged','cases':[], 'previousStrictPass':0,'strictPass':0,
        'inputTokens':0,'outputTokens':0,'physicalCalls':0,'budgetFailures':0,'exitCode':new['exitCode']}
for item in new['cases']:
    name=item['caseId']
    before=next(c for c in old['cases'] if c['caseId']==name)
    original=next(c for c in fixed['cases'] if c['caseId']==name)
    request=read(out/(name+'-request.json'))
    old_request=read(previous/(name+'-request.json'))
    assert item['candidateSha256']==before['candidateSha256']==hashlib.sha256(original['candidate'].encode()).hexdigest()
    assert all(request['context'][key]==old_request['context'][key] for key in ['input','candidate','originals'])
    assert request['maximumOutputTokens']==old_request['maximumOutputTokens']==8192
    assert request['timeoutSeconds']==old_request['timeoutSeconds']==120
    assert request['model']==old_request['model']=='deepseek/deepseek-v4-flash'
    passed=item['reason']=='VERIFICATION_SUPPORTED'
    result['previousStrictPass']+=int(before['reason']=='VERIFICATION_SUPPORTED')
    result['strictPass']+=int(passed)
    result['inputTokens']+=item.get('inputTokens',0)
    result['outputTokens']+=item.get('outputTokens',0)
    result['physicalCalls']+=item.get('physicalCalls',0)
    result['budgetFailures']+=int('BUDGET' in item.get('errorCode',''))
    detail={'caseId':name,'before':before['reason'],'after':item['reason'],'sameCandidateInputOriginals':True,
            'sameModelAndLimits':True,'candidateSha256':item['candidateSha256']}
    response_path=out/(name+'-response.json')
    if response_path.exists():
        response=read(response_path)
        try:verdict=json.loads(response['content'])
        except ValueError:verdict={}
        detail['modelVerdict']=verdict.get('verdict')
        detail['quoteRepresentation']='object' if isinstance(verdict.get('quotes'),dict) else 'other'
        if passed:
            quotes=verdict['quotes']
            assert set(quotes)==set(request['context']['candidate']['citations'])
            originals={o['source']:o['text'] for o in request['context']['originals']}
            assert all(isinstance(q,str) and q and q in originals[s] for s,q in quotes.items())
            detail['exactSourceCoverageAndVerbatim']=True
    result['cases'].append(detail)
(out/'comparison.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps(result,ensure_ascii=False,indent=2))
