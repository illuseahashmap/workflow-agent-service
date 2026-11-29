"""Inspect the authorized gateway without guessing embedding model identities."""
import json
from pathlib import Path
import httpx

root = Path(__file__).resolve().parent
cfg = json.loads((root / 'config/model-provider.json').read_text(encoding='utf-8-sig'))
report = {'baseUrl': cfg['baseUrl'], 'probes': []}
with httpx.Client(timeout=45, follow_redirects=False) as client:
    headers = {'Authorization': 'Bearer ' + cfg['apiKey']}
    for method, endpoint, payload in [
        ('GET', '/models', None),
        ('POST', '/embeddings', {'input': ['embedding capability probe']}),
    ]:
        item = {'method': method, 'path': endpoint}
        try:
            response = client.request(method, cfg['baseUrl'].rstrip('/') + endpoint,
                                      headers=headers, json=payload)
            item['status'] = response.status_code
            body = response.json()
            if endpoint == '/models' and response.is_success:
                item['models'] = [{'id': m.get('id'), 'object': m.get('object')}
                                  for m in body.get('data', [])]
            else:
                # This request deliberately omits model: discover validation/routing,
                # never pass a chat model off as an embedding model.
                safe = json.dumps(body, ensure_ascii=False).replace(cfg['apiKey'], '[REDACTED]')
                item['response'] = safe[:1600]
        except Exception as exc:
            item['errorType'] = type(exc).__name__
        report['probes'].append(item)
(root / 'logs/embedding-capability.json').write_text(
    json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
print(json.dumps(report, ensure_ascii=False, indent=2))
