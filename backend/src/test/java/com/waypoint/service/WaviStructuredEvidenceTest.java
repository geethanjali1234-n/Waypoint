package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The verifier takes which person, status, period and date a figure belongs to from the typed rows the record tools
 * return, not from how the rows were rendered as text.
 */
class WaviStructuredEvidenceTest {

    private static final LocalDate MON = LocalDate.of(2026, 11, 2);
    private static final LocalDate SUN = LocalDate.of(2026, 11, 8);

    private static WaviToolResult.Row sheet(String subject, String status, String hours, Map<String, LocalDate> dates,
                                            Map<String, BigDecimal> more) {
        Map<String, BigDecimal> figures = new java.util.LinkedHashMap<>(more);
        figures.put("hours", new BigDecimal(hours));
        return new WaviToolResult.Row(subject, status, MON, SUN, figures, dates);
    }

    private static List<WaviAnswerVerifier.Problem> check(String answer, String shown, List<WaviToolResult.Row> rows) {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(shown, true, rows);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    private static final String TWO_ROWS = """
            Timesheets you can see that match: 2.
            Records (newest first):
            - [P1] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
            - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 32 h""";

    @Test
    void aFigureStatedForTheWrongPersonIsRejectedFromTheTypedRows() {
        List<WaviToolResult.Row> rows = List.of(sheet("[P1]", "APPROVED", "40", Map.of(), Map.of()),
                sheet("[P2]", "SUBMITTED", "32", Map.of(), Map.of()));
        assertThat(check("[P2] logged 40 hours that week.", TWO_ROWS, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(check("[P1] logged 40 hours that week.", TWO_ROWS, rows)).isEmpty();
    }

    @Test
    void theTypedStatusGovernsNotTheRenderedText() {
        // The rendering says APPROVED, the record's typed status is SUBMITTED: the record's own field decides.
        List<WaviToolResult.Row> rows = List.of(sheet("[P1]", "SUBMITTED", "40", Map.of(), Map.of()),
                sheet("[P2]", "APPROVED", "32", Map.of(), Map.of()));
        assertThat(check("[P1] has 40 approved hours.", TWO_ROWS, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(check("[P1] has 40 submitted hours.", TWO_ROWS, rows)).isEmpty();
    }

    @Test
    void aStatusBesideAFigureMustBeThatFiguresOwnMetricNotAnAllStatusTotal() {
        // One person's per-status facts: 80 h is the total over every status, 40 h the approved part.
        Map<String, BigDecimal> facts = new java.util.LinkedHashMap<>();
        facts.put("hours", new BigDecimal("80"));
        facts.put("approved hours", new BigDecimal("40"));
        facts.put("submitted hours", new BigDecimal("40"));
        List<WaviToolResult.Row> rows = List.of(new WaviToolResult.Row("[P1]", null, MON, SUN, facts, Map.of()));
        String shown = "Hours Overview within 2026-11-02 to 2026-11-08: 80 h in total (approved 40 h, submitted 40 h).\n"
                + "- [P1]: 80 h";
        // The total called approved, in the record list or in the summary sentence: rejected as a misattribution.
        assertThat(check("[P1] has 80 h approved.", shown, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(check("Approved hours: 80 h.", shown, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
        // The same facts stated correctly pass: the total with its breakdown, each part with its own status.
        assertThat(check("[P1] has 80 h in total (40 h approved, 40 h submitted).", shown, rows)).isEmpty();
        assertThat(check("Approved hours: 40 h of the 80 h total.", shown, rows)).isEmpty();
        assertThat(check("[P1] has 80 h, of which 40 h are approved.", shown, rows)).isEmpty();
    }

    @Test
    void theServersRankingAndAComparisonWithTheAverageAreCommunicatedAsComputed() {
        Map<String, BigDecimal> first = new java.util.LinkedHashMap<>();
        first.put("hours", new BigDecimal("48"));
        first.put("approved hours", new BigDecimal("40"));
        first.put("submitted hours", new BigDecimal("8"));
        Map<String, BigDecimal> second = new java.util.LinkedHashMap<>();
        second.put("hours", new BigDecimal("36"));
        second.put("approved hours", new BigDecimal("36"));
        List<WaviToolResult.Row> rows = List.of(new WaviToolResult.Row("[P2]", null, MON, SUN, first, Map.of()),
                new WaviToolResult.Row("[P3]", null, MON, SUN, second, Map.of()));
        String shown = "People with Hours Overview: 2; average per person 42 h; highest [P2] 48 h; lowest [P3] 36 h.\n"
                + "Ranking, TOP 2 of 2 people by Hours Overview (computed over all of them):\n"
                + "- [P2]: 48 h (APPROVED 40 h, SUBMITTED 8 h), matching rows: 1 timesheet\n"
                + "- [P3]: 36 h (APPROVED 36 h), matching rows: 1 timesheet";
        assertThat(kinds("Top 2 by hours:\n1. [P2] - 48 h (40 h approved, 8 h submitted)\n2. [P3] - 36 h", shown, rows))
                .isEmpty();
        // Each person's figure compared with the average the server computed is theirs.
        assertThat(kinds("[P2] logged 48 h, 6 h above the average of 42 h.", shown, rows)).isEmpty();
        assertThat(kinds("[P2] logged 12 h more than [P3].", shown, rows)).isEmpty();
        // A ranking with the people's figures swapped is not what the server computed.
        assertThat(kinds("1. [P2] - 36 h\n2. [P3] - 48 h", shown, rows)).contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
        // The average is no one's own figure.
        assertThat(kinds("[P3] logged 42 h.", shown, rows)).isNotEmpty();
    }

    /** As the agent checks an answer: with Waypoint's own vocabulary (day names, statuses) known. */
    private static List<WaviAnswerVerifier.Kind> kinds(String answer, String shown, List<WaviToolResult.Row> rows) {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        evidence.addResult(shown, true, rows);
        return WaviAnswerVerifier.verify(answer, evidence).stream().map(WaviAnswerVerifier.Problem::kind).toList();
    }

    @Test
    void aDayInsideARecordsPeriodGetsOnlyThatDaysOwnEntryNeverAnotherDaysOrAShareOfTheTotal() {
        // The week's total and two days' own entries (Tue 9 h, Wed 8 h); no entry for any other day was read.
        String shown = """
                Timesheets you can see that match: 1.
                Records (newest first):
                - you | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
                    daily: 2026-11-03 9 h, 2026-11-04 8 h""";
        Map<String, BigDecimal> days = new java.util.LinkedHashMap<>();
        days.put("hours 2026-11-03", new BigDecimal("9"));
        days.put("hours 2026-11-04", new BigDecimal("8"));
        List<WaviToolResult.Row> rows = List.of(sheet("you", "APPROVED", "40",
                Map.of("day 2026-11-03", MON.plusDays(1), "day 2026-11-04", MON.plusDays(2)), days));
        assertThat(kinds("On Wednesday you logged 8 h.", shown, rows)).isEmpty();
        assertThat(kinds("You logged 9 h on 2026-11-03.", shown, rows)).isEmpty();
        assertThat(kinds("You logged 40 h in the week of 2026-11-02.", shown, rows)).isEmpty();
        // Another day's entry, or a day with no entry, is not that day's record.
        assertThat(kinds("On Tuesday you logged 8 h.", shown, rows)).contains(WaviAnswerVerifier.Kind.UNSTATED_DETAIL);
        assertThat(kinds("On Thursday you logged 8 h.", shown, rows)).contains(WaviAnswerVerifier.Kind.UNSTATED_DETAIL);
        // An even split of the period's total is not an entry either.
        assertThat(kinds("Your week has 40 h over 5 workdays. That is 8 h on Thursday.",
                shown + "\nWorkdays: 5", rows)).containsExactly(WaviAnswerVerifier.Kind.UNSTATED_DETAIL);
        assertThat(kinds("Your week has 40 h over 5 workdays, 8 h a day on average.", shown + "\nWorkdays: 5", rows)).isEmpty();
    }

    @Test
    void aGroupTotalDividedAmongPeopleIsNoOnesRecord() {
        String shown = """
                Hours Overview within 2026-11-02 to 2026-11-08: 120 h in total for 3 people.
                People: [P1], [P2], [P3]""";
        assertThat(kinds("[P1] logged 40 h, a third of the 120 h your 3 people logged.", shown, List.of()))
                .contains(WaviAnswerVerifier.Kind.UNSTATED_DETAIL);
        assertThat(kinds("Your 3 people logged 120 h, 40 h per person on average.", shown, List.of())).isEmpty();
    }

    @Test
    void whatTheUserMayDoOnARecordIsTheRecordsOwnServiceDecidedAction() {
        String shown = """
                Timesheets you can see that match: 2.
                Records (newest first):
                - [P1] | 2026-11-02 to 2026-11-08 | SUBMITTED | 40 h | awaiting your review
                - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 32 h | waiting on: [P3]""";
        List<WaviToolResult.Row> rows = List.of(
                sheet("[P1]", "SUBMITTED", "40", Map.of(), Map.of())
                        .asRecord(WaviToolResult.Module.TIMESHEET, null, java.util.Set.of("REVIEW")),
                sheet("[P2]", "SUBMITTED", "32", Map.of(), Map.of())
                        .asRecord(WaviToolResult.Module.TIMESHEET, null, java.util.Set.of()));
        assertThat(kinds("You can approve [P1]'s timesheet.", shown, rows)).isEmpty();
        assertThat(kinds("[P1]'s timesheet is awaiting your review.", shown, rows)).isEmpty();
        assertThat(kinds("You don't need to review [P2]'s timesheet.", shown, rows)).isEmpty();
        // [P2]'s timesheet waits on [P3], not on the user: TimesheetService does not let the user decide it.
        assertThat(kinds("You can approve [P2]'s timesheet.", shown, rows)).contains(WaviAnswerVerifier.Kind.ACTION);
        assertThat(kinds("[P2]'s timesheet is awaiting your review.", shown, rows)).contains(WaviAnswerVerifier.Kind.ACTION);
        assertThat(kinds("You don't need to review [P1]'s timesheet.", shown, rows)).contains(WaviAnswerVerifier.Kind.ACTION);
        // A past decision is the record's history, not a step claimed for the user.
        assertThat(kinds("You approved [P2]'s earlier timesheet.", shown, rows)).doesNotContain(WaviAnswerVerifier.Kind.ACTION);
    }

    @Test
    void aRecordListedUnderAHeadingIsTheStepAndKindTheHeadingStates() {
        String shown = """
                Document requests you can see that match: 2.
                - [P1] | EXPERIENCE_LETTER | SUBMITTED | next step: awaiting Company Admin approval | action type approval decision on submitted work | waiting on: you
                - [P2] | EMPLOYMENT_VERIFICATION | PENDING | next step: awaiting preparation | action type preparation (provide or prepare the document) | waiting on: you""";
        List<WaviToolResult.Row> rows = List.of(
                new WaviToolResult.Row("[P1]", "SUBMITTED", null, null, Map.of(), Map.of(), java.util.Set.of("ADMIN_APPROVAL"),
                        WaviToolResult.Module.DOCUMENT_REQUEST, "EXPERIENCE_LETTER"),
                new WaviToolResult.Row("[P2]", "PENDING", null, null, Map.of(), Map.of(), java.util.Set.of("PREPARE"),
                        WaviToolResult.Module.DOCUMENT_REQUEST, "EMPLOYMENT_VERIFICATION"));
        // Each record under the heading of its own kind of work: supported.
        assertThat(kinds("Waiting for your approval:\n- [P1]'s experience letter\n\nFor you to prepare:\n"
                + "- [P2]'s employment verification letter", shown, rows)).isEmpty();
        // A preparation listed as an approval, or an approval listed as preparation: the heading's step is the row's claim.
        assertThat(kinds("Waiting for your approval:\n- [P1]'s experience letter\n- [P2]'s employment verification letter",
                shown, rows)).contains(WaviAnswerVerifier.Kind.ACTION);
        assertThat(kinds("**Documents for you to prepare:**\n- [P1]'s experience letter", shown, rows))
                .contains(WaviAnswerVerifier.Kind.ACTION);
        // A row that states its own step is read by it, not by the heading's.
        assertThat(kinds("Waiting for your approval:\n- [P2]'s employment verification letter: you need to prepare it",
                shown, rows)).isEmpty();
    }

    @Test
    void aValueOfOneModulesRecordIsNotStatedForAnotherModulesRecord() {
        String shown = """
                Timesheets you can see that match: 1.
                - [P2] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
                Profile change requests you can see that match: 1.
                - [P2] | field PHONE_NUMBER | PENDING | requested 2026-11-05""";
        List<WaviToolResult.Row> rows = List.of(
                sheet("[P2]", "APPROVED", "40", Map.of(), Map.of()).asRecord(WaviToolResult.Module.TIMESHEET, null, java.util.Set.of()),
                new WaviToolResult.Row("[P2]", "PENDING", null, null, Map.of(), Map.of("requested", LocalDate.of(2026, 11, 5)),
                        java.util.Set.of(), WaviToolResult.Module.PROFILE_CHANGE, "PHONE_NUMBER"));
        assertThat(kinds("[P2]'s phone number change was requested on 2026-11-05.", shown, rows)).isEmpty();
        assertThat(kinds("[P2]'s timesheet was requested on 2026-11-05.", shown, rows))
                .contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(kinds("[P2]'s address change was requested on 2026-11-05.", shown, rows))
                .contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
    }

    @Test
    void aRecordThatWaitsOnTheUserIsStillAnotherPersonsRecord() {
        String shown = """
                Timesheets you can see that match: 1.
                Records (newest first):
                - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 40 h | awaiting your review""";
        List<WaviToolResult.Row> rows = List.of(sheet("[P2]", "SUBMITTED", "40", Map.of(), Map.of())
                .withActions(java.util.Set.of("REVIEW")));
        // The record's owner is [P2]; that it waits on the user is its action, not a transfer of its hours.
        assertThat(check("You have 40 h submitted.", shown, rows)).isNotEmpty();
        assertThat(check("Your timesheet for 2026-11-02 to 2026-11-08 has 40 h.", shown, rows)).isNotEmpty();
        assertThat(check("[P2]'s 40 h timesheet is awaiting your review.", shown, rows)).isEmpty();
        assertThat(check("You need to review [P2]'s 40 h timesheet.", shown, rows)).isEmpty();
    }

    @Test
    void aCountBeforeItsStatusBreakdownIsNotClaimedForAnyOneStatus() {
        String shown = "Timesheets you can see that match: 12; by status: SUBMITTED 6, APPROVED 5, REJECTED 1.";
        assertThat(check("There are 12 timesheets: 6 submitted, 5 approved and 1 rejected.", shown, List.of())).isEmpty();
        assertThat(check("12 timesheets are approved.", shown, List.of()))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(check("5 approved and 6 submitted.", shown, List.of())).isEmpty();
        assertThat(check("6 approved.", shown, List.of())).isNotEmpty();
    }

    @Test
    void dailyHoursBelongToTheRecordsPerson() {
        String shown = """
                Timesheets you can see that match: 2.
                Records (newest first):
                - [P1] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
                    daily: 2026-11-03 9 h
                - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 32 h""";
        LocalDate tue = LocalDate.of(2026, 11, 3);
        List<WaviToolResult.Row> rows = List.of(
                sheet("[P1]", "APPROVED", "40", Map.of("day 2026-11-03", tue), Map.of("hours 2026-11-03", new BigDecimal("9"))),
                sheet("[P2]", "SUBMITTED", "32", Map.of(), Map.of()));
        assertThat(check("[P2] worked 9 hours on 2026-11-03.", shown, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(check("[P1] worked 9 hours on 2026-11-03.", shown, rows)).isEmpty();
    }

    @Test
    void theUsersOwnRowIsBothTheirHandleAndYou() {
        String shown = """
                People you can see in Waypoint that match: 1.
                - [P1] (you) | role EMPLOYEE | status ACTIVE | start date 2024-03-04""";
        List<WaviToolResult.Row> rows = List.of(new WaviToolResult.Row("[P1] (you)", "ACTIVE", null, null, Map.of(),
                Map.of("start date", LocalDate.of(2024, 3, 4))));
        assertThat(check("You started on 2024-03-04.", shown, rows)).isEmpty();
        assertThat(check("[P1] started on 2024-03-04.", shown, rows)).isEmpty();
    }

    @Test
    void withoutTypedRowsTheRenderedTextIsStillTheEvidence() {
        assertThat(check("[P1] logged 40 hours that week.", TWO_ROWS, List.of())).isEmpty();
        assertThat(check("[P2] logged 40 hours that week.", TWO_ROWS, List.of()))
                .extracting(WaviAnswerVerifier.Problem::kind).containsAnyOf(WaviAnswerVerifier.Kind.ASSOCIATION, WaviAnswerVerifier.Kind.MISATTRIBUTED);
    }

    @Test
    void aRowNeverPrintsItsValues() {
        WaviToolResult.Row row = sheet("Asha Rao", "APPROVED", "40", Map.of(), Map.of());
        assertThat(row.toString()).doesNotContain("Asha", "40");
    }
}
