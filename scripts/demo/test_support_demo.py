import importlib.util,json,os,unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
import xml.etree.ElementTree as ET

spec=importlib.util.spec_from_file_location('demo',Path(__file__).with_name('install-support-demo.py'))
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
CONFIG=dict(baseUrl='http://localhost:8080',username='operator',passwordEnv='DEMO_TEST_PASSWORD',providerId=7,model='configured-model',firstLineOwner='alice',secondLineOwner='bob',serviceOwner='carol')

class FakeApi:
    calls=[]
    def __init__(self,c):pass
    def close(self):pass
    def call(self,method,path,body=None):
        self.calls.append((method,path,body))
        if path=='/auth/login':return {}
        if path=='/auth/me':return dict(userId='u0',tenantCode='demo')
        if path.startswith('/auth/directory/users'):
            name=path.split('keyword=')[1];return {'records':[dict(userId='u-'+name,username=name)]}
        if path=='/agent-providers/enabled':return [dict(id=7,type='OPENAI_COMPATIBLE')]
        if path.startswith('/agents?'):return {'records':[]}
        if path=='/knowledge/documents':return dict(id=1,ingestionJobId=1)
        if path.startswith('/knowledge/index-versions'):return [dict(id=4,version=1,sourceCode='support-escalation-demo-v1')]
        if path.startswith('/knowledge/ingestion-jobs'):return {'records':[dict(id=1,status='SUCCEEDED')]}
        if path=='/knowledge/retrieval-profiles':return {'id':5}
        if path=='/agents':return {'id':6}
        if path=='/agents/6/versions':return [{'id':8}]
        if path.endswith('/deploy'):return dict(processDefinitionId='p:1:x',version=1)
        if path.endswith('/process/start'):return {'processInstanceId':body['businessKey']}
        return {}

class DemoContract(unittest.TestCase):
    def test_fixed_assignees_and_safe_xml(self):
        xml=m.render(9,{**CONFIG,'firstLineOwner':'A&B"C'})
        root=ET.fromstring(xml);ns={'b':'http://www.omg.org/spec/BPMN/20100524/MODEL'}
        tasks={t.attrib['id']:t.attrib['{http://flowable.org/bpmn}assignee'] for t in root.findall('.//b:userTask',ns)}
        self.assertEqual(tasks,{'L1_SUPPLEMENT':'A&B"C','L2_ACCEPT':'bob','SERVICE_REVIEW':'carol'})
        for owner in ('${evil}','#{evil}',''):
            with self.assertRaises(ValueError):m.render(9,{**CONFIG,'serviceOwner':owner})

    def test_install_resume_and_start_once_without_secrets_in_state(self):
        FakeApi.calls=[]
        with TemporaryDirectory() as tmp,patch.object(m,'Api',FakeApi),patch.dict(os.environ,{'DEMO_TEST_PASSWORD':'secret-do-not-persist'}):
            state=Path(tmp)/'state.json'
            m.install(CONFIG,state,True)
            writes=len([x for x in FakeApi.calls if x[1]=='/agents' or x[1].endswith('/deploy') or x[1].endswith('/process/start')])
            m.install(CONFIG,state,True)
            self.assertEqual(writes,7)
            self.assertEqual(writes,len([x for x in FakeApi.calls if x[1]=='/agents' or x[1].endswith('/deploy') or x[1].endswith('/process/start')]))
            self.assertNotIn('secret-do-not-persist',state.read_text(encoding='utf-8'))
            with self.assertRaisesRegex(ValueError,'configuration changed'):m.install({**CONFIG,'secondLineOwner':'someone-else'},state)
            starts=[x[2] for x in FakeApi.calls if x[1].endswith('/process/start')]
            self.assertTrue(all(set(x['variables'])=={'ticket'} for x in starts))
            # Gold expectations never become model inputs or process variables.
            self.assertNotIn('expectedDecision',json.dumps(starts))

    def test_sample_schemas_and_gold_are_separate(self):
        schema=m.read(m.PACK/'input.schema.json')
        cases=m.read(m.PACK/'cases.json')
        self.assertEqual(len(cases),5)
        for c in cases:
            self.assertEqual(set(c['ticket']),set(schema['properties']['ticket']['required']))
            self.assertTrue(all(isinstance(v,str) for v in c['ticket'].values()))
        self.assertEqual({c['expectedTask'] for c in cases},{'L1_SUPPLEMENT','L2_ACCEPT','SERVICE_REVIEW'})

