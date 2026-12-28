package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatResponse;
import com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus;
import com.waypoint.dto.myhr.MyHrTimesheetQueueSummary;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.service.WaviAnswerVerifier.Kind;
import com.waypoint.service.WaviAnswerVerifier.Problem;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * An answer that is right is shown as it was written, and one that is wrong or incomplete is still held back. These are
 * the causes behind answers that became worse from one evaluation to the next, each tested as a rule with invented
 * records: a complete answer written beside a page button was discarded and asked for again; a correction was told to read
 * where nothing could be read; a rule refused a true statement because it guessed whose value it is; an incomplete answer
 * was shown because nothing sent it to the evidence review; and results did not say what an answer needs.
 */
class WaviAnswerStabilityTest {

    // --- An answer written beside a page button ---------------------------------------------------------------------------

    private static final String RIGHT = "You can see 3 people.";
    private static final Map<String, Object> EMPLOYEES_PAGE = Map.of("page", "EMPLOYEES");

    @Test
    void aCompleteAnswerBesideItsPageButtonIsShownAsWritten() {
        var model = new Script(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                answerBeside("Basis: R1\n" + RIGHT, WaviTools.OPEN_PAGE, EMPLOYEES_PAGE), say("The full list is above."));
        MyHrChatResponse reply = chat(world(WaviEvaluationWorld.HR), model);
        assertThat(reply.message()).isEqualTo(RIGHT);
        assertThat(reply.actions()).contains("EMPLOYEES");
        // The answer is not asked for a second time.
        assertThat(model.calls).isEqualTo(2);
    }

    @Test
    void otherTextBesideAToolCallIsStillNoAnswer() {
        for (ClaudeChatClient.ToolTurn beside : List.of(
                // It does not say what it rests on, rests on nothing, or on a result that does not exist.
                answerBeside("Let me open that page: you can see 2 people.", WaviTools.OPEN_PAGE, EMPLOYEES_PAGE),
                answerBeside("Basis: none\nYou can see 2 people.", WaviTools.OPEN_PAGE, EMPLOYEES_PAGE),
                answerBeside("Basis: R7\nYou can see 2 people.", WaviTools.OPEN_PAGE, EMPLOYEES_PAGE),
                // The page does not exist, or records were still being read.
                answerBeside("Basis: R1\nYou can see 2 people.", WaviTools.OPEN_PAGE, Map.of("page", "NO_SUCH_PAGE")),
                answerBeside("Basis: R1\nYou can see 2 people.", WaviRecordTools.GET_TIMESHEETS, Map.of()))) {
            var model = new Script(call(WaviRecordTools.GET_PEOPLE, Map.of()), beside, say("Basis: R1\n" + RIGHT));
            assertThat(chat(world(WaviEvaluationWorld.HR), model).message()).as(beside.text()).isEqualTo(RIGHT);
            assertThat(model.calls).as(beside.text()).isEqualTo(3);
            // The model is not shown text the user never received.
            assertThat(model.sent.getLast()).as(beside.text()).doesNotContain("You can see 2 people", "Let me open that page");
        }
    }

    @Test
    void anAnswerBesideAPageButtonIsCheckedLikeAnyOther() {
        var model = new Script(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                answerBeside("Basis: R1\nYou can see 47 people.", WaviTools.OPEN_PAGE, EMPLOYEES_PAGE), say("Basis: R1\n" + RIGHT));
        assertThat(chat(world(WaviEvaluationWorld.HR), model).message()).isEqualTo(RIGHT);
        assertThat(model.rejected).singleElement().satisfies(rejection ->
                assertThat(rejection.problems()).containsExactly(new Problem(Kind.NUMBER, "47")));
    }

    // --- Corrections --------------------------------------------------------------------------------------------------------

    @Test
    void aCorrectionIsAskedToReadOnlyWhileItCan() {
        var model = new Script(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Basis: R1\nYou can see 47 people."),
                say("Basis: R1\nYou can see 48 people."), say("Basis: R1\n" + RIGHT));
        assertThat(chat(world(WaviEvaluationWorld.HR), model).message()).isEqualTo(RIGHT);
        assertThat(model.mayCallTools).containsExactly(true, true, true, false);
        String first = model.sent.get(2).substring(model.sent.get(1).length());
        String last = model.sent.get(3).substring(model.sent.get(2).length());
        assertThat(first).contains("call the tool in this reply").doesNotContain("No tool can be called any more");
        assertThat(last).contains("No tool can be called any more").doesNotContain("call the tool in this reply");
    }

