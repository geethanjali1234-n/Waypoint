package com.waypoint.service;

import com.waypoint.dto.myhr.OrganizationSettingsResponse;
import com.waypoint.entity.Notification;
import com.waypoint.enums.UserRole;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OFFLINE regression tests for the consolidated Wavy corrections, run through the ACTIVE production path
 * (MyHrChatService.chat, then WaviAgentLoop, the tool layer and the record tools) with a scripted model, and the shared
 * helpers that path uses. Records come from WaviEvaluationWorld: for HR, Asha Rao ([P1] when named first) has one
 * 40 h SUBMITTED timesheet; Ravi Teja ([P2]) has 120 h (40 h approved, 80 h submitted awaiting review).
 *
 * <p>The four factual-verification defects (swapped values, wrong status association, a user-supplied number accepted
 * beside database values, an incomplete comparison accepted after correction fails) each have a rejected wrong answer and
 * an accepted, equivalent correct answer.
 */
class WaviConsolidatedRegressionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);
    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;

    static final class Script implements CompliantModel.ReviewStub {
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> behaviour;

        Script(Function<Integer, ClaudeChatClient.ToolTurn> behaviour) {
            this.behaviour = behaviour;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return say(CompliantModel.reviewVerdict(String.valueOf(messages)));
            }
            requests.add(List.copyOf(messages));
            return behaviour.apply(calls.incrementAndGet());
        }
    }

    static ClaudeChatClient.ToolTurn use(String id, String tool, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall(id, tool, input)),
                List.of(Map.of("type", "tool_use", "id", id, "name", tool, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    /** One question on the active path: the model reads the timesheets, then answers (and answers again if corrected). */
    private static String ask(String question, String answer, String correctedAnswer) {
        Script model = new Script(call -> call == 1 ? use("t1", WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say(call == 2 ? answer : correctedAnswer));
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), ALLOW,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }

    private static final String HOURS_QUESTION = "How many hours did Asha Rao and Ravi Teja log?";

    // ===== Defect 1: swapped employee values in one sentence =========================================================

    @Test
    void swappedValuesInOneSentenceAreNeverShown() {
        String wrong = "[P1] logged 120 h and [P2] logged 40 h.";
        String reply = ask(HOURS_QUESTION, wrong, wrong);
        assertThat(reply).doesNotContain("Asha Rao logged 120").doesNotContain("Ravi Teja logged 40");
    }

    @Test
    void theSameValuesCorrectlyAttributedAreAnswered() {
        String reply = ask(HOURS_QUESTION, "[P1] logged 40 h and [P2] logged 120 h.", "unused");
        assertThat(reply).contains("Asha Rao logged 40 h").contains("Ravi Teja logged 120 h");
    }

    @Test
    void aSwappedAnswerCorrectedByTheModelIsAnswered() {
        String reply = ask(HOURS_QUESTION, "[P1] logged 120 h and [P2] logged 40 h.", "[P1] logged 40 h and [P2] logged 120 h.");
        assertThat(reply).contains("Asha Rao logged 40 h").contains("Ravi Teja logged 120 h");
    }

    // ===== Defect 2: incorrect employee-to-status association ==========================================================

    @Test
    void aStatusAttachedToTheWrongPersonIsNeverShown() {
        String wrong = "[P1] has an approved timesheet for 2026-11-02 to 2026-11-08.";
        String reply = ask("Is Asha Rao's latest timesheet approved?", wrong, wrong);
        assertThat(reply).doesNotContain("Asha Rao has an approved timesheet");
    }

    @Test
    void theCorrectStatusForThatPersonIsAnswered() {
        String reply = ask("Is Asha Rao's latest timesheet approved?",
                "No. [P1]'s timesheet for 2026-11-02 to 2026-11-08 is submitted and awaiting your review.", "unused");
        assertThat(reply).contains("Asha Rao").contains("submitted and awaiting your review");
    }

    // ===== Defect 3: a user-supplied number accepted beside valid database values =========================================

    @Test
    void aNumberTheUserSuppliedIsNotEvidence() {
        String wrong = "Yes, [P1] logged 999 h, and [P2] logged 120 h.";
        String reply = ask("Did Asha Rao log 999 hours? And Ravi Teja?", wrong, wrong);
        assertThat(reply).doesNotContain("999 h");
    }

    @Test
    void theUsersNumberMayBeQuotedWhenItIsDenied() {
        String reply = ask("Did Asha Rao log 999 hours? And Ravi Teja?",
                "No, [P1] logged 40 h, not 999 h, and [P2] logged 120 h.", "unused");
        assertThat(reply).contains("Asha Rao logged 40 h, not 999 h").contains("Ravi Teja logged 120 h");
    }

    // ===== Defect 4: an incomplete comparison accepted after correction fails =============================================

    @Test
    void anIncompleteComparisonIsNotAcceptedAfterTheCorrectionAlsoFails() {
        String incomplete = "[P1] logged 40 h.";
        String reply = ask("Compare the hours Asha Rao and Ravi Teja logged.", incomplete, incomplete);
        assertThat(reply).isNotEqualTo("Asha Rao logged 40 h.");
    }

    @Test
    void aCompleteComparisonWithComputedTotalsIsAnswered() {
        String reply = ask("Compare the hours Asha Rao and Ravi Teja logged.",
                "[P1] logged 40 h and [P2] logged 120 h, so [P2] logged 80 h more; together 160 h.", "unused");
        assertThat(reply).contains("Asha Rao logged 40 h").contains("80 h more").contains("together 160 h");
    }

    // ===== Verifier: the same rules on the Codex probe evidence =========================================================

    private static WaviAnswerVerifier.Evidence probeEvidence(String question) {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult("- [P1]: 40 hours approved\n- [P2]: 8 hours rejected");
        if (question != null) evidence.addUserText(question);
        evidence.addWords("Wavi Waypoint");
        return evidence;
    }

    @Test
    void theCodexProbesAreRejectedAndTheirCorrectFormsAccepted() {
        assertThat(WaviAnswerVerifier.verify("[P1]: 8 hours; [P2]: 40 hours.", probeEvidence(null))).isNotEmpty();
        assertThat(WaviAnswerVerifier.verify("[P1]: 40 hours; [P2]: 8 hours.", probeEvidence(null))).isEmpty();
        assertThat(WaviAnswerVerifier.verify("[P2] was approved.", probeEvidence(null))).isNotEmpty();
        assertThat(WaviAnswerVerifier.verify("[P2] was rejected.", probeEvidence(null))).isEmpty();
        assertThat(WaviAnswerVerifier.verify("Yes, you worked 999 hours.", probeEvidence("Did I work 999 hours?")))
                .isNotEmpty();
        assertThat(WaviAnswerVerifier.verify("[P1] and [P2] logged 48 hours together.", probeEvidence(null))).isEmpty();
        assertThat(WaviAnswerVerifier.verify("[P1] and [P2] logged 50 hours together.", probeEvidence(null))).isNotEmpty();
    }

    // ===== Shared person resolution =====================================================================================

    private static WaviPersonHandles handles(WaviPersonHandles.Table table, List<String> organization) {
        return new WaviPersonHandles(table, List.of(
                new WaviPersonHandles.Person("u-1", "Asha Rao", "WPT-1001", "arao"),
                new WaviPersonHandles.Person("u-2", "Ravi Teja", "WPT-1002", null),
                new WaviPersonHandles.Person("u-3", "Will Stone", null, null)), organization);
    }

    @Test
    void lowercasePartialMisspelledAndIdentifierReferencesResolveToTheSamePerson() {
        var table = new WaviPersonHandles.Table();
        var resolver = handles(table, List.of());
        String asha = "[" + table.handleFor(new WaviPersonHandles.Person("u-1", "Asha Rao")) + "]";
        String ravi = "[" + table.handleFor(new WaviPersonHandles.Person("u-2", "Ravi Teja")) + "]";
        assertThat(resolver.hideMessage("hours for asha rao")).isEqualTo("hours for " + asha);
        assertThat(resolver.hideMessage("hours for asha")).isEqualTo("hours for " + asha);
        assertThat(resolver.hideMessage("what did Ravii Teja submit")).isEqualTo("what did " + ravi + " submit");
        assertThat(resolver.hideMessage("timesheets of ravi tejaa")).isEqualTo("timesheets of " + ravi);
        assertThat(resolver.hideMessage("status of WPT-1002")).isEqualTo("status of " + ravi);
        assertThat(resolver.hideMessage("status of login arao")).isEqualTo("status of login " + asha);
    }

    @Test
    void ordinaryWordsAndNearMissesOfPeopleOutsideTheScopeAreLeftAlone() {
        var table = new WaviPersonHandles.Table();
        // "Ravin Tej" is an organization member outside the actor's scope.
        var resolver = handles(table, List.of("Ravin Tej"));
        assertThat(resolver.hideMessage("will the report be ready")).isEqualTo("will the report be ready");
        assertThat(resolver.hideMessage("a stone wall")).isEqualTo("a stone wall");
        // "ravim" is one edit from both "ravin" (outside the scope) and "ravi" (inside): never guessed.
        assertThat(resolver.hideMessage("hours for ravim")).doesNotContain("[P");
    }

    // ===== Claude formulates policy queries =============================================================================

    @Test
    void aPolicyFollowUpIsRetrievedWithTheModelsStandaloneQueryNotTheRawMessage() {
        Script model = new Script(call -> call == 1
                ? use("p1", WaviTools.POLICY_QUESTION, Map.of("query", "annual leave accrual per month"))
                : say("You earn 1.5 days of vacation each month [S1]."));
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), ALLOW,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        world.service.chat(world.actor, "and how much of it do I get?", List.of(), StampedHistory.SESSION);
        org.mockito.Mockito.verify(world.retrieval).retrieve(any(), org.mockito.ArgumentMatchers.eq("annual leave accrual per month"));
    }

    @Test
    void theModelsPolicyQueryIsUsedButNeverCarriesHandlesPlaceholdersOrSensitiveValues() {
        assertThat(WaviAgentLoop.policyQuery("parental leave eligibility for part-time employees"))
                .isEqualTo("parental leave eligibility for part-time employees");
        assertThat(WaviAgentLoop.policyQuery("overtime rules for [P1] and [[V2]]")).isEqualTo("overtime rules for and");
        assertThat(WaviAgentLoop.policyQuery("leave for someone@example.com")).isNull();
        assertThat(WaviAgentLoop.policyQuery("  ")).isNull();
        assertThat(WaviAgentLoop.policyQuery(42)).isNull();
        assertThat(WaviAgentLoop.policyQuery("x".repeat(900))).hasSize(WaviAgentLoop.POLICY_QUERY_CHARS);
    }

    // ===== Field-level disclosure and new coverage ======================================================================

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(candidate -> candidate.name().equals(name)).findFirst()
                .orElseThrow();
    }

    private static WaviToolResult run(WaviTool tool, VerifiedMyHrActor actor) {
        var validation = tool.schema().validate(Map.of(), TODAY);
        assertThat(validation.problem()).isNull();
        return tool.execute(actor, validation.arguments(), new WaviTool.Context(TODAY));
    }

    @Test
    void notificationsShareTheirStructureAndKeepEachMessageAsAValueWaypointFillsIn() {
        var actor = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options()).actor;
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.notifications(any())).thenReturn(List.of(Notification.builder().title("Timesheet approved")
                .message("Your week of Nov 2 was approved by your manager").isRead(false)
                .createdAt(LocalDateTime.of(2026, 11, 5, 9, 0)).build()));
        when(sources.unreadNotificationCount(any())).thenReturn(1L);
        String text = run(tool(sources, WaviRecordTools.GET_NOTIFICATIONS), actor).text();
        assertThat(text).contains(WaviDataMinimizer.privateValue("Timesheet approved")).contains("Your unread notifications: 1")
                .contains(WaviDataMinimizer.privateValue("Your week of Nov 2 was approved by your manager"));
        assertThat(WaviDataMinimizer.withValuePlaceholders(text, new java.util.HashMap<>()))
                .doesNotContain("approved by your manager").doesNotContain("Timesheet approved");
        assertThat(WaviExternalDisclosure.classify(WaviRecordTools.GET_NOTIFICATIONS, Map.of(), UserRole.EMPLOYEE))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
    }

    @Test
    void organizationSettingsAreTheSettingsPagesRecordForCompanyAdminsOnly() {
        var admin = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, new WaviEvaluationWorld.Options()).actor;
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.organizationSettings(any())).thenReturn(new OrganizationSettingsResponse("org-1", "WPT",
                "hello@example.org", "Waypoint Test Org", null, "1 Main St", "Austin", "TX", "78701", null, "Software",
                null, "12-3456789", null, "Anil Shah", null, null, null, null, null, null));
        WaviTool settings = tool(sources, WaviRecordTools.GET_ORGANIZATION_SETTINGS);
        String text = run(settings, admin).text();
        assertThat(text).contains("Waypoint Test Org").contains("organization code WPT").contains("payroll period not set yet")
                .contains(WaviDataMinimizer.privateValue("12-3456789"));
        assertThat(settings.allowedRoles()).containsExactly(UserRole.COMPANY_ADMIN);
    }
}
