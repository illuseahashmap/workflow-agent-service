"""Replay summary validation from recorded responses only; no model calls or rescoring."""
import collections
import json
from pathlib import Path

root=Path(__file__).resolve().parent
def rows(p):return [json.loads(x) for x in p.read_text(encoding='utf-8').splitlines()]
raw={r['caseId']:r for r in rows(root/'memory-neighbors-on-live-001/dev/hybrid/retrieval/project-raw.jsonl')}
out=[]
for r in rows(root/'budget-memory-live-20261213/scored.jsonl'):
    if r['status']!='SUMMARY_INVALID':continue
    all_ids=[f'E{i+1}' for i in range(len(raw[r['caseId']]['hits']))]
    batches=[all_ids] if r['condition']=='single' else [all_ids[i*len(all_ids)//3:(i+1)*len(all_ids)//3] for i in range(3)]
    questions=set();previous_refs=set()
    calls=[c for c in r['calls'] if c['role']=='summary']
    for index,c in enumerate(calls):
        reasons=[];bad_refs=[];before=len(questions);note_len=None
        try:
            p=json.loads(c['content'])
            if set(p)!={'notes','source_refs','open_questions'}:reasons.append('ENVELOPE_KEYS')
            note=p.get('notes');refs=p.get('source_refs');qs=p.get('open_questions')
            if not isinstance(note,str) or not note.strip():reasons.append('NOTES_TYPE_OR_EMPTY')
            else:
                note_len=len(note.encode('utf-16-le'))//2
                if note_len>2048:reasons.append('NOTES_OVER_2048_UTF16')
            if not isinstance(refs,list) or any(not isinstance(x,str) for x in refs):reasons.append('REFS_TYPE')
            else:
                if len(refs)!=len(set(refs)):reasons.append('REFS_DUPLICATED')
                bad_refs=sorted(set(refs)-(set(batches[index])|previous_refs))
                if bad_refs:reasons.append('SOURCE_NOT_VISIBLE')
            if not isinstance(qs,list) or any(not isinstance(q,str) or not q.strip() or len(q.encode('utf-16-le'))//2>512 for q in qs):reasons.append('QUESTIONS_INVALID')
            if not reasons:
                questions.update(qs)
                if len(questions)>32:reasons.append('ACCUMULATED_QUESTIONS_OVER_32')
            if not reasons:previous_refs=set(refs)
        except (ValueError,TypeError):reasons.append('INVALID_JSON')
        if reasons:
            assert index==len(calls)-1
            out.append({'caseId':r['caseId'],'condition':r['condition'],'repeat':r['repeat'],'summaryIndex':index+1,
                        'reasons':reasons,'notesUtf16':note_len,'previousUniqueQuestions':before,
                        'accumulatedUniqueQuestions':len(questions),'notVisibleRefs':bad_refs})
            break
    else:raise AssertionError('Unexplained invalid summary')
report={'method':'Replay existing validation predicates using recorded outputs and frozen retrieved evidence; no score changes',
        'reasonCounts':dict(collections.Counter(x for r in out for x in r['reasons'])),'records':out}
path=root/'budget-review-20261213-002/summary-validation-replay.json'
path.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
print(json.dumps(report['reasonCounts']))
