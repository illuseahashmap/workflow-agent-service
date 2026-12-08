package io.github.illuseahashmap.workflow.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.flowable.engine.ProcessEngineConfiguration;
import org.flowable.engine.delegate.ExecutionListener;
import org.junit.jupiter.api.Test;

/** Verify fixed business ownership independently of model outputs. */
class SupportDemoRoutingTest {
    @Test
    void allBranchesKeepFixedOwnersAndFailuresCannotReachTechnicalAcceptance() throws Exception {
        P17RoutingFixtureTest.withDatabase((url,user,password) -> {
            var configuration=ProcessEngineConfiguration.createStandaloneProcessEngineConfiguration();
            configuration.setJdbcDriver("org.postgresql.Driver").setJdbcUrl(url).setJdbcUsername(user)
                .setJdbcPassword(password).setDatabaseSchemaUpdate("true").setAsyncExecutorActivate(false);
            configuration.setBeans(Map.of("agentTaskExecutionListener",(ExecutionListener)e -> {}));
            var engine=configuration.buildProcessEngine();
            try {
                String bpmn=Files.readString(Path.of("../docs/fixtures/demos/support-escalation-v1/process.bpmn20.xml"))
                    .replace("__AGENT_VERSION_ID__","1").replace("__FIRST_LINE_OWNER__","l1-owner")
                    .replace("__SECOND_LINE_OWNER__","l2-owner").replace("__SERVICE_OWNER__","service-owner");
                engine.getRepositoryService().createDeployment().addString("support.bpmn20.xml",bpmn).deploy();
                record Sample(boolean failed,String decision,String task,String owner) {}
                for(var sample:java.util.List.of(
                    new Sample(false,"READY_FOR_L2","L2_ACCEPT","l2-owner"),
                    new Sample(false,"NEED_INFORMATION","L1_SUPPLEMENT","l1-owner"),
                    new Sample(false,"REVIEW_SERVICE_SCOPE","SERVICE_REVIEW","service-owner"),
                    new Sample(false,"unknown","SERVICE_REVIEW","service-owner"),
                    new Sample(true,"READY_FOR_L2","SERVICE_REVIEW","service-owner"),
                    new Sample(true,"NEED_INFORMATION","SERVICE_REVIEW","service-owner"))) {
                    var runtime=engine.getRuntimeService();
                    var process=runtime.startProcessInstanceByKey("support_escalation_demo_v1");
                    var wait=runtime.createExecutionQuery().processInstanceId(process.getId()).activityId("rag_precheck").singleResult();
                    runtime.trigger(wait.getId(),Map.of("agentReviewRequired",sample.failed(),"precheckDecision",sample.decision()));
                    var task=engine.getTaskService().createTaskQuery().processInstanceId(process.getId()).singleResult();
                    assertThat(task.getTaskDefinitionKey()).isEqualTo(sample.task());
                    assertThat(task.getAssignee()).isEqualTo(sample.owner());
                    engine.getTaskService().complete(task.getId());
                    assertThat(runtime.createProcessInstanceQuery().processInstanceId(process.getId()).count()).isZero();
                }
            } finally { engine.close(); }
        });
    }
}
