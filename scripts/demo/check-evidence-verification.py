"""Offline Java and installer checks. Only use an isolated PostgreSQL test server."""

import argparse
import os
import subprocess
import sys
from pathlib import Path
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument(
    "--with-delegation",
    action="store_true",
    help="Also check Worker isolation, cold recovery, capacity, migration and Spring HTTP handoff (Docker required)",
)
parser.add_argument(
    "--init-test-checkpoints",
    action="store_true",
    help="Apply the official checkpoint migrations to the disposable test DSN before delegation tests",
)
args = parser.parse_args()
if args.init_test_checkpoints and not args.with_delegation:
    parser.error("--init-test-checkpoints requires --with-delegation")

graph_cases = [
    "injectedToolObservationCannotExpandBusinessScopeOrPublishPartialBatch",
    "familySharesOneBudgetAcrossDelegationReplayAndReassignment",
    "familyOneUnitShortStopsBothBeforeSendingChild",
    "familyUnknownRetryUsesOneHoldPerAttemptAndSignedUsageSettlesOnce",
    "familyOverMeteredResponseIsRecordedAndStopsBeforeBusinessAcceptance",
    "familyPolicyRejectsMissingOrChangedTrustBeforeSend",
    "familyCompetingAttemptsCannotBothSpendTheLastAllowance",
    "familyRejectsUnfundedRootBeforeQueueing",
    "trustedReceiptWorkerCanSettleButTenantCannotReadEvidenceOrInsertUsage",
    "trustedReceiptSettlesObservedHttpAttemptAfterAmbiguousFailure",
    "trustedReceiptChecksActualBindingAndRetainsLegacyFence",
    "trustedReceiptSettlesOnceAndDetectsLateDisagreements",
    "trustedReceiptHonorsLocalReturnAndPreservesConflictingSignature",
    "trustedChildReceiptCannotAuthorizeReassignmentOrReplay",
    "trustedReceiptReservesEvidenceIdEvenWhenFirstClaimWasDisputed",
    "delegationRevocationDuringParentPreflightPreventsSendingExpertData",
    "delegationBindsExpertDecisionThroughFinalAcceptance",
    "delegationRechecksRevocationBetweenAckAndCommit",
    "delegationAmbiguousExpertStatusBlocksReassignment",
    "confirmedProviderRejectionReleasesOnlyItsPhysicalPermit",
    "confirmedVerifierRejectionReleasesOnlyItsPhysicalPermit",
    "delegationPhysicalRetriesCannotSpendParentFinalCall",
    "delegationUncertainModelCallBlocksReassignmentAndRemainsCounted",
    "delegationExpiredBeforePickupStopsWithoutLoopingOrChargingParentAgain",
    "delegationGrantLossBeforeChildModelStopsWithoutSending",
    "delegationSharesOneSlotThroughBothCrashesAndBoundedReassignment",
    "delegationPauseRevokesOldChildAndRootRevocationFinishesBoth",
    "delegationBudgetLeavesTheParentItsLastTurnAndRejectsFailedEvidence",
    "delegationCannotDeliverAfterSpecialistDisabled",
    "isolatedVerification",
    "composableToolPolicyRejectsInvalidRoutes",
    "composableToolPolicyChecksReceiptsWithoutForcingOrder",
    "composableToolPolicyRoutesPlansAndRecovers",
    "composedPolicyReplaysAcknowledgedModelAfterPlanRevisionAndFencesStaleTool",
    "replanConcurrentAcceptanceKeepsOneRevisionAndFencesStaleTools",
    "replanSwitchIsAtomicRecoverableAndCannotResetLoopBudget",
    "stagedToolPolicyIsEnforcedBeforeToolDispatchAndAgainAtValidation",
    "oversizedFirstCallPersistsStopWithoutModelOrDelivery",
    "memoryV2SearchPageReplayAndIndependentValidationBudget",
    "acknowledgedCandidateSurvivesRestartAndCommitsExactlyOneCompletion",
    "invalidToolArgumentsPersistStopWithoutWaitingForDeadline",
    "toolArgumentRepairIsSingleDurableAndBudgeted",
    "v2PermanentProviderRejectionPersistsStopAndCompletesWithoutAnotherModel",
    "v1PermanentProviderRejectionPreservesLegacyWireBehavior",
    "v2TransientProviderFailureDoesNotBecomeAPermanentStop",
]
suites = [
    "TextChunkerTest",
    "DocumentIngestionServiceTest",
    "PostgresKeywordChunkSearchAdapterTest",
    "SectionKeywordSearchIntegrationTest",
    "KeywordRetrieverTest",
    "GraphGatewayBackoffTest",
    "GraphFamilyPricesTest",
    "AgentRuntimeBindingFamilyBudgetTest",
    "GraphReceiptTrustTest",
    "GraphCallScopeTest",
    "ModelProviderWireTest",
    "GraphCallReconciliationControllerTest",
    "DelegationOutcomeTest",
    "ProviderUsageLimitTest",
    "LangChain4jOpenAiModelProviderAdapterTest",
    "OpenAiCompatibleModelProviderAdapterTest",
    "GraphToolPolicyTest",
    "GraphDelegationPolicyTest",
    "GraphDelegationGatewayTest",
    "AgentOutputSchemaValidatorTest",
    "ModelOutputBudgetTest",
    "GraphToolArgumentRepairTest",
    "GraphToolArgumentRepairFixedInputTest",
    "GraphModelPromptTest",
    "EvidenceVerificationTest",
    "VerificationDecisionContractTest",
    "VerificationQuoteContractTest",
    "VerificationExcerptContractTest",
    "GraphWorkingMemoryTest",
    "MemoryContextAssemblerTest",
    "GraphLoopDetectorTest",
    "KnowledgeGraphEvidenceBridgeTest",
    "KnowledgeSearchAgentToolTest",
    "RunEvidenceSnapshotIntegrationTest",
    "GraphCompletionFlowableIntegrationTest",
    "AgentDefinitionServiceImplTest",
    "PlatformAdminBootstrapTest",
    "PlatformAdminBootstrapRlsIntegrationTest",
]
env = os.environ.copy()
for suffix in ("URL", "USER", "PASSWORD"):
    value = env.get("WORKFLOW_LANGGRAPH_JDBC_" + suffix, "")
    if suffix != "PASSWORD" and not value:
        raise SystemExit(
            "Set WORKFLOW_LANGGRAPH_JDBC_" + suffix + " for an isolated test instance"
        )
    env["WORKFLOW_TEST_DATABASE_" + suffix] = value