    // --- What the records settle, and what only meaning can --------------------------------------------------------------------

    private static final Map<String, Object> OPEN = Map.of("status", "OPEN");

    /** What happens when the model gives this answer after reading HR's open timesheets; [P1] is Ravi and [P2] is Asha. */
    private static Script answered(String answer, String verdict) {
        var model = new Script(call(WaviRecordTools.GET_TIMESHEETS, OPEN), say("Basis: R1\n" + answer), say("Basis: R1\n3 are your own."));
        model.verdict = verdict;
        model.shown = chat(world(WaviEvaluationWorld.HR), model).message();
        return model;
    }

    @Test
    void aDoubtAboutWhoseValueItIsIsReviewedAndATrueStatementStaysAsWritten() {
        var model = answered("[P1]'s two timesheets are waiting for your review; the rest of their 120 h is approved.", "RECORD_SUPPORTED");
        assertThat(model.shown).isEqualTo("Ravi Teja's two timesheets are waiting for your review; the rest of their 120 h is approved.");
        assertThat(model.rejected).isEmpty();
        assertThat(model.calls).isEqualTo(2);
        // The review is told which value to check, and what the user's own role is.
        assertThat(model.reviews).singleElement().satisfies(review -> assertThat(review)
                .contains("120 in \"the rest of their 120 h is approved.\"", "The signed-in user's role is"));
    }

    @Test
    void aStatementTheReviewCannotConfirmIsNotShown() {
        for (String wrong : List.of("80 h of [P1]'s hours are approved.", "You have 7 timesheets waiting for your review.")) {
            var model = answered(wrong, "UNSUPPORTED: the result says otherwise.");
            assertThat(model.reviews).as(wrong).isNotEmpty();
            assertThat(model.shown).as(wrong).doesNotContain("80 h of", "7 timesheets waiting");
        }
    }

    @Test
    void whatTheRecordsSettleIsRefusedWithoutAReview() {
        for (String wrong : List.of("[P1] logged 47 h.", "[P1]'s timesheet for 2026-11-02 to 2026-11-08 is approved.")) {
            var model = answered(wrong, "RECORD_SUPPORTED");
            assertThat(model.shown).as(wrong).isEqualTo("3 are your own.");
            assertThat(model.reviews).as(wrong).isEmpty();
            assertThat(model.rejected).as(wrong).singleElement().satisfies(rejection ->
                    assertThat(rejection.problems()).allMatch(Problem::settled));
        }
    }

    @Test
    void theUsersShareIsStatedBesideTheWholeItBelongsTo() {
        var model = answered("4 timesheets are waiting on you.", "UNSUPPORTED");
        assertThat(model.shown).isEqualTo("4 timesheets are waiting on you.");
        assertThat(model.reviews).isEmpty();
        assertThat(model.sent.getLast()).contains("you 4 | someone else 3 | nobody (closed or no next step) 0 | all together 7.");
    }

    // --- Answers that leave something out ---------------------------------------------------------------------------------------

