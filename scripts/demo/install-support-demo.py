"""Install the synthetic support demo through authenticated platform APIs; no SQL seeds."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import time
from urllib.parse import urlsplit
from xml.sax.saxutils import escape
import httpx

ROOT=Path(__file__).resolve().parents[2]
PACK=ROOT/'docs/fixtures/demos/support-escalation-v1'


def read(path):return json.loads(Path(path).read_text(encoding='utf-8-sig'))


def render(version, config):
    values={'__AGENT_VERSION_ID__':str(int(version)), '__FIRST_LINE_OWNER__':config['firstLineOwner'],
            '__SECOND_LINE_OWNER__':config['secondLineOwner'],'__SERVICE_OWNER__':config['serviceOwner']}
    text=(PACK/'process.bpmn20.xml').read_text(encoding='utf-8')
    for key,value in values.items():
        if not value or '${' in value or '#{' in value:raise ValueError('Owners must be fixed existing usernames')
        text=text.replace(key,escape(value,{'"':'&quot;',"'":'&apos;'}))
    return text


class Api:
    def __init__(self, config):
        u=urlsplit(config['baseUrl'])
        if u.username or u.password or u.query or u.fragment or (u.scheme!='https' and not(u.scheme=='http' and u.hostname in ('localhost','127.0.0.1','::1'))):
            raise ValueError('Use HTTPS or loopback HTTP, without URL credentials')
        self.client=httpx.Client(base_url=config['baseUrl'].rstrip('/'),timeout=30,follow_redirects=False)
    def call(self,method,path,body=None):
        headers={}
        if method!='GET':headers['X-XSRF-TOKEN']=self.call('GET','/auth/csrf')
        r=self.client.request(method,path,json=body,headers=headers)
        if r.status_code!=200:
            raise RuntimeError(f'{method} {path.split("?")[0]} failed HTTP {r.status_code}; inspect backend trace (credentials not logged)')
        return r.json()['data']
    def close(self):self.client.close()


def install(config, state_path, start_cases=False, after_upload=None):
    manifest=read(PACK/'manifest.json');state_path=Path(state_path)
    if ROOT==state_path.resolve() or ROOT in state_path.resolve().parents:raise ValueError('State belongs outside checkout')
    password=os.environ.get(config.get('passwordEnv','WORKFLOW_DEMO_ADMIN_PASSWORD'))
    if not password:raise ValueError('Set the password environment variable named in config')
    if not isinstance(config.get('providerId'),int) or config['providerId']<1 or not config.get('model','').strip() or '填写' in config['model']:
        raise ValueError('Fill an enabled provider ID and its actual model name')
    # Resolve fixed owners before any writes; model output never selects them.
    render(1,config)
    public={k:config[k] for k in ('baseUrl','username','providerId','model','firstLineOwner','secondLineOwner','serviceOwner')}
    identity=hashlib.sha256(json.dumps(public,sort_keys=True).encode()+b''.join(f.read_bytes() for f in sorted(PACK.iterdir()) if f.is_file())).hexdigest()
    state=read(state_path) if state_path.exists() else {'identity':identity}
    if state['identity']!=identity:raise ValueError('Demo configuration changed; keep old state, use a reviewed new installation')
    def save():
        state_path.parent.mkdir(parents=True,exist_ok=True)
        temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,ensure_ascii=False,indent=2)+'\n',encoding='utf-8');temp.replace(state_path)
    api=Api(config)
    try:
        api.call('POST','/auth/login',{'username':config['username'],'password':password})
        me=api.call('GET','/auth/me');owner_ids={me['userId']}
        if state.get('tenantCode',me['tenantCode'])!=me['tenantCode']:raise ValueError('Tenant changed')
        state['tenantCode']=me['tenantCode']
        for key in ('firstLineOwner','secondLineOwner','serviceOwner'):
            from urllib.parse import quote
            found=api.call('GET','/auth/directory/users?pageSize=100&keyword='+quote(config[key]))['records']
            exact=[r for r in found if r['username']==config[key]]
            if len(exact)!=1:raise ValueError('Fixed owner does not exist in tenant: '+key)
            owner_ids.add(exact[0]['userId'])
        providers=api.call('GET','/agent-providers/enabled')
        if not any(int(x['id'])==int(config['providerId']) for x in providers):raise ValueError('Configured provider is not enabled')
        if not state.get('definitionId'):
            existing=api.call('GET','/agents?keyword='+manifest['code'])['records']
            if any(x['code']==manifest['code'] for x in existing):raise ValueError('Existing demo found without installation state; do not overwrite')
        for name in manifest['documents']:
            content=(PACK/name).read_text(encoding='utf-8').replace('\r\n','\n')
            key='document:'+name
            if key not in state:
                state[key]=api.call('POST','/knowledge/documents',dict(sourceCode=manifest['sourceCode'],sourceName=manifest['name'],externalDocumentId=name,version=1,contentHash=hashlib.sha256(content.encode()).hexdigest(),content=content));save()
        if after_upload:after_upload()
        deadline=time.monotonic()+120
        while True:
            indexes=[x for x in api.call('GET','/knowledge/index-versions?status=ACTIVE') if x['sourceCode']==manifest['sourceCode']]
            jobs=api.call('GET','/knowledge/ingestion-jobs?pageSize=100')['records']
            required={state['document:'+n]['ingestionJobId'] for n in manifest['documents']}
            mine=[j for j in jobs if j['id'] in required]
            if any(j['status']=='FAILED' for j in mine):raise RuntimeError('Demo ingestion failed; inspect ingestion jobs')
            if indexes and len(mine)==len(required) and all(j['status']=='SUCCEEDED' for j in mine):break
            if time.monotonic()>deadline:raise RuntimeError('Ingestion not ready; enable ingestion worker and rerun with same state')
            time.sleep(1)
        index=max(indexes,key=lambda x:x['version'])
        for principal in owner_ids:api.call('POST','/knowledge/scope-grants',dict(principalId=principal,scopeCode=manifest['sourceCode']))
        if 'profile' not in state:
            state['profile']=api.call('POST','/knowledge/retrieval-profiles',dict(profileCode=manifest['code'],strategy='KEYWORD',maxResults=10,minimumScore=0,indexVersionId=index['id'],knowledgeScopes=[manifest['sourceCode']],indexBindings=[dict(sourceCode=manifest['sourceCode'],indexVersionId=index['id'])]));save()
        if not state.get('profilePublished'):
            api.call('POST',f"/knowledge/retrieval-profiles/{state['profile']['id']}/publish",{});state['profilePublished']=True;save()
        if 'definitionId' not in state:
            state['definitionId']=api.call('POST','/agents',dict(code=manifest['code'],name=manifest['name'],description='合成客户工单：RAG 查规范，固定负责人接单；不作自动审批',enabled=True))['id'];save()
        definition=state['definitionId']
        if 'versionId' not in state:
            state['versionId']=api.call('GET',f'/agents/{definition}/versions')[0]['id'];save()
        version=state['versionId']
        if not state.get('agentPublished'):
            api.call('PUT',f'/agents/versions/{version}/runtime',manifest['runtime'])
            api.call('POST',f'/agents/{definition}/versions/{version}',dict(executionMode='PLATFORM_AGENT',providerId=config['providerId'],modelName=config['model'],systemPrompt=(PACK/'system-prompt.txt').read_text(encoding='utf-8'),timeoutSeconds=120,failurePolicy='MANUAL_REVIEW',inputSchema=json.dumps(read(PACK/'input.schema.json')),outputSchema=json.dumps(read(PACK/'output.schema.json')),toolCodes=['knowledge_search'],retrievalProfileVersionId=state['profile']['id']))
            api.call('POST',f'/agents/{definition}/versions/{version}/publish',{});state['agentPublished']=True;save()
        if 'deployment' not in state:
            state['deployment']=api.call('POST','/workflow/management/process/deploy',dict(processDefinitionKey=manifest['code'],processDefinitionName=manifest['name'],bpmnXml=render(version,config)));save()
        api.call('POST','/workflow/management/process/definition/activate',dict(processDefinitionKey=manifest['code'],version=state['deployment']['version']))
        state['installed']=True;save()
        if start_cases:
            for case in read(PACK/'cases.json'):
                key='instance:'+case['caseId']
                if key not in state:
                    state[key]=api.call('POST','/workflow/process/start',dict(processDefinitionKey=manifest['code'],processDefinitionId=state['deployment']['processDefinitionId'],businessKey='demo-support-'+case['caseId'],variables={'ticket':case['ticket']}));save()
        return state
    finally:api.close()


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--config',type=Path,required=True);p.add_argument('--state',type=Path,required=True);p.add_argument('--start-cases',action='store_true',help='Start five synthetic instances; enabled real provider calls incur cost')
    a=p.parse_args()
    try:
        result=install(read(a.config),a.state,a.start_cases)
        print(json.dumps({'installed':result['installed'],'agentVersionId':result['versionId'],'processDefinitionId':result['deployment']['processDefinitionId']},ensure_ascii=False))
    except (ValueError,RuntimeError,httpx.HTTPError) as e:
        if isinstance(e,httpx.HTTPError):raise SystemExit('HTTP transport failure; inspect service connectivity, no credentials logged')
        raise SystemExit(str(e))
