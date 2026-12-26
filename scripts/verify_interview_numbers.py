"""离线复算面试练习数字。Python 3.11+，只读本地仓库。可传入后端仓库路径。"""
import json
import math
import sys
import tarfile
from collections import Counter
from datetime import datetime
from pathlib import Path
from statistics import mean

root = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parents[1]
art = root / "docs/quality/artifacts"
live = art / "verifier-v4-tool-repair-full-flow-20261223/live"

def read(p):
    return json.loads(p.read_text(encoding="utf-8"))

def dt(v):
    return datetime.fromisoformat(v)

def check(condition, msg):
    if not condition:
        raise ValueError(msg)

e = read(live/"runtime-evidence.json")
comp = read(live/"comparison.json")
cp = read(live/"checkpoint-history.json")
cases = {item["runId"]: item["case"] for item in comp["cases"]}
rows = sorted(e["runs"], key=lambda r:r["created_at"])
check(len(rows) == len(cases) == 5, "五条记录不匹配")
spans=[]
phases = {"选工具": [], "生成答案": [], "独立核验": []}
times = []
usage = []
intervals = []
for row in rows:
    rid = row["id"]
    q, s, f, end = (dt(row[k]) for k in ("created_at","started_at","completed_at","workflow_resumed_at"))
    candidate = max(dt(i["createdAt"]) for page in cp[str(rid)] for i in page["items"] if i["status"]=="CANDIDATE_READY")
    check(q<=s<=candidate<=f<=end, "时间顺序异常")
    times.append([(s-q).total_seconds(),(f-s).total_seconds(),(end-q).total_seconds(),(candidate-s).total_seconds()])
    calls = [v for v in e["usage"] if v["run_id"]==rid and (v["input_tokens"] or v["output_tokens"])]
    verify = next(v for v in e["verificationAttempts"] if v["run_id"]==rid)
    verdict = next(v for v in e["verificationVerdicts"] if v["call_attempt_id"]==verify["call_attempt_id"])
    judge = next(v for v in calls if v["call_attempt_id"]==verify["call_attempt_id"])
    models = sorted((v for v in e["models"] if v["run_id"]==rid), key=lambda v:v["ordinal"])
    check([v["ordinal"] for v in models]==[1,2] and len(calls)==3, "调用数异常")
    result = [json.loads(v["response_json"]) for v in models]
    intervals.append((sum(v["latency_millis"] for v in result)/1000, (dt(verdict["created_at"])-dt(verify["created_at"])).total_seconds()))
    token = lambda v:(v["input_tokens"],v["output_tokens"])
    parts = list(map(token, result+[judge]))
    check(sorted(parts)==sorted(map(token,calls)), "模型账本与回执用量不一致")
    for phase, part in zip(phases,parts):
        phases[phase].append(part)
    usage.append(tuple(map(sum,zip(*parts))))
    step={i["step"]:dt(i["createdAt"]) for page in cp[str(rid)] for i in page["items"]}
    spans.append(((step[6]-s).total_seconds(),(step[4]-step[3]).total_seconds(),(step[8]-step[7]).total_seconds()))
    print(rid, "排队/执行/至流程恢复/至核验后交接点", [round(t,3) for t in times[-1]], "输入/输出",usage[-1])
totals = tuple(map(sum,zip(*usage)))
check(totals==(39758,14389)==(comp["after"]["inputTokens"],comp["after"]["outputTokens"]), "用量合计不匹配")
check(len(e["tools"])==5 and comp["after"]["totalModelCalls"]==15,"工具调用数或模型调用数异常")
avg = [mean(col) for col in zip(*times)]
check(round(avg[1],2)==16.08 and round(avg[3],2)==15.48, "Run 耗时或至核验后交接点耗时变化")
print("候选、检索步骤和最后校验平均秒数", [round(mean(x),3) for x in zip(*spans)])
print("执行/至核验后交接点均值",avg[1],avg[3], "每任务平均 Token",sum(totals)/5)
for name,parts in phases.items():
    print(name, "首单",parts[0],"输入输出合计",list(map(sum,zip(*parts))),"单次最高输出",max(v[1] for v in parts))
