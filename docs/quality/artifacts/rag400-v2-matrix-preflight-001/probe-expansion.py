"""One non-benchmark request through the unmodified expansion preparation code."""
import importlib.util
import json
from pathlib import Path

root = Path(__file__).resolve().parent
directory = root / 'logs/expansion-preflight-001'
directory.mkdir(exist_ok=False)
queries = directory / 'input.jsonl'
queries.write_text(json.dumps({'caseId': 'PREFLIGHT-ONLY',
    'query': '如何查找电站设备故障日志？'}, ensure_ascii=False) + '\n', encoding='utf-8')
spec = importlib.util.spec_from_file_location('expansion',
    root / 'evaluation-v2/scripts/rag400/expansion-inputs.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
result = module.prepare(queries, directory / 'output', root / 'config/model-provider.json')
print(result.read_text(encoding='utf-8'))