class VerifiedGraphDemo(unittest.TestCase):
    def test_same_provider_optional_small_model_and_safe_resume(self):
        spec = importlib.util.spec_from_file_location("graph", Path(__file__).with_name("install-support-graph-demo.py"))
        graph = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(graph)
        limits = dict(verified_configuration=True, context_tokens=65536, output_tokens=4096)
        config = dict(CONFIG, artifactDigest="a"*64)
        manifest = dict(artifact_digest=config["artifactDigest"], memory_policy_version=2,
                        models={"main":limits, "small":limits})
        source = dict(id=2, status="PUBLISHED", modelName="main", providerId=7,
                      outputSchema=json.dumps(m.read(m.PACK/"output.schema.json")), inputSchema="{}",
                      executionMode="PLATFORM_AGENT", failurePolicy="MANUAL_REVIEW", toolCodes=["knowledge_search"],
                      systemPrompt="test", timeoutSeconds=120, retrievalProfileVersionId=8)
        small = graph.verification_schema(source, dict(config, verificationModel="small"), manifest)
        self.assertEqual("small", json.loads(small)["x-graph-verification"]["model"])
        contract = m.read(m.PACK / "decision-contract.json")
        explained = json.loads(graph.verification_schema(source, dict(config, decisionContract=contract), manifest))
        self.assertEqual({"version": 2, "decisionContract": contract}, explained["x-graph-verification"])
        self.assertEqual(json.loads(small)["x-graph-memory"], explained["x-graph-memory"])
        keyed = json.loads(graph.verification_schema(source, dict(config, decisionContract=contract, verificationVersion=3), manifest))
        self.assertEqual(3, keyed["x-graph-verification"]["version"])
        self.assertEqual(explained["x-graph-memory"], keyed["x-graph-memory"])
        excerpts = json.loads(graph.verification_schema(source, dict(config, decisionContract=contract, verificationVersion=4), manifest))
        self.assertEqual({"version": 4, "decisionContract": contract}, excerpts["x-graph-verification"])
        self.assertEqual(explained["x-graph-memory"], excerpts["x-graph-memory"])
        repair = json.loads(graph.verification_schema(source, dict(config, toolArgumentRepairVersion=1), manifest))
        self.assertEqual({"version": 1}, repair.pop("x-graph-tool-argument-repair"))
        self.assertEqual(json.loads(graph.verification_schema(source, config, manifest)), repair)
        for invalid in (True, 0, 2, "1"):
            with self.assertRaises(ValueError):
                graph.verification_schema(source, dict(config, toolArgumentRepairVersion=invalid), manifest)
        with self.assertRaises(ValueError):
            graph.verification_schema(source, dict(config, decisionContract=contract, verificationVersion=5), manifest)
        with self.assertRaises(ValueError):
            graph.verification_schema(source, dict(config, verificationVersion=4), manifest)
        with self.assertRaises(ValueError):
            graph.verification_schema(source, dict(config, verificationVersion=3), manifest)
        with self.assertRaises(ValueError):
            graph.verification_schema(source, dict(config, verificationModel="unknown"), manifest)
        inherited = {**source, "outputSchema": json.dumps(repair | {"x-graph-tool-argument-repair": {"version": 1}})}
        self.assertNotIn("x-graph-tool-argument-repair", json.loads(graph.verification_schema(inherited, config, manifest)))
        class Api(FakeApi):
            calls = []
            runtime = {}
            target = {"id": 8, "status": "DRAFT"}
            def call(self, method, path, body=None):
                if path == "/agents/1/versions":
                    return [source]
                if path == "/agents/6/versions":
                    return [self.target]
                if path == "/agents/6/versions/8":
                    self.target.update(body)
                if path == "/agents/6/versions/8/publish":
                    self.target["status"] = "PUBLISHED"
                if path == "/agents/versions/8/runtime":
                    if method == "PUT":
                        self.runtime.update(body)
                    return self.runtime
                return super().call(method,path,body)
        with TemporaryDirectory() as tmp, patch.object(graph.base,"Api",Api), patch.dict(os.environ,{"DEMO_TEST_PASSWORD":"test"}):
            path = Path(tmp)/"state.json"
            for _ in range(2):
                graph.install(config, dict(definitionId=1,versionId=2),path,manifest,True)
            draft = next(b for _,p,b in Api.calls if p=="/agents/6/versions/8")
            self.assertEqual(7,draft["providerId"])
            self.assertEqual({"version":1},json.loads(draft["outputSchema"])["x-graph-verification"])
            starts = [b for _,p,b in Api.calls if p.endswith("/process/start")]
            self.assertEqual(5,len(starts))
            self.assertTrue(all(set(b["variables"])=={"ticket"} for b in starts))
            self.assertNotIn("expectedDecision",json.dumps(starts))
            self.assertNotIn("DEMO_TEST_PASSWORD",path.read_text())
            native = dict(definitionId=1,versionId=2)
            with self.assertRaisesRegex(ValueError,"Tenant differs"):
                graph.install(config, dict(native, tenantCode="other"),path,manifest,True)
            with self.assertRaisesRegex(ValueError,"require --verification-manifest"):
                graph.install(dict(config, verificationVersion=4),native,path)
            Api.runtime["maxModelCalls"] = 99
            with self.assertRaisesRegex(ValueError,"runtime differs"):
                graph.install(config,native,path,manifest,True)
            Api.target["outputSchema"] = "{}"
            with self.assertRaisesRegex(ValueError,"outputSchema differs"):
                graph.install(config,native,path,manifest,True)
            self.assertEqual(2,len([p for _,p,_ in Api.calls if p.endswith("/activate")]))

if __name__=='__main__':unittest.main()
