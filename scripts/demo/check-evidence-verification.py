"""Offline Java and installer checks. Only use an isolated PostgreSQL test server."""
import os
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[2]
tests = (
    "GraphPersistenceIntegrationTest#delegationPhysicalRetriesCannotSpendParentFinalCall+delegationUncertainModelCallBlocksReassignmentAndRemainsCounted+delegationExpiredBeforePickupStopsWithoutLoopingOrChargingParentAgain+delegationGrantLossBeforeChildModelStopsWithoutSending+delegationSharesOneSlotThroughBothCrashesAndBoundedReassignment+delegationPauseRevokesOldChildAndRootRevocationFinishesBoth+delegationBudgetLeavesTheParentItsLastTurnAndRejectsFailedEvidence+delegationCannotDeliverAfterSpecialistDisabled+isolatedVerification+composableToolPolicyRejectsInvalidRoutes+composableToolPolicyChecksReceiptsWithoutForcingOrder+composableToolPolicyRoutesPlansAndRecovers+composedPolicyReplaysAcknowledgedModelAfterPlanRevisionAndFencesStaleTool+replanConcurrentAcceptanceKeepsOneRevisionAndFencesStaleTools+replanSwitchIsAtomicRecoverableAndCannotResetLoopBudget+stagedToolPolicyIsEnforcedBeforeToolDispatchAndAgainAtValidation+oversizedFirstCallPersistsStopWithoutModelOrDelivery+memoryV2SearchPageReplayAndIndependentValidationBudget+acknowledgedCandidateSurvivesRestartAndCommitsExactlyOneCompletion+invalidToolArgumentsPersistStopWithoutWaitingForDeadline+toolArgumentRepairIsSingleDurableAndBudgeted+v2PermanentProviderRejectionPersistsStopAndCompletesWithoutAnotherModel+v1PermanentProviderRejectionPreservesLegacyWireBehavior+v2TransientProviderFailureDoesNotBecomeAPermanentStop,"
    "GraphToolPolicyTest,GraphDelegationPolicyTest,GraphDelegationGatewayTest,"
    "AgentOutputSchemaValidatorTest,"
    "ModelOutputBudgetTest,"
    "GraphToolArgumentRepairTest,"
    "GraphToolArgumentRepairFixedInputTest,"
    "GraphModelPromptTest,"
    "EvidenceVerificationTest,"
    "VerificationDecisionContractTest,"
    "VerificationQuoteContractTest,"
    "VerificationExcerptContractTest,"
    "GraphWorkingMemoryTest,"
    "MemoryContextAssemblerTest,"
    "GraphLoopDetectorTest,"
    "KnowledgeGraphEvidenceBridgeTest,"
    "RunEvidenceSnapshotIntegrationTest,"
    "GraphCompletionFlowableIntegrationTest,"
    "AgentDefinitionServiceImplTest,"
    "PlatformAdminBootstrapTest,"
    "PlatformAdminBootstrapRlsIntegrationTest"
)
env = os.environ.copy()
for suffix in ("URL", "USER", "PASSWORD"):
    value = env.get("WORKFLOW_LANGGRAPH_JDBC_" + suffix, "")
    if suffix != "PASSWORD" and not value:
        raise SystemExit("Set WORKFLOW_LANGGRAPH_JDBC_" + suffix + " for an isolated test instance")
    env["WORKFLOW_TEST_DATABASE_" + suffix] = value

subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "scripts/demo",
                "-p", "test_*.py"], cwd=root, check=True)
# A renamed method can disappear silently while another method in the class passes.
# Ignore stale reports left by earlier Maven executions.
before = {p: p.stat().st_mtime_ns for p in root.glob("*/target/surefire-reports/TEST-*.xml")}
wrapper = [str(root / "mvnw.cmd")] if os.name == "nt" else ["sh", str(root / "mvnw")]
subprocess.run([*wrapper, "-pl", "workflow-boot", "-am",
                "checkstyle:check@verify-java-conventions", "test", "-Dtest=" + tests,
                "-Dsurefire.failIfNoSpecifiedTests=false"], cwd=root, env=env, check=True)
count = 0
for spec in tests.split(","):
    name = spec.split("#")[0]
    reports = list(root.glob("*/target/surefire-reports/TEST-*." + name + ".xml"))
    if len(reports) != 1:
        raise SystemExit("Missing or ambiguous report for " + name)
    report = reports[0]
    if before.get(report) == report.stat().st_mtime_ns:
        raise SystemExit("Stale report for " + name)
    suite = ElementTree.parse(report).getroot()
    cases = suite.findall("testcase")
    if (not cases or len(cases) != int(suite.attrib["tests"])
            or any(int(suite.attrib[key]) for key in ("skipped", "errors", "failures"))):
        raise SystemExit("Incomplete test suite " + name)
    if "#" in spec:
        expected = set(spec.split("#")[1].split("+"))
        observed = {case.attrib["name"].split("(")[0].split("[")[0] for case in cases}
        if expected - observed:
            raise SystemExit(f"Missing methods in {name}: {sorted(expected - observed)}")
    count += len(cases)
print("Java tests passed without skips:", count)