if args.with_delegation:
    if not env.get("WORKFLOW_LANGGRAPH_CHECKPOINT_DSN"):
        raise SystemExit(
            "Set WORKFLOW_LANGGRAPH_CHECKPOINT_DSN for a disposable checkpoint database"
        )
    # The first cold-recovery probe must work even before any other test starts a Worker.
    import psycopg

    dsn = env["WORKFLOW_LANGGRAPH_CHECKPOINT_DSN"]
    if args.init_test_checkpoints:
        from workflow_agent_runtime.postgres import initialize_checkpoint_store

        initialize_checkpoint_store(dsn)
    with psycopg.connect(dsn, connect_timeout=5) as connection:
        ready = connection.execute(
            "SELECT to_regclass('checkpoints'), to_regclass('checkpoint_writes'), "
            "to_regclass('checkpoint_blobs'), to_regclass('checkpoint_migrations')"
        ).fetchone()
    if not ready or not all(ready):
        raise SystemExit(
            "Missing test checkpoint schema. For a disposable test database only, "
            "rerun with --with-delegation --init-test-checkpoints."
        )
    env["WORKFLOW_DELEGATION_HTTP_PROBE"] = "1"
    graph_cases.extend(
        [
            "admissionCountsBothBackendsPausedRunsAndTerminalRetriesAtomically",
            "admissionChargesNeitherConflictNoOpNorRolledBackSubmission",
            "reservationIsIdempotentImmutableAndExcludesNativeWorkers",
            "concurrentClaimHasExactlyOneWinner",
            "outstandingIncludesDeferredRevokedAndIdempotentReservations",
            "capacityConfigurationPreservesUsageAndRejectsStaleChanges",
            "capacityTenantOverridesControlDispatchAndPhysicalCalls",
            "capacityPlatformChangesClampOverridesAndUpdateInheritedAdmission",
            "capacityGatewayDefersWithoutCallingModelAndReleasesCompletedEnvelope",
            "physicalPlanRedirectRecoversAfterCrashBeforePermitRelease",
            "physicalCorrectionRedirectRecoversWithoutAnotherGrantOrToolSend",
            "physicalReturnedModelFreesSharedCapacityDespitePlanRejection",
            "physicalReturnedToolFreesCapacityBeforeOutputValidation",
            "physicalLateReturnReleasesOnlyItsEnvelopeAfterAuthorityLoss",
            "physicalUnknownSendCannotBeReleasedByGenerationOrLogicalReceipt",
            "physicalUnsentReleaseFencesOldSenderAndKeepsBudgetCharged",
            "physicalStoppedUnsentOrphanIsReleasedButLegacyPermitIsNotReclassified",
            "physicalDispatchRejectsWrongBudgetOrRequestAndFactsStayWorkerOnly",
            "physicalSendAndReleaseRaceHasExactlyOneSafeOutcome",
            "physicalSynchronousReturnAfterRevocationStillFreesEnvelope",
            "capacityMissingPolicyAndArgumentConflictsFailClosed",
            "recoveryClassifiesOrphansButNeverFreesUnknownRemoteCapacity",
            "v2BudgetReplaysDoNotChargeAndPolicyCannotChange",
            "toolTimeoutStopsDurablyAfterTwoPhysicalAttemptsWithoutReleasingUnknownCapacity",
            "permanentToolFailureStopsOnlyV2AndNeverInvokesAgain",
        ]
    )
    suites.extend(
        [
            "AgentRuntimeHealthMetricsRlsIntegrationTest",
            "MicrometerAgentRuntimeMetricsTest",
            "AgentRuntimeBindingIntegrationTest",
            "GraphPythonRecoveryIntegrationTest",
            "GraphGatewayIntegrationTest",
            "GraphHostConfigurationTest",
            "GraphHostControllerTest",
            "GraphCallRecoveryWorkerTest",
            "GraphToolGatewayTest",
            "AgentToolRegistryTest",
            "AgentArchitectureTest",
            "AgentRunOperationsServiceImplTest",
            "AgentRunQueryServiceImplTest",
            "AgentRunWorkerServiceImplTest",
            "SupportRagDemoHttpIntegrationTest",
            "PlatformMigrationNamingTest",
            "PlatformMigrationIntegrationTest",
            "FlywayMigrationConfigTest",
            "ProcurementTaskMemoryIntegrationTest",
            "GraphDualPurchaseFlowableIntegrationTest",
        ]
    )
    subprocess.run(
        [
            sys.executable,
            "-m",
            "pytest",
            "-q",
            "tests/test_worker.py",
            "tests/test_worker_polling.py",
            "tests/test_worker_isolated.py",
        ],
        cwd=root / "agent-runtime-langgraph",
        env=env,
        check=True,
    )