    private static List<Problem> reasons(String answer) {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult("Hours Overview within 2026-11-01 to 2026-11-30: 160 h in total (approved 112 h, submitted awaiting review 48 h).\n"
                + "Why Hours Overview for [P1] is less than their 7 timesheets overlapping the period added together: some hours on those "
                + "timesheets do not count. " + WaviRecordTools.NOT_COUNTED + "64 h on days outside the period (32 h of the timesheet "
                + "2026-10-26 to 2026-11-01, 32 h of the timesheet 2026-11-30 to 2026-12-06); 44 h inside the period on rejected "
                + "timesheets (44 h of the timesheet 2026-11-16 to 2026-11-22).");
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    @Test
    void aReasonLeftOutBesideAnotherOneIsADoubtForTheReview() {
        assertThat(reasons("[P1]'s total is lower because 64 h fall on days outside November."))
                .anySatisfy(problem -> {
                    assertThat(problem.token()).isEqualTo("left out: 44 h inside the period on rejected timesheets");
                    assertThat(problem.settled()).isFalse();
                });
        assertThat(reasons("64 h fall on days outside November and 44 h are on a rejected timesheet.")).isEmpty();
        // An answer that explains nothing leaves nothing out.
        for (String total : List.of("[P1]'s total for November is 160 h.", "160 h: 112 h approved and 48 h submitted.")) {
            assertThat(reasons(total)).as(total).isEmpty();
        }
    }

    @Test
    void anAnswerToAListThatNamesNoneOfItsRecordsIsReviewed() {
        Map<String, Object> list = Map.of("queue", "TIMESHEETS", "detail", "LIST");
        for (String vague : List.of("The 3 timesheets are listed above.", "3 timesheets are waiting for your review.")) {
            var model = new Script(call(WaviTools.GET_REVIEW_QUEUE, list), say("Basis: R1\n" + vague));
            chat(world(WaviEvaluationWorld.HR), model);
            assertThat(model.reviews).as(vague).isNotEmpty();
        }
        // Naming them, or having asked only for their number, needs no review.
        var named = new Script(call(WaviTools.GET_REVIEW_QUEUE, list), say("Basis: R1\n3 timesheets are waiting for your review:\n"
                + "- [P1]: 2026-11-02 to 2026-11-08\n- [P2]: 2026-11-02 to 2026-11-08\n- [P2]: 2026-10-26 to 2026-11-01"));
        assertThat(chat(world(WaviEvaluationWorld.HR), named).message()).contains("Asha Rao", "Ravi Teja");
        var counted = new Script(call(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "COUNT")),
                say("Basis: R1\n3 timesheets are waiting for your review."));
        assertThat(chat(world(WaviEvaluationWorld.HR), counted).message()).startsWith("3 timesheets");
        assertThat(named.reviews).isEmpty();
        assertThat(counted.reviews).isEmpty();
    }

    // --- What the results say ------------------------------------------------------------------------------------------------------

    private static String result(WaviEvaluationWorld world, String tool, Map<String, Object> input) {
        var model = new Script(call(tool, input), say("Basis: R1\nDone."));
        chat(world, model);
        return model.sent.get(1);
    }

    @Test
    void aCompanyAdminIsToldWhichPartOfEachQueueIsTheirs() {
        // One of the organization's 4 submitted timesheets is assigned to the Admin, and neither of the 2 profile changes.
        assertThat(result(admin(), WaviAgentTools.GET_WORK_TOTALS, Map.of())).contains(
                "4 submitted timesheets to review (1 assigned to you; 3 assigned to other reviewers, which you can also review as Company Admin)",
                "2 pending profile change requests (0 assigned to you; 2 assigned to other reviewers",
                "In total: 9 items waiting for your action. Of these, 2 are assigned to you (timesheets to review 1, profile change "
                        + "requests 0, document requests 1) and 7 to others, which you can also handle as Company Admin.");
        assertThat(result(admin(), WaviRecordTools.GET_TIMESHEETS, OPEN))
                .contains("Of the 4 you may decide as Company Admin, 1 is assigned to you and 3 to other reviewers.")
                .containsPattern("\\[P\\d] \\| 2026-10-26 to 2026-11-01 \\|.*awaiting your review as Company Admin \\(assigned to another reviewer\\)");
        assertThat(result(admin(), WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of()))
                .contains("Of the 2 you may decide as Company Admin, 0 are assigned to you and 2 to other reviewers.");
        // What waits on HR is HR's: there is nothing to tell apart.
        for (String tool : List.of(WaviAgentTools.GET_WORK_TOTALS, WaviRecordTools.GET_TIMESHEETS, WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS)) {
            assertThat(result(world(WaviEvaluationWorld.HR), tool, Map.of())).as(tool)
                    .doesNotContain("as Company Admin", "assigned to another reviewer", "other reviewers");
        }
    }