seconds = [mean(col) for col in zip(*intervals)]
check(round(sum(seconds),2)==14.76 and max(x[1] for x in phases["独立核验"])==2172,"核验窗口或输出变化")
print("主模型耗时/核验阶段均值",seconds)
archive = art/"memory-review-20261203/memory-neighbors-on-live-001.tar.gz"
with tarfile.open(archive,"r:gz") as tf:
    def archived(split, filename):
        return json.load(tf.extractfile(f"memory-neighbors-on-live-001/{split}/hybrid/retrieval/{filename}.json"))
    reports = [archived(split,"summary") for split in ["dev","calibration"]]
    idx = archived("dev","project-run")
    at = [sum(x["completeRequiredGroupsAtK"][str(k)] for x in reports) for k in (3,5,10)]
    delivered = sum(x["completeDeliveredRequiredGroups"] for x in reports)
check(at==[199,236,258] and delivered==277 and sum(x["cases"] for x in reports)==280,"Top K 统计不匹配")
fx = root / "docs/fixtures/knowledge/rag400-v3"
cache = read(fx/"embeddings/ark-vision-251215/embedding-cache.manifest.json")
check(len(read(fx/"knowledge-snapshot.json")["documents"])==idx["documents"]==30 and idx["chunks"]==860,"知识库快照不匹配")
check(cache["documentVectors"]==802 and cache["queryVectors"]==400 and cache["vectors"]==1202,"向量缓存不匹配")
print("Top3/5/10，补邻实际交付",at,delivered)
for rate in (4,8,16):
    print(rate,"次/分，平均槽需求近似、模型请求/分、Token/分、模型侧并发近似",round(rate*avg[3]/60,3),3*rate,round(rate*sum(totals)/5),round(rate*sum(seconds)/60,3))
# 同题配对，回答用量与评分模型分开。
def dev_pair(mode):
    label = f"memory-neighbors-{mode}-live-001"
    with tarfile.open(archive.parent / (label + ".tar.gz"), "r:gz") as tf:
        def get(path):
            return tf.extractfile(f"{label}/dev/hybrid/{path}")
        data = json.load(get("model/results.json"))
        ids = {x["caseId"] for x in data}
        answers = [json.loads(x) for x in get("model/answers.jsonl")]
        check(len(ids)==len(data)==len(answers)==200, "回答数量不一致")
        check(ids=={x["caseId"] for x in answers}, "回答题号不一致")
        amounts = tuple(sum(x["usage"][k] for x in answers) for k in ["prompt_tokens","completion_tokens"])
        retrieval=json.load(get("retrieval/summary.json"))
        passed={x["caseId"] for x in data if x["automaticPass"]}
        rows=json.load(get("retrieval/score.json"))["results"]
        visited={x["caseId"] for x in rows}
        eligible={x["caseId"] for x in rows if x["requiredGroupsCompleteReturned"]}
        check(visited==ids and len(rows)==len(ids), "检索与回答题号未对齐")
        counts=(len(eligible & passed),len(eligible - passed),len(passed - eligible),len(ids - (passed | eligible)))
        check(counts == {"off": (176,9,12,3), "on": (187,10,3,0)}[mode], "成对交叉表发生变化")
        if mode=="off":
            actual=Counter((x["scenarioType"],x["actualAction"],x["expectedAction"]) for x in data if x["caseId"] in passed - eligible)
            check(actual == {("OUT_OF_SCOPE","ABSTAIN","ABSTAIN"):8, ("INSUFFICIENT","ABSTAIN","ABSTAIN"):1, ("ANSWERABLE","ANSWER","ANSWER"):3}, "未齐却通过的题目分布变化")
        print("成对交叉表",mode,counts)
        print(mode, len(passed), amounts, sum(amounts), retrieval["latencyMs"])
        return ids,passed,amounts,retrieval["completeDeliveredRequiredGroups"]
before,after=dev_pair("off"),dev_pair("on")
check(before[0]==after[0] and (len(before[1]),len(after[1]))==(188,190),"评测对照批次不匹配")
check((len(after[1]-before[1]),len(before[1]-after[1]))==(9,7),"逐题增减不一致")
check((before[2],after[2])==((178159,77794),(450056,91069)),"回答用量变化")
check((before[3],after[3])==(185,197),"证据交付变化")
print("回答模型用量倍数", round(sum(after[2])/sum(before[2]),2))
check(sum(x[1]>2048 for x in phases["独立核验"])==3,"输出截断风险样本变化")
check(sum(t[2]<=30 for t in times)==2, "30 秒时限样本不符")
check(round(max(t[0] for t in times),2)==31.57 and round(max(t[2] for t in times),2)==45.84, "最长排队或恢复时间变化")
print("离线复算通过。时间为样本均值，容量为情景推演。")