tests = ",".join(["GraphPersistenceIntegrationTest#" + "+".join(graph_cases), *suites])

subprocess.run(
    [
        sys.executable,
        "-m",
        "unittest",
        "discover",
        "-s",
        "scripts/demo",
        "-p",
        "test_*.py",
    ],
    cwd=root,
    check=True,
)
# A renamed method can disappear silently while another method in the class passes.
# Ignore stale reports left by earlier Maven executions.
before = {
    p: p.stat().st_mtime_ns for p in root.glob("*/target/surefire-reports/TEST-*.xml")
}
wrapper = [str(root / "mvnw.cmd")] if os.name == "nt" else ["sh", str(root / "mvnw")]
subprocess.run(
    [
        *wrapper,
        "-pl",
        "workflow-boot",
        "-am",
        "checkstyle:check@verify-java-conventions",
        "test",
        "-Dtest=" + tests,
        "-Dsurefire.failIfNoSpecifiedTests=false",
    ],
    cwd=root,
    env=env,
    check=True,
)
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
    if (
        not cases
        or len(cases) != int(suite.attrib["tests"])
        or any(int(suite.attrib[key]) for key in ("skipped", "errors", "failures"))
    ):
        raise SystemExit("Incomplete test suite " + name)
    if "#" in spec:
        expected = set(spec.split("#")[1].split("+"))
        observed = {case.attrib["name"].split("(")[0].split("[")[0] for case in cases}
        if expected - observed:
            raise SystemExit(
                f"Missing methods in {name}: {sorted(expected - observed)}"
            )
    count += len(cases)
print("Java tests passed without skips:", count)