    @Test
    void everyReasonForHoursThatDoNotCountNamesAllItsTimesheets() {
        String result = result(world(WaviEvaluationWorld.EMPLOYEE), WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-10-06/2026-10-27"));
        // With rows, each timesheet's total is on its row; the sum is not stated.
        assertThat(result).contains("Why Hours Overview for you is less than your 5 timesheets overlapping the period "
                + "added together: some hours on those timesheets do not count. ").doesNotContain("184");
        // Without rows (aggregate output) the answer cannot see the totals: the plain sum and the difference are stated,
        // both computed by the server, so an answer never adds them up itself.
        assertThat(result(world(WaviEvaluationWorld.EMPLOYEE), WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-06/2026-10-27", "output", "AGGREGATE")))
                .contains("Why Hours Overview for you is less than your 5 timesheets overlapping the period added together "
                        + "(184 h, each timesheet's own total, not a figure of hours worked): 72 h on those timesheets do not count. ");
        // Each rejected timesheet says what became of its days: here 3 of them were resubmitted and count through it.
        assertThat(result).contains(WaviRecordTools.NOT_COUNTED + "32 h on days outside the period (8 h of the timesheet 2026-10-05 to 2026-10-11, "
                        + "24 h of the timesheet 2026-10-26 to 2026-11-01); 40 h inside the period on rejected timesheets (40 h of the "
                        + "timesheet 2026-10-12 to 2026-10-18 - resubmitted - 3 of its 5 days were submitted again in the timesheet "
                        + "2026-10-12 to 2026-10-14 submitted ")
                .contains(" which is SUBMITTED awaiting review - that submission already counts them in Hours Overview while it "
                        + "awaits review - its other days were not resubmitted).");
    }

    @Test
    void rejectedHoursOfAPeriodAreTheHoursOnItsDaysLikeEveryOtherStatus() {
        var employee = world(WaviEvaluationWorld.EMPLOYEE);
        // The rejected week 2026-10-12 to 2026-10-18 (5 days of 8 h) starts before 2026-10-14: its 3 days inside count.
        String crossing = result(employee, WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-14/2026-10-31", "status", "REJECTED", "output", "AGGREGATE"));
        assertThat(crossing).contains("REJECTED hours (hours recorded on rejected timesheets on days within 2026-10-14 to 2026-10-31",
                "Hours Overview never counts rejected hours): 24 h.");
        // It starts inside 2026-10-01 to 2026-10-13 but only 2 of its days are: 16 h, not its whole 40 h, which is stated
        // as the Timesheets page's figure for that range (the timesheets starting in it).
        String starting = result(employee, WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-01/2026-10-13", "status", "REJECTED", "output", "AGGREGATE"));
        assertThat(starting).contains("Hours Overview never counts rejected hours): 16 h.",
                "For reference, the Timesheets page lists 1 rejected timesheet for 2026-10-01 to 2026-10-13 (those whose period "
                        + "starts in it), whose own totals add up to 40 h including their days outside the period; the rejected "
                        + "hours on days in the period are the 16 h above.");
        // Aggregate output lists no rows, so what became of each rejected timesheet's days is stated in the summary.
        assertThat(starting).contains("What became of each rejected timesheet's days:\n- you | 2026-10-12 to 2026-10-18: resubmitted - "
                + "3 of its 5 days were submitted again in the timesheet 2026-10-12 to 2026-10-14");
        // Without a period, each rejected timesheet's own total, as before.
        assertThat(result(employee, WaviRecordTools.GET_TIMESHEETS, Map.of("status", "REJECTED", "output", "AGGREGATE")))
                .contains("REJECTED hours (hours recorded on rejected timesheets, each timesheet's own total; Hours Overview never "
                        + "counts rejected hours): 40 h.");
    }

    @Test
    void aRejectedTimesheetsRowSaysWhetherItsDaysWereSubmittedAgain() {
        assertThat(result(world(WaviEvaluationWorld.EMPLOYEE), WaviRecordTools.GET_TIMESHEETS, Map.of("status", "REJECTED")))
                .containsPattern("you \\| 2026-10-12 to 2026-10-18 \\| REJECTED .*\\| days after rejection: resubmitted - 3 of its 5 "
                        + "days were submitted again in the timesheet 2026-10-12 to 2026-10-14 submitted \\S+ which is SUBMITTED awaiting review");
        var rejected = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.EMPLOYEE, null, new MyHrTimesheetPeriodStatus(
                LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-22"), TimesheetStatus.REJECTED,
                java.time.LocalDateTime.of(2026, 11, 23, 9, 0)));
        assertThat(WaviRecordTools.afterRejection(rejected, List.of(rejected))).isEqualTo("not resubmitted - its days count 0 h in "
                + "Hours Overview or the latest earlier approved entry for the same day until the person corrects and resubmits them");
        var earlier = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.EMPLOYEE, null, new MyHrTimesheetPeriodStatus(
                LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-20"), TimesheetStatus.APPROVED,
                java.time.LocalDateTime.of(2026, 11, 20, 9, 0)));
        assertThat(WaviRecordTools.afterRejection(rejected, List.of(earlier, rejected))).as("an earlier submission is not a resubmission")
                .startsWith("not resubmitted");
        var corrected = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.EMPLOYEE, null, new MyHrTimesheetPeriodStatus(
                LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-20"), TimesheetStatus.APPROVED,
                java.time.LocalDateTime.of(2026, 11, 25, 9, 0)));
        assertThat(WaviRecordTools.afterRejection(rejected, List.of(rejected, corrected)))
                .startsWith("resubmitted - all 5 of its days were submitted again in the timesheet 2026-11-16 to 2026-11-20 submitted ")
                .endsWith(" which is APPROVED - that submission counts them in Hours Overview")
                .doesNotContain(",", ";", "(", ")");
        var colleague = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.COLLEAGUE, null, new MyHrTimesheetPeriodStatus(
                LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-20"), TimesheetStatus.APPROVED,
                java.time.LocalDateTime.of(2026, 11, 25, 9, 0)));
        assertThat(WaviRecordTools.afterRejection(rejected, List.of(rejected, colleague))).as("another person's days are not theirs")
                .startsWith("not resubmitted");
    }

    @Test
    void aComparisonStatesEachRangesOwnStatusSplitAndTheChangeInWords() {
        String result = result(world(WaviEvaluationWorld.EMPLOYEE), WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-11-02/2026-11-08", "compareTo", "2026-10-26/2026-11-01", "output", "AGGREGATE"));
        assertThat(result).contains("2026-11-02 to 2026-11-08 40 h; 2026-10-26 to 2026-11-01 40 h; the same in both ranges.",
                "By status: 2026-11-02 to 2026-11-08 (approved 0 h, submitted awaiting review 40 h); 2026-10-26 to 2026-11-01 "
                        + "(approved 40 h, submitted awaiting review 0 h).");
        assertThat(result(world(WaviEvaluationWorld.EMPLOYEE), WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-12/2026-10-18", "compareTo", "2026-10-19/2026-10-25", "output", "AGGREGATE")))
                .contains("2026-10-12 to 2026-10-18 24 h; 2026-10-19 to 2026-10-25 40 h; difference 16 h: 2026-10-19 to 2026-10-25 "
                        + "is 16 h higher than 2026-10-12 to 2026-10-18 (66.67% more than 2026-10-12 to 2026-10-18; "
                        + "2026-10-12 to 2026-10-18 is 40% less).");
    }

    @Test
    void nothingWaitingOnSomeoneElseIsSaidOnce() {
        var options = new WaviEvaluationWorld.Options();
        options.noTimesheets = true;
        assertThat(result(new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options), WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                .contains("Your own submissions and requests waiting on someone else: none.").doesNotContain("0 of your timesheets");
    }

    // --- Entry types ---------------------------------------------------------------------------------------------------------------

    /**
     * Hours Overview adds the hours of every entry type, as the page's Total hours does. The result states the split, so an
     * answer that gives the work and holiday hours apart, with the days that had hours, is shown as written.
     */
    @Test
    void anAnswerGivingWorkAndHolidayHoursApartIsShownAsWritten() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        var me = WaviEvaluationWorld.EMPLOYEE;
        List<com.waypoint.dto.myhr.TimesheetEntryResponse> entries = List.of(
                entry(LocalDate.of(2026, 11, 23), 8, com.waypoint.enums.TimesheetEntryType.WORK),
                entry(LocalDate.of(2026, 11, 24), 8, com.waypoint.enums.TimesheetEntryType.WORK),
                entry(LocalDate.of(2026, 11, 25), 0, com.waypoint.enums.TimesheetEntryType.SICK_LEAVE),
                entry(LocalDate.of(2026, 11, 26), 8, com.waypoint.enums.TimesheetEntryType.HOLIDAY),
                entry(LocalDate.of(2026, 11, 27), 6, com.waypoint.enums.TimesheetEntryType.WORK));
        TimesheetResponse week = new TimesheetResponse("ts-leave", me.userId(), me.employeeId(), me.name(), me.role(),
                WaviEvaluationWorld.HR.userId(), null, WaviEvaluationWorld.HR.name(),
                LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 27), entries, java.math.BigDecimal.valueOf(30), List.of(),
                TimesheetStatus.APPROVED, LocalDate.of(2026, 11, 28).atTime(9, 0), null, null, null, null, null, null);
        when(world.timesheets.listForUser(me.userId())).thenReturn(List.of(week));
        String answer = "In November 2026 you recorded 30 h: 22 h of work and 8 h for the holiday on 2026-11-26. "
                + "You have hours on 4 days, and 2026-11-25 is marked as sick leave with no hours.";
        var model = new Script(call(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE")),
                say("Basis: R1\n" + answer));
        assertThat(chat(world, model).message()).isEqualTo(answer);
        assertThat(model.rejected).isEmpty();
        assertThat(model.sent.getLast()).contains("Work 22 h on 3 days; Sick leave 0 h on 1 day (2026-11-25); "
                + "Holiday 8 h on 1 day (2026-11-26)");
    }

    private static com.waypoint.dto.myhr.TimesheetEntryResponse entry(LocalDate day, int hours,
                                                                     com.waypoint.enums.TimesheetEntryType type) {
        return new com.waypoint.dto.myhr.TimesheetEntryResponse(day, day.getDayOfWeek().name(),
                java.math.BigDecimal.valueOf(hours), type, null);
    }

    // --- Helpers --------------------------------------------------------------------------------------------------------------------

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    /** A scripted model: its turns in order, what each call was sent, and one verdict for every evidence review. */
    private static final class Script implements ClaudeChatClient.ToolConversation {
        private final List<ClaudeChatClient.ToolTurn> turns;
        private final List<String> sent = new ArrayList<>();
        private final List<Boolean> mayCallTools = new ArrayList<>();
        private final List<String> reviews = new ArrayList<>();
        private final List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
        private String verdict = "RECORD_SUPPORTED";
        private String shown;
        private int calls;

        private Script(ClaudeChatClient.ToolTurn... turns) {
            this.turns = List.of(turns);
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int maxOutputTokens) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviews.add(String.valueOf(messages));
                return say(verdict);
            }
            sent.add(String.valueOf(messages));
            mayCallTools.add(allowTools);
            return turns.get(Math.min(calls++, turns.size() - 1));
        }
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn call(String tool, Map<String, Object> input) {
        return answerBeside("", tool, input);
    }

    /** A turn that asks for a tool and has text beside that request. */
    private static ClaudeChatClient.ToolTurn answerBeside(String text, String tool, Map<String, Object> input) {
        String id = "call-" + tool;
        Map<String, Object> request = Map.of("type", "tool_use", "id", id, "name", tool, "input", input);
        return new ClaudeChatClient.ToolTurn(text, List.of(new ClaudeChatClient.ToolCall(id, tool, input)),
                text.isEmpty() ? List.of(request) : List.of(Map.of("type", "text", "text", text), request),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person) {
        return new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
    }

    /** The Company Admin's world, where HR's own submitted timesheet is assigned to the Admin. */
    private static WaviEvaluationWorld admin() {
        var world = world(WaviEvaluationWorld.ADMIN);
        String admin = world.actor.userId();
        TimesheetResponse own = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN, new MyHrTimesheetPeriodStatus(
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8), TimesheetStatus.SUBMITTED, LocalDate.of(2026, 11, 4).atTime(17, 0)));
        List<TimesheetResponse> visible = new ArrayList<>(world.timesheets.listForUser(admin));
        visible.add(own);
        Set<String> reviewable = new LinkedHashSet<>(world.records.reviewableSubmittedIds(admin));
        reviewable.add(own.id());
        when(world.timesheets.listForUser(admin)).thenReturn(visible);
        when(world.records.reviewableSubmittedIds(admin)).thenReturn(reviewable);
        when(world.timesheets.queueSummary(admin)).thenReturn(new MyHrTimesheetQueueSummary(4, 4, 10, 1));
        return world;
    }

    private static MyHrChatResponse chat(WaviEvaluationWorld world, Script model) {
        var loop = WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.observeRejections(model.rejected::add);
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(loop);
        return world.service.chat(world.actor, "what is there to see?", List.of(), StampedHistory.SESSION);
    }
}
