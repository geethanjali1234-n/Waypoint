package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.ProfileChangeRequestResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.ProfileChangeStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Record-level evidence (each listed record checked with everything its result line states) and the general
 * "waiting on" filter of the record tools, decided by the existing workflow rules. Synthetic data, no paid call.
 */
class WaviRecordLevelEvidenceAndWaitingOnTest {

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    private static VerifiedMyHrActor actor(WaviEvaluationWorld.Person person) {
        return new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options()).actor;
    }

    private static DocumentRequestResponse document(String id, String byUserId, String byName, String forUserId,
                                                    String forName, DocumentRequestStatus status) {
        return new DocumentRequestResponse(id, byUserId, null, null, null, null, null, null, byName, UserRole.EMPLOYEE,
                forUserId, null, forName, UserRole.EMPLOYEE, RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                "Employment verification letter", List.of(), null, null, null, null, List.of(), List.of(), null,
                status, null, null, null, null, null, null, LocalDateTime.of(2026, 11, 2, 9, 0), null, null, null, false);
    }

    private static TimesheetResponse sheet(String id, WaviEvaluationWorld.Person owner, String managerId, TimesheetStatus status,
                                           LocalDate start) {
        return new TimesheetResponse(id, owner.userId(), owner.employeeId(), owner.name(), owner.role(), managerId, null, null,
                start, start.plusDays(6), List.of(), BigDecimal.TEN, List.of(), status,
                status == TimesheetStatus.DRAFT ? null : start.plusDays(7).atStartOfDay(), null, null, null, null, null, null);
    }

    // --- C: who an open record waits on, from the existing workflow rules ---------------------------------------------

    @Test
    void anOpenDocumentRequestWaitsOnTheTakerOfItsWorkflowStep() {
        var admin = actor(WaviEvaluationWorld.ADMIN);
        var colleague = WaviEvaluationWorld.COLLEAGUE;
        var me = WaviEvaluationWorld.ADMIN;
        assertThat(WaviRecordTools.documentWaiter(admin, document("a", colleague.userId(), colleague.name(), me.userId(),
                me.name(), DocumentRequestStatus.PENDING))).isEqualTo(WaviRecordTools.Waiter.ME);
        assertThat(WaviRecordTools.documentWaiter(admin, document("b", me.userId(), me.name(), colleague.userId(),
                colleague.name(), DocumentRequestStatus.PENDING))).isEqualTo(WaviRecordTools.Waiter.OTHER);
        assertThat(WaviRecordTools.documentWaiter(admin, document("c", colleague.userId(), colleague.name(), me.userId(),
                me.name(), DocumentRequestStatus.FULFILLED))).isEqualTo(WaviRecordTools.Waiter.NONE);
    }

    @Test
    void aTimesheetWaitsOnItsOwnerUntilSubmittedAndThenOnItsReviewer() {
        var hr = WaviEvaluationWorld.HR;
        var report = WaviEvaluationWorld.EMPLOYEE;
        var reviewer = actor(hr);
        LocalDate monday = LocalDate.of(2026, 11, 2);
        TimesheetResponse submitted = sheet("s", report, hr.userId(), TimesheetStatus.SUBMITTED, monday);
        TimesheetResponse ownDraft = sheet("d", hr, null, TimesheetStatus.DRAFT, monday);
        TimesheetResponse ownSubmitted = sheet("o", hr, null, TimesheetStatus.SUBMITTED, monday.plusDays(7));
        TimesheetResponse reportDraft = sheet("r", report, hr.userId(), TimesheetStatus.DRAFT, monday.plusDays(7));
        TimesheetResponse approved = sheet("a", report, hr.userId(), TimesheetStatus.APPROVED, monday.minusDays(7));
        List<TimesheetResponse> all = List.of(submitted, ownDraft, ownSubmitted, reportDraft, approved);
        assertThat(WaviRecordTools.timesheetWaiter(reviewer, submitted, all)).isEqualTo(WaviRecordTools.Waiter.ME);
        assertThat(WaviRecordTools.timesheetWaiter(reviewer, ownDraft, all)).isEqualTo(WaviRecordTools.Waiter.ME);
        assertThat(WaviRecordTools.timesheetWaiter(reviewer, ownSubmitted, all)).isEqualTo(WaviRecordTools.Waiter.OTHER);
        assertThat(WaviRecordTools.timesheetWaiter(reviewer, reportDraft, all)).isEqualTo(WaviRecordTools.Waiter.OTHER);
        assertThat(WaviRecordTools.timesheetWaiter(reviewer, approved, all)).isEqualTo(WaviRecordTools.Waiter.NONE);
    }

    @Test
    void aPendingProfileChangeWaitsOnItsAssignedReviewer() {
        var hr = actor(WaviEvaluationWorld.HR);
        ProfileChangeRequestResponse assigned = mock(ProfileChangeRequestResponse.class);
        when(assigned.status()).thenReturn(ProfileChangeStatus.PENDING);
        when(assigned.requesterUserId()).thenReturn(WaviEvaluationWorld.EMPLOYEE.userId());
        when(assigned.assignedToUserId()).thenReturn(WaviEvaluationWorld.HR.userId());
        ProfileChangeRequestResponse own = mock(ProfileChangeRequestResponse.class);
        when(own.status()).thenReturn(ProfileChangeStatus.PENDING);
        when(own.requesterUserId()).thenReturn(WaviEvaluationWorld.HR.userId());
        when(own.assignedToUserId()).thenReturn(WaviEvaluationWorld.ADMIN.userId());
        ProfileChangeRequestResponse decided = mock(ProfileChangeRequestResponse.class);
        when(decided.status()).thenReturn(ProfileChangeStatus.APPROVED);
        when(assigned.id()).thenReturn("pc-assigned");
        when(own.id()).thenReturn("pc-own");
        // ProfileChangeRequestService decides who may approve or reject: Wavy follows its list, not a copy of the rule.
        java.util.Set<String> decidable = java.util.Set.of("pc-assigned");
        assertThat(WaviRecordTools.profileChangeWaiter(hr, assigned, decidable)).isEqualTo(WaviRecordTools.Waiter.ME);
        assertThat(WaviRecordTools.profileChangeWaiter(hr, own, decidable)).isEqualTo(WaviRecordTools.Waiter.OTHER);
        assertThat(WaviRecordTools.profileChangeWaiter(hr, decided, decidable)).isEqualTo(WaviRecordTools.Waiter.NONE);
        // A request the service no longer lets this user decide (reassigned) no longer waits on them.
        assertThat(WaviRecordTools.profileChangeWaiter(hr, assigned, java.util.Set.of())).isEqualTo(WaviRecordTools.Waiter.OTHER);
    }

    @Test
    void theModelChoosesTheFilterAndTheBackendAppliesItToTheRecords() {
        var admin = WaviEvaluationWorld.ADMIN;
        var colleague = WaviEvaluationWorld.COLLEAGUE;
        for (String filter : List.of("ME", "OTHERS")) {
            WaviRecordToolsTest.Model model = new WaviRecordToolsTest.Model(
                    WaviRecordToolsTest.call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of(WaviRecordTools.WAITING_ON, filter)),
                    WaviRecordToolsTest.say("Done."));
            var world = new WaviEvaluationWorld(admin, new WaviEvaluationWorld.Options());
            world.service.useWavyAiAuthorization(APPROVED);
            world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED,
                    WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
            List<DocumentRequestResponse> requests = new ArrayList<>();
            requests.add(document("mine", colleague.userId(), colleague.name(), admin.userId(), admin.name(), DocumentRequestStatus.PENDING));
            requests.add(document("theirs", admin.userId(), admin.name(), colleague.userId(), colleague.name(), DocumentRequestStatus.PENDING));
            requests.add(document("done", colleague.userId(), colleague.name(), admin.userId(), admin.name(), DocumentRequestStatus.FULFILLED));
            when(world.documents.list(admin.userId())).thenReturn(requests);
            world.service.chat(world.actor, "what is open", List.of(), StampedHistory.SESSION);
            String result = model.lastResult();
            assertThat(result).as(filter).contains("Document requests you can see that match: 1");
            assertThat(result).as(filter).contains("ME".equals(filter) ? "waiting on: you" : "assigned to [P");
            assertThat(result).as(filter).doesNotContain("FULFILLED |");
        }
    }

    // --- A: each record checked as a whole ---------------------------------------------------------------------------

    private static final String RESULT = """
            Document requests you can see that match: 2 (by status: PENDING 2).
            - for you | asked by [P2] | type EMPLOYMENT_VERIFICATION | PENDING | requested 2026-11-02 | next step: awaiting the requested document | waiting on: you
            - for [P3] | asked by you | type EMPLOYMENT_VERIFICATION | PENDING | requested 2026-11-05 | next step: awaiting the requested document | waiting on: [P3]
            """;

    private static WaviAnswerVerifier.Evidence evidence() {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(RESULT, true, List.of(
                new WaviToolResult.Row("you", "PENDING", null, null, Map.of(), Map.of("requested", LocalDate.of(2026, 11, 2))),
                new WaviToolResult.Row("[P3]", "PENDING", null, null, Map.of(), Map.of("requested", LocalDate.of(2026, 11, 5)))));
        return evidence;
    }

    @Test
    void aRecordsOtherPeopleAndItsStepSupportWhatTheAnswerSaysAboutThatRecord() {
        String answer = """
                Two requests are open:
                - [P2] asked for an employment verification letter on 2026-11-02.
                  It is waiting on you to provide the document.
                - You asked [P3] for one on 2026-11-05; it is waiting on [P3].""";
        assertThat(WaviAnswerVerifier.verify(answer, evidence())).isEmpty();
    }

    @Test
    void aValueAttachedToAnotherRecordsPeopleIsStillCaught() {
        String answer = "- [P2] asked for an employment verification letter on 2026-11-05.";
        assertThat(WaviAnswerVerifier.verify(answer, evidence()))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
    }

    @Test
    void aListItemAndItsContinuationAreOneUnitAndProseIsStillSentences() {
        assertThat(WaviAnswerVerifier.recordUnits("Intro. Second.\n- item one\n  continues here\n- item two\nAfter."))
                .containsExactly("Intro.", "Second.", "- item one\n  continues here", "- item two", "After.");
    }

    @Test
    void theToolsOwnStepWordingCountsAsTheStatusItStates() {
        String cited = "- for you | SUBMITTED | next step: awaiting Company Admin approval | waiting on: a Company Admin";
        assertThat(WaviAnswerVerifier.statusesNotIn("It is awaiting approval.", List.of(cited))).isEmpty();
        assertThat(WaviAnswerVerifier.statusesNotIn("It is pending with a Company Admin.", List.of(cited))).isEmpty();
        assertThat(WaviAnswerVerifier.statusesNotIn("It was rejected.", List.of(cited))).containsExactly("REJECTED");
    }
}
