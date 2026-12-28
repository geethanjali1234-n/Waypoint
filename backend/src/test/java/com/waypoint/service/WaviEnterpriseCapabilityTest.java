package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.ReportingManagerRef;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Capability-level checks: explicit facts instead of silent absence, one workflow definition for every count and list
 * of waiting work, verified history kept as verified, and figures from several modules attached to their own record.
 * Synthetic data only; no paid call.
 */
class WaviEnterpriseCapabilityTest {

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, WaviRecordToolsTest.Model model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        return world;
    }

    // --- 1. Factual grounding: a fact that exists is never presented as absent --------------------------------------

    @Test
    void anAssignedManagerWithoutANameIsStatedAsAssignedAndNoAssignmentAsNone() {
        var hr = WaviEvaluationWorld.HR;
        WaviRecordToolsTest.Model model = new WaviRecordToolsTest.Model(
                WaviRecordToolsTest.call(WaviRecordTools.GET_PEOPLE, Map.of()), WaviRecordToolsTest.say("Done."));
        var world = world(hr, model);
        var profile = world.employees.getOwnDetail(hr.userId());
        when(profile.reportingManager()).thenReturn(new ReportingManagerRef(WaviEvaluationWorld.ADMIN.userId(), null, null,
                "Company Admin", LocalDate.of(2026, 10, 21), null));
        world.service.chat(world.actor, "who is my reporting manager", List.of(), StampedHistory.SESSION);
        assertThat(model.lastResult()).contains("(you)", "reporting manager assigned (a Company Admin), name not recorded");

        WaviRecordToolsTest.Model none = new WaviRecordToolsTest.Model(
                WaviRecordToolsTest.call(WaviRecordTools.GET_PEOPLE, Map.of()), WaviRecordToolsTest.say("Done."));
        var unassigned = world(hr, none);
        when(unassigned.employees.getOwnDetail(hr.userId()).reportingManager()).thenReturn(null);
        unassigned.service.chat(unassigned.actor, "who is my reporting manager", List.of(), StampedHistory.SESSION);
        assertThat(none.lastResult()).contains("reporting manager none assigned");
    }

    // --- 2. Complete business retrieval: one workflow definition for counts and lists ------------------------------

    private static DocumentRequestResponse request(String id, String byUserId, String byName, String forUserId, String forName,
                                                   RequestedDocumentType type, String direction, DocumentRequestStatus status) {
        return new DocumentRequestResponse(id, byUserId, null, null, null, null, null, null, byName, UserRole.EMPLOYEE,
                forUserId, null, forName, UserRole.HR, type, type.name(), List.of(), null, null, null, direction,
                List.of(), List.of(), null, status, null, null, null, null, null, null,
                LocalDateTime.of(2026, 12, 1, 9, 0), null, null, null, false);
    }

    @Test
    void everyWorkflowStepAssignedToTheReviewerIsCountedAndListedTheSameWay() {
        var hr = WaviEvaluationWorld.HR;
        var employee = WaviEvaluationWorld.EMPLOYEE;
        var world = world(hr, new WaviRecordToolsTest.Model(WaviRecordToolsTest.say("Done.")));
        List<DocumentRequestResponse> requests = List.of(
                // prepare, revise after a Company Admin's return, and send after approval: all HR's own next step
                request("prepare", employee.userId(), employee.name(), hr.userId(), hr.name(),
                        RequestedDocumentType.EXPERIENCE_LETTER, DocumentRequestReminderRules.TO_MANAGER, DocumentRequestStatus.PENDING),
                request("revise", employee.userId(), employee.name(), hr.userId(), hr.name(),
                        RequestedDocumentType.EXPERIENCE_LETTER, DocumentRequestReminderRules.TO_MANAGER,
                        DocumentRequestStatus.RETURNED_FOR_CORRECTION),
                request("send", employee.userId(), employee.name(), hr.userId(), hr.name(),
                        RequestedDocumentType.EXPERIENCE_LETTER, DocumentRequestReminderRules.TO_MANAGER, DocumentRequestStatus.APPROVED),
                // waiting on a Company Admin's approval and on the employee: not HR's work
                request("approval", employee.userId(), employee.name(), hr.userId(), hr.name(),
                        RequestedDocumentType.EXPERIENCE_LETTER, DocumentRequestReminderRules.TO_MANAGER, DocumentRequestStatus.SUBMITTED),
                request("provide", hr.userId(), hr.name(), employee.userId(), employee.name(),
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, "TO_EMPLOYEE", DocumentRequestStatus.PENDING));
        when(world.documents.list(hr.userId())).thenReturn(requests);
        String list = world.service.reviewQueueItemsResponse(world.actor, WaviTools.ReviewQueue.DOCUMENT_REQUESTS).message();
        assertThat(list).startsWith("3 document requests").contains("for you to prepare", "for you to revise", "for you to send");
        long waitingOnMe = requests.stream()
                .filter(r -> WaviRecordTools.documentWaiter(world.actor, r) == WaviRecordTools.Waiter.ME).count();
        assertThat(waitingOnMe).isEqualTo(3);
    }

    // --- 3. Conversational integrity: verified history stays verified ---------------------------------------------

    @Test
    void earlierVerifiedAnswersAreNeverPresentedAsUnreliable() {
        assertThat(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE).contains("answered and verified")
                .doesNotContain("unavailable");
        String previous = WaviAgentLoop.previousLine(new WaviDialogueStore.State("turn-1", WaviRecordTools.GET_DOCUMENT_REQUESTS,
                Map.of("status", "OPEN"), java.time.Instant.now(), null, null, null));
        assertThat(previous).contains("verified when given", "never withdraw or doubt an earlier answer",
                "read current records before stating facts");
    }

    // --- 4. Multi-record reasoning: each figure attached to its own record and field --------------------------------

    private static WaviAnswerVerifier.Evidence hoursAndPayroll() {
        LocalDate from = LocalDate.of(2026, 11, 1), to = LocalDate.of(2026, 11, 30);
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult("""
                Per person:
                - [P3]: 160 h in 6 timesheets
                - [P2]: 124 h in 7 timesheets
                Records (newest first):
                - [P3] | 2026-11-23 to 2026-11-29 | APPROVED | 40 h
                - [P2] | 2026-11-16 to 2026-11-22 | REJECTED | 43 h
                """, true, List.of(
                new WaviToolResult.Row("[P3]", null, from, to, Map.of("hours", new BigDecimal("160"), "timesheets", new BigDecimal("6")), Map.of()),
                new WaviToolResult.Row("[P2]", null, from, to, Map.of("hours", new BigDecimal("124"), "timesheets", new BigDecimal("7")), Map.of()),
                new WaviToolResult.Row("[P3]", "APPROVED", LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 29), Map.of("hours", new BigDecimal("40")), Map.of()),
                new WaviToolResult.Row("[P2]", "REJECTED", LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 22), Map.of("hours", new BigDecimal("43")), Map.of())));
        evidence.addResult("""
                - [P3] | CORRECTION_REQUIRED | approved hours 152 | worked hours 160
                - [P2] | PARTIALLY_APPROVED | approved hours 108 | worked hours 116
                """, true, List.of(
                new WaviToolResult.Row("[P3]", "CORRECTION_REQUIRED", null, null, Map.of("approved hours", new BigDecimal("152"), "worked hours", new BigDecimal("160")), Map.of()),
                new WaviToolResult.Row("[P2]", "PARTIALLY_APPROVED", null, null, Map.of("approved hours", new BigDecimal("108"), "worked hours", new BigDecimal("116")), Map.of())));
        return evidence;
    }

    @Test
    void aComparisonAcrossTimesheetsAndPayrollIsSupportedFigureByFigure() {
        String answer = """
                - [P3]: 160 h in November, of which 152 h are approved.
                - [P2]: 124 h, of which 108 h are approved.
                [P3] has 36 h more than [P2].""";
        assertThat(WaviAnswerVerifier.verify(answer, hoursAndPayroll())).isEmpty();
    }

    @Test
    void aFigureGivenToTheWrongPersonOrTheWrongFieldIsStillCaught() {
        assertThat(WaviAnswerVerifier.verify("- [P2]: 152 h approved.", hoursAndPayroll()))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(WaviAnswerVerifier.verify("- [P3]: 152 h rejected.", hoursAndPayroll()))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
    }
}
