package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.dto.myhr.TimesheetSupportingDocumentResponse;
import com.waypoint.entity.Notification;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.NotificationType;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.waypoint.service.WaviRecordToolsTest.Model;
import static com.waypoint.service.WaviRecordToolsTest.call;
import static com.waypoint.service.WaviRecordToolsTest.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * OFFLINE, no paid calls, synthetic records only. Capability-level corrections, each checked against the existing
 * Waypoint service rule it mirrors rather than against any particular question:
 * <ol>
 *   <li>Hours Overview is each person's consolidation over all their non-draft records (TimesheetEffectiveHours, as the
 *       Timesheets page computes it); a status filter chooses rows, never the calculation population;</li>
 *   <li>review authority states assigned versus authorized as TimesheetService.canReview enforces it, and the
 *       supporting-document requirement of review();</li>
 *   <li>open document requests are counted by DocumentRequestWorkflow step, separating approvals from preparation;</li>
 *   <li>I-983 requests whose form is not uploaded yet are counted, not dropped;</li>
 *   <li>the aggregate summaries of results that stay inside Waypoint carry counts and labels only, never free text.</li>
 * </ol>
 */
class WaviCapabilityCorrectionsTest {

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, Model model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        return world;
    }

    private static TimesheetResponse sheet(String id, WaviEvaluationWorld.Person person, String manager, String from,
                                           TimesheetStatus status, String updated, boolean document, double... hours) {
        List<TimesheetEntryResponse> entries = new ArrayList<>();
        LocalDate start = LocalDate.parse(from);
        for (int index = 0; index < hours.length; index++) {
            LocalDate day = start.plusDays(index);
            entries.add(new TimesheetEntryResponse(day, day.getDayOfWeek().name(), BigDecimal.valueOf(hours[index]), "work"));
        }
        BigDecimal total = entries.stream().map(TimesheetEntryResponse::hoursWorked).reduce(BigDecimal.ZERO, BigDecimal::add);
        LocalDateTime at = LocalDateTime.parse(updated);
        List<TimesheetSupportingDocumentResponse> documents = document
                ? List.of(new TimesheetSupportingDocumentResponse("doc", "support.pdf")) : List.of();
        return new TimesheetResponse(id, person.userId(), person.employeeId(), person.name(), person.role(), manager, null,
                null, start, start.plusDays(6), entries, total, documents, status, at, at, at, null, null, null, null);
    }

    // --- 1. Hours: the filter selects rows; the calculation population stays the person's records --------------------

    @Test
    void aStatusFilterNeverCountsAnApprovedWeekThatALaterSubmissionReplaced() {
        WaviEvaluationWorld.Person asha = WaviEvaluationWorld.EMPLOYEE;
        // Week of Oct 5: approved at 40 h, then corrected and resubmitted at 30 h (awaiting review). The Timesheets
        // page shows 30 h for that week; an "approved" filter must not bring the superseded 40 h back.
        List<TimesheetResponse> records = List.of(
                sheet("t1", asha, "hr-a1", "2026-10-05", TimesheetStatus.APPROVED, "2026-10-12T09:00", true, 8, 8, 8, 8, 8),
                sheet("t2", asha, "hr-a1", "2026-10-05", TimesheetStatus.SUBMITTED, "2026-10-14T09:00", true, 6, 6, 6, 6, 6),
                sheet("t3", asha, "hr-a1", "2026-10-12", TimesheetStatus.APPROVED, "2026-10-19T09:00", true, 8, 8, 8, 8, 8));
        TimesheetEffectiveHours.Result page = TimesheetEffectiveHours.computeViewHours(records,
                LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-31"));
        assertThat(page.total()).isEqualByComparingTo("70");

        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS,
                Map.of("status", "APPROVED", "period", "2026-10-01/2026-10-31")), say("Done."));
        var world = world(asha, model);
        when(world.timesheets.listForUser(asha.userId())).thenReturn(records);
        world.service.chat(world.actor, "approved hours in october", List.of(), StampedHistory.SESSION);
        String shown = model.lastResult();
        // The filter is the measure: approved hours are the days whose effective entry is approved (40 h), and the
        // all-status Hours Overview (70 h) is labelled as a reference, never as the answer.
        assertThat(shown).contains("APPROVED hours (Hours Overview days whose effective entry is APPROVED) within "
                                + "2026-10-01 to 2026-10-31: 40 h",
                        "all statuses for the same people: 70 h (approved 40 h, submitted awaiting review 30 h)",
                        "Rule: for each date", "Days entered in more than one submission in this range: 5")
                .doesNotContain("80 h", "on the filtered records only");
    }

    @Test
    void theStatedRuleAndSplitComeFromTheSharedCalculation() {
        assertThat(WaviRecordTools.HOURS_OVERVIEW_RULE).contains("most recently updated", "rejected", "never counted twice");
        assertThat(WaviRecordTools.hoursByStatus(Map.of(TimesheetStatus.APPROVED, new BigDecimal("12.50"))))
                .isEqualTo(" (approved 12.5 h, submitted awaiting review 0 h)");
        assertThat(WaviRecordTools.hoursByStatus(Map.of())).isEmpty();
    }

    // --- 2. Review authority: assigned versus authorized --------------------------------------------------------------

    @Test
    void reviewAuthorityFollowsTheTimesheetServiceRule() {
        WaviEvaluationWorld.Person asha = WaviEvaluationWorld.EMPLOYEE;
        WaviEvaluationWorld.Person ravi = WaviEvaluationWorld.COLLEAGUE;
        List<TimesheetResponse> submitted = List.of(
                sheet("a", asha, WaviEvaluationWorld.HR.userId(), "2026-10-05", TimesheetStatus.SUBMITTED, "2026-10-12T09:00", true, 8),
                sheet("b", ravi, "someone-else", "2026-10-05", TimesheetStatus.SUBMITTED, "2026-10-12T09:00", false, 8),
                sheet("c", ravi, "someone-else", "2026-09-28", TimesheetStatus.APPROVED, "2026-10-05T09:00", true, 8));

        var admin = world(WaviEvaluationWorld.ADMIN, new Model(say("x")));
        assertThat(WaviRecordTools.reviewAuthority(admin.actor, submitted))
                .contains("of 2 submitted timesheet(s) of other people here, you may approve or reject 2",
                        "you are the reporting manager for 0", "any organization timesheet",
                        "1 of them have no supporting document");

        var hr = world(WaviEvaluationWorld.HR, new Model(say("x")));
        assertThat(WaviRecordTools.reviewAuthority(hr.actor, submitted))
                .contains("you may approve or reject 1", "reporting manager for 1", "active reporting assignment",
                        "whatever the employee's account status");

        var employee = world(asha, new Model(say("x")));
        assertThat(WaviRecordTools.reviewAuthority(employee.actor, submitted)).isEmpty();
    }

    // --- 3. Documents by next step ------------------------------------------------------------------------------------

    private static DocumentRequestResponse document(int index, WaviEvaluationWorld.Person by, WaviEvaluationWorld.Person to,
                                                    String direction, RequestedDocumentType type,
                                                    DocumentRequestStatus status, String original) {
        return new DocumentRequestResponse("dr-" + index, by.userId(), null, null, null, null, null, null, by.name(),
                by.role(), to.userId(), null, to.name(), to.role(), type, "Request " + index, List.of(), null, null, null,
                direction, List.of(), List.of(), null, status, null, null, null, null, null, null,
                LocalDateTime.of(2026, 11, 1, 9, 0).plusHours(index), null, null, original, false);
    }

    @Test
    void openRequestsAreCountedByNextStepSeparatingApprovals() {
        var admin = world(WaviEvaluationWorld.ADMIN, new Model(say("x")));
        List<DocumentRequestResponse> requests = List.of(
                document(1, WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.ADMIN, "TO_MANAGER",
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, DocumentRequestStatus.SUBMITTED, null),
                document(2, WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.ADMIN, "TO_MANAGER",
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, DocumentRequestStatus.PENDING, null),
                document(3, WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.ADMIN, "TO_MANAGER",
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, DocumentRequestStatus.FULFILLED, null));
        String steps = WaviRecordTools.documentSteps(admin.actor, requests);
        assertThat(steps).startsWith("Open requests by next step: ")
                .contains(DocumentRequestWorkflow.describe(DocumentRequestWorkflow.Step.ADMIN_APPROVAL) + " 1",
                        DocumentRequestWorkflow.describe(DocumentRequestWorkflow.Step.PREPARE) + " 1")
                .doesNotContain("closed 1");
        // Whatever the counts, the approvals and the other actions waiting on the user add up to what waits on them.
        assertThat(steps).containsPattern("Waiting on you: (\\d+)");
    }

    // --- 4. I-983 requests without an uploaded form -------------------------------------------------------------------

    @Test
    void anI983RequestWithoutAnUploadedFormIsCountedNotDropped() {
        var hr = world(WaviEvaluationWorld.HR, new Model(say("x")));
        List<DocumentRequestResponse> requests = List.of(
                document(1, WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE, "TO_EMPLOYEE",
                        RequestedDocumentType.I983, DocumentRequestStatus.PENDING, null),
                document(2, WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE, "TO_EMPLOYEE",
                        RequestedDocumentType.I983, DocumentRequestStatus.SUBMITTED, "doc-1"));
        String summary = WaviRecordTools.i983Summary(hr.actor, requests, 1);
        assertThat(summary).contains("I-983 requests matching: 2", "form not uploaded yet: 1", "PENDING 1", "SUBMITTED 1",
                        "open by next step: ")
                .doesNotContain(WaviEvaluationWorld.EMPLOYEE.name(), WaviEvaluationWorld.HR.name(), "Request 1");
    }

    // --- 5. Summaries that may reach the model: counts and labels only ------------------------------------------------

    @Test
    void theNotificationSummaryCarriesNoTitleMessageOrName() {
        Notification unread = new Notification();
        unread.setTitle("Asha Rao submitted a timesheet");
        unread.setMessage("Private note about Asha Rao's medical leave");
        unread.setNotificationType(NotificationType.values()[0]);
        unread.setRelatedEntityType("TIMESHEET");
        unread.setIsRead(false);
        unread.setCreatedAt(LocalDateTime.of(2026, 12, 9, 10, 0));
        Notification read = new Notification();
        read.setTitle("Free text");
        read.setNotificationType(NotificationType.values()[0]);
        read.setRelatedEntityType("free text with spaces");
        read.setIsRead(true);
        read.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        String summary = WaviRecordTools.notificationSummary(List.of(unread, read), 1);
        assertThat(summary).contains("Unread notifications: 1", "recent notifications shown: 2",
                        NotificationType.values()[0].name() + " 2", "by related record type: TIMESHEET 1",
                        "newest created 2026-12-09", "oldest shown created 2026-12-01")
                .doesNotContain("Asha", "medical", "Free text", "free text");
    }

    @Test
    void theEvidenceReviewTreatsAWithheldResultsStatedTotalsAsEvidence() {
        assertThat(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT)
                .contains("A WITHHELD result was read successfully", "stated totals support exactly those",
                        "any other detail attributed to it is unsupported");
    }
}
