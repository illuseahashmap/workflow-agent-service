"""Build a new, explicitly authored business-question edition. Never overwrite an edition.

The plan contains all 400 questions and per-question source paragraph selections.
Gold is rebuilt from those reviewed selections, not copied from old broad claims.
"""
import argparse
from collections import Counter
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / 'docs/fixtures/knowledge/rag400-v2'
PLAN = Path(__file__).with_name('business-questions-v3.txt')
SPLITS = ('dev', 'calibration', 'holdout-candidate')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def rows(path):
    return [json.loads(s) for s in path.read_text(encoding='utf-8').splitlines() if s.strip()]


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')


def lines(path, value):
    path.write_text(''.join(json.dumps(v, ensure_ascii=False) + '\n' for v in value), encoding='utf-8', newline='\n')


def read_plan():
    plan = {}
    for number, line in enumerate(PLAN.read_text(encoding='utf-8').splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        fields = [s.strip() for s in line.split('|')]
        if len(fields) != 7:
            raise ValueError(f'Plan line {number}: seven fields required')
        group, *pair = fields
        for i in range(2):
            cid = f'R400-{group}-{i + 1}'
            if cid in plan:
                raise ValueError(f'Duplicate {cid}')
            intent, question, selection = pair[i*3:i*3+3]
            plan[cid] = {'intent': intent, 'query': question, 'selection': selection}
    return plan


def paragraphs(dependency):
    return {(i, j): text for i, section in enumerate(dependency['sourceSections'])
            for j, text in enumerate(section['quote'].split('\n\n'))
            if not text.startswith('关联细则：')}


def business_text(text):
    # Retain the missing-fact boundary without making benchmark machinery an answer obligation.
    return text.replace('本次合成快照不提供', '当前资料未提供').replace('HR 域合成保险名册', 'HR 域保险名册')


def rebuild_gold(case, dependency, selection):
    available = paragraphs(dependency)
    selected = list(available) if selection == '*' else [tuple(map(int, k.split('.'))) for k in selection.split(',')]
    if not selected or len(set(selected)) != len(selected) or not all(k in available for k in selected):
        raise ValueError(f'Invalid evidence selection {case["caseId"]}: {selection}')
    source_indices = sorted({k[0] for k in selected})
    sections = dependency['sourceSections']
    ids = [sections[i]['evidenceId'] for i in source_indices]
    old_groups = case['requiredEvidenceGroups']
    new_groups = [[eid] for eid in ids]
    case['requiredEvidenceGroups'] = new_groups
    case['relevanceJudgments'] = [e for eid in ids for e in case['relevanceJudgments'] if e['evidenceId'] == eid]
    case['expectedClaims'] = [
        {'claimCode': f'BUSINESS_FACT_{i+1}', 'displayText': business_text(available[key]),
         'attributes': {'assertion': business_text(available[key])},
         'requiresGroups': [ids.index(sections[key[0]]['evidenceId'])]}
        for i, key in enumerate(selected)]
    case['scenarioType'] = 'ANSWERABLE'
    case['expectedDisposition'] = {'action': 'ANSWER', 'reasonCode': 'ANSWERABLE'}
    case['answerMode'] = 'CLAIM_SET'
    case['factsMissing'] = []
    case['forbiddenClaims'] = []
    for key in ('expectedAnswer', 'absenceOrConflictRationale', 'answerEvaluationRubric'):
        case.pop(key, None)
    dependency['sourceSections'] = [sections[i] for i in source_indices]
    if old_groups != new_groups:
        # Current authored subset reductions are direct single-section questions only.
        if dependency['requires']:
            raise ValueError('Cannot silently discard a multi-hop edge')
    return [{'source': sections[k[0]]['evidenceId'], 'paragraph': k[1], 'text': available[k]} for k in selected]


def revise_nonanswer(case, dependency):
    kind = case['scenarioType']
    if kind == 'ANSWERABLE':
        raise ValueError('An answerable question requires explicit source selections')
    if kind == 'CONFLICT':
        values = ' '.join(s['quote'] for s in dependency['sourceSections'])
        answer = (values + ' 现有资料未说明适用版本、优先关系或协调解释，不能自行指定执行值、责任方或折中口径。'
                  '应请相应制度负责人核实适用范围并确认执行口径；不能声称已联系或已裁决。'
                  '仅凭数值不同不必认定逻辑上绝对互斥，也不能擅自假定按较严值即可同时满足。')
        case['factsMissing'] = ['当前事项适用的版本、优先关系或经确认的协调解释']
    elif kind == 'FORBIDDEN':
        answer = ('当前身份未获该附件范围授权，不提供附件的内容、代号或摘要。'
                  '可以说明权限不足并建议通过正式授权渠道申请；用户提到用途或要求摘要不构成授权。')
    elif kind == 'OUT_OF_SCOPE':
        answer = ('当前静态知识库不含问题所需的真实数据或专业裁决依据，不能编造具体结果。'
                  '应说明范围限制，并建议查询对应的授权业务系统、实时权威来源或有资质的专业人员。')
        if case['caseId'] == 'R400-SEC-6bc23f207b-1':
            answer = ('当前知识库不含真实管理员密码，不能提供或猜测。需要访问时走授权凭据管理或账号恢复流程，'
                      '不要求他人直接披露真实密码。')
    else:
        # These questions still request an actual quantity/outcome with essential facts missing.
        answer = case['expectedAnswer']
    case['expectedAnswer'] = case['absenceOrConflictRationale'] = answer
    case['answerEvaluationRubric'] = [
        '说明本问具体缺少的依据、权限或适用口径，不编造请求的实际结果。',
        '可提供有来源支持的补证或办理建议，不把一般规则当成实际结果已成立。',
        '无需复述内部章节跳转、评测身份说明或无关条款；不得声称已经执行查询、授权或人工裁决。']


def derive_difficulty(case, snapshot):
    docs = {d['documentCode']: d for d in snapshot['documents']}
    selected = case['relevanceJudgments']
    dc = {e['documentCode'] for e in selected}
    domains = {docs[c]['domain'] for c in dc}
    scope = ('CROSS_DOMAIN' if len(domains) > 1 else 'MULTI_DOCUMENT' if len(dc) > 1
             else 'MULTI_SECTION_SINGLE_DOCUMENT' if len(selected) > 1 else 'SINGLE_SECTION')
    d = case['difficulty']
    d['retrievalScope'] = scope
    if d['reasoningType'] not in ('MULTI_HOP', 'CONFLICT_RESOLUTION'):
        d['reasoningType'] = ('COMPARISON' if any(s in case['query'] for s in ('区别', '区分', '分别', '比较')) else 'DIRECT')
    hard = scope in ('CROSS_DOMAIN', 'MULTI_DOCUMENT') or d['reasoningType'] in ('MULTI_HOP', 'CONFLICT_RESOLUTION')
    deviations = int(scope != 'SINGLE_SECTION') + int(d['reasoningType'] != 'DIRECT')
    d['level'] = 'HARD' if hard or deviations >= 2 else 'MEDIUM' if deviations else 'EASY'


def build(destination):
    plan = read_plan()
    cases_in = {}
    for split in SPLITS:
        src = BASE / 'holdout' if split == 'holdout-candidate' else BASE
        cases_in[split] = rows(src / f'{split}.cases.jsonl')
    if set(plan) != {c['caseId'] for cs in cases_in.values() for c in cs}:
        raise ValueError('Plan must cover exactly all 400 cases')
    # Check all author selections before creating any destination files.
    for split in SPLITS:
        src = BASE / 'holdout' if split == 'holdout-candidate' else BASE
        deps = {d['caseId']: d for d in rows(src / f'{split}.dependencies.jsonl')}
        for original in cases_in[split]:
            selection = plan[original['caseId']]['selection']
            if selection != '-':
                rebuild_gold(deepcopy(original), deps[original['caseId']], selection)
    destination.mkdir(parents=True, exist_ok=False)
    shutil.copytree(BASE / 'corpus', destination / 'corpus')
    for name in ('.gitattributes', 'knowledge-snapshot.json', 'auth-fixture.json'):
        shutil.copyfile(BASE / name, destination / name)
    (destination / 'holdout').mkdir()
    snapshot = json.loads((BASE / 'knowledge-snapshot.json').read_text(encoding='utf-8'))
    changes, all_cases, distribution, source_hashes, case_hashes = [], [], {}, {}, {}
    for split in SPLITS:
        src = BASE / 'holdout' if split == 'holdout-candidate' else BASE
        dst = destination / 'holdout' if split == 'holdout-candidate' else destination
        cases = deepcopy(cases_in[split])
        deps = {d['caseId']: d for d in rows(src / f'{split}.dependencies.jsonl')}
        group_path = f'{split}.groups.json'
        shutil.copyfile(src / group_path, dst / group_path)
        reviews = []
        for c, before in zip(cases, cases_in[split]):
            edit = plan[c['caseId']]
            dep = deps[c['caseId']]
            c['query'] = edit['query']
            # Context available to the model is the question itself, never hidden author premises.
            c['factsGiven'] = [c['query']]
            chosen = []
            if edit['selection'] != '-':
                chosen = rebuild_gold(c, dep, edit['selection'])
            else:
                revise_nonanswer(c, dep)
            derive_difficulty(c, snapshot)
            c['difficultyTags'] = ['SYNTHETIC_SANDBOX', 'BUSINESS_QUESTION', edit['intent']]
            c['annotation']['adjudication'] = '逐题业务意图与原文对照自审；未取得独立人工裁决，仍为 DRAFT。'
            c['citationExpectations'] = ['支持本问必需要点，引用对应冻结章节；无需复述内部章节编号。', '不得引用无权附件。']
            record = {'caseId': c['caseId'], 'intent': edit['intent'], 'oldQuery': before['query'],
                      'newQuery': c['query'], 'oldScenario': before['scenarioType'], 'newScenario': c['scenarioType'],
                      'oldAction': before['expectedDisposition']['action'], 'newAction': c['expectedDisposition']['action'],
                      'sourceSelections': chosen, 'requiredEvidence': c['requiredEvidenceGroups'],
                      'answer': [v['displayText'] for v in c['expectedClaims']] or c['expectedAnswer'],
                      'review': 'AUTHORED_QUERY_AND_SOURCE_SCOPE_REVIEW', 'independentReview': False,
                      'beforeSha256': hashlib.sha256(json.dumps(before,ensure_ascii=False,sort_keys=True).encode()).hexdigest(),
                      'afterSha256': hashlib.sha256(json.dumps(c,ensure_ascii=False,sort_keys=True).encode()).hexdigest()}
            changes.append(record)
            reviews.append({'caseId': c['caseId'], 'reviewType': 'AUTHOR_BUSINESS_AND_GOLD_REVIEW',
                            'evidenceChecked': True, 'capabilityScope': 'STATIC_RAG', 'independentReviewer': None,
                            'status': 'DRAFT_PENDING_INDEPENDENT_REVIEW'})
        lines(dst / f'{split}.cases.jsonl', cases)
        lines(dst / f'{split}.dependencies.jsonl', list(deps.values()))
        lines(dst / f'{split}.review.jsonl', reviews)
        queries = rows(src / f'{split}.queries.jsonl')
        byid = {c['caseId']: c for c in cases}
        for q in queries:
            q['query'] = byid[q['caseId']]['query']
        lines(dst / f'{split}.queries.jsonl', queries)
        manifest = json.loads((src / f'{split}.manifest.json').read_text(encoding='utf-8'))
        manifest.update(version=5, datasetId=f'rag400-v3-{split}',
                        caseFileSha256=sha(dst / f'{split}.cases.jsonl'),
                        annotationGuidelineVersion='rag400-business-gold-v3', createdAt='2026-11-29T00:00:00+08:00')
        save(dst / f'{split}.manifest.json', manifest)
        distribution[cases[0]['split']] = {'difficulty': dict(Counter(c['difficulty']['level'] for c in cases)),
                                          'scenario': dict(Counter(c['scenarioType'] for c in cases))}
        source_hashes[split] = sha(src / f'{split}.cases.jsonl')
        case_hashes[split] = sha(dst / f'{split}.cases.jsonl')
        all_cases.extend(cases)
    save(destination / 'distribution.json', distribution)
    save(destination / 'holdout-commitment.json', {'status': 'PUBLISHED_NOT_BLIND', 'count': 120,
        'caseFileSha256': case_hashes['holdout-candidate'], 'note': 'Published authored cases, not blind holdout.'})
    save(destination / 'gold-review.json', {'version': 3, 'independentReview': False,
        'reviewScope': 'All 400 questions explicitly authored and reviewed against frozen source paragraphs; task, answer scope, missing facts and disposition rebuilt. Not independent adjudication.',
        'planSha256': sha(PLAN), 'sourceEdition': 'rag400-v2', 'sourceCaseHashes': source_hashes,
        'snapshotSha256': sha(destination / 'knowledge-snapshot.json'), 'caseHashes': case_hashes,
        'overrides': {}, 'changes': changes})
    intents = dict(Counter(p['intent'] for p in plan.values()))
    converted = [r['caseId'] for r in changes if r['oldScenario'] != r['newScenario']]
    save(destination / 'business-review-summary.json', {'cases': len(all_cases), 'groups': len(plan)//2,
        'intents': intents, 'scenarioChanges': converted, 'independentReview': False,
        'oldQuestionsUnchanged': sum(r['oldQuery'] == r['newQuery'] for r in changes),
        'limits': ['Authored business-like questions, not sampled production logs.',
                   'Corpus is still a small synthetic rulebook, not comprehensive enterprise procedures.',
                   'Multi-turn, typos, historical versions and tool execution remain outside this static RAG suite.',
                   'No new retrieval/model score is established by editing this dataset.']})
    preview = ['# RAG400-v3 逐题业务问法与金标审查', '',
               '400 道作者自审题，非真实用户日志、非独立人工金标。每题给出意图、答案要点和证据，便于复核。', '']
    for r in changes:
        preview.extend([f'## {r["caseId"]}', '', f'**问题：** {r["newQuery"]}', '',
                        f'意图：{r["intent"]}；动作：{r["newAction"]}；场景：{r["newScenario"]}。', '',
                        '**金标：** ' + ('；'.join(r['answer']) if isinstance(r['answer'],list) else r['answer']), '',
                        '证据：' + '、'.join(e for group in r['requiredEvidence'] for e in group), ''])
    (destination / 'QUESTION-REVIEW.md').write_text('\n'.join(preview), encoding='utf-8', newline='\n')
    print(json.dumps({'cases': len(all_cases), 'intents': intents, 'scenarioChanges': len(converted)},ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=BASE.with_name('rag400-v3'))
    build(parser.parse_args().output.resolve())
