package com.waypoint.service;

import com.waypoint.dto.myhr.PayrollReadinessPeriodResponse;
import com.waypoint.dto.myhr.PayrollReadinessResponse;
import com.waypoint.dto.myhr.PayrollReadinessSummaryResponse;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * General understanding of Waypoint's business rules, whatever the wording of a question: which work a payroll month
 * covers, what a status-filtered figure is, who had leave or holiday days, what a quarter label is, how two figures
 * already stated are combined, what a fallback shows, and who may create or deactivate which account.
 */
class WaviGeneralUnderstandingTest {

    private static final VerifiedMyHrActor ADMIN = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static PayrollReadinessResponse december() {
        return new PayrollReadinessResponse(
                new PayrollReadinessPeriodResponse(LocalDate.of(2026, 12, 1), "December 2026", LocalDate.of(2026, 11, 1),
                        LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 10), -13),
                new PayrollReadinessSummaryResponse(8, 0, 0, 0, 0, 0, 0, 4, 4, new BigDecimal("600"),
                        new BigDecimal("900"), BigDecimal.ZERO),
                List.of(), 0, 100, 8, 1, 0);
    }

    private static String payroll(WaviRecordTools.Sources sources, Map<String, Object> raw) {
        WaviTool payroll = tool(sources, WaviRecordTools.GET_PAYROLL);
        WaviToolArguments.Validation validation = payroll.schema().validate(raw, TODAY);
        assertThat(validation.problem()).as("arguments %s", raw).isNull();
        return payroll.execute(ADMIN, validation.arguments(), new WaviTool.Context(TODAY)).text();
    }

    // --- Payroll: a payroll month covers the previous month's work ----------------------------------------------------

    @Test
    void thePayrollForAMonthsWorkIsTheFollowingPayrollMonth() {
        var sources = mock(WaviRecordTools.Sources.class);
        when(sources.payrollReadinessPage(eq(ADMIN), eq(YearMonth.of(2026, 12)), eq(0), anyInt())).thenReturn(december());

        String text = payroll(sources, Map.of("workMonth", "2026-11"));

        verify(sources).payrollReadinessPage(eq(ADMIN), eq(YearMonth.of(2026, 12)), eq(0), anyInt());
        assertThat(text).contains("payroll month December 2026", "required period 2026-11-01 to 2026-11-30",
                "covers work done in November 2026");
        // A readiness question is not a pay-date question.
        assertThat(text).doesNotContain("pay date");
    }

    @Test
    void anExplicitPayrollMonthIsReadAsGiven() {
        var sources = mock(WaviRecordTools.Sources.class);
        when(sources.payrollReadinessPage(eq(ADMIN), eq(YearMonth.of(2026, 12)), eq(0), anyInt())).thenReturn(december());

        assertThat(payroll(sources, Map.of("month", "2026-12"))).contains("covers work done in November 2026");
        verify(sources).payrollReadinessPage(eq(ADMIN), eq(YearMonth.of(2026, 12)), eq(0), anyInt());
    }

    @Test
    void theCalendarFactsSayWhichWorkEachPayrollMonthCovers() {
        assertThat(WaviAgentLoop.calendar(TODAY)).contains("A payroll month covers the previous month's work: the "
                + "December 2026 payroll covers November 2026 work, the January 2027 payroll December 2026 work.");
    }

    // --- Timesheets: a status's hours and the all-status Hours Overview are never one sum ------------------------------

    @Test
    void aStatusFiguresSplitIsLabelledAsTheAllStatusOverview() {
        Map<TimesheetStatus, BigDecimal> split = Map.of(TimesheetStatus.APPROVED, new BigDecimal("35"),
                TimesheetStatus.SUBMITTED, new BigDecimal("45"));
        assertThat(WaviRecordTools.splitBeside(split, TimesheetStatus.SUBMITTED))
                .isEqualTo(" SUBMITTED (their Hours Overview over all statuses: 80 h = approved 35 h + submitted awaiting review 45 h)");
        // Without a filter the figure is the Hours Overview, and the split is its parts, as before.
        assertThat(WaviRecordTools.splitBeside(split, null)).isEqualTo(" (approved 35 h, submitted awaiting review 45 h)");
    }

    @Test
    void everyPersonWithLeaveOrHolidayDaysIsNamedWithTheirDates() {
        Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> perPerson = new LinkedHashMap<>();
        perPerson.put("u1", Map.of(
                TimesheetEntryType.WORK, share("40", "2026-11-23", "2026-11-24", "2026-11-25"),
                TimesheetEntryType.HOLIDAY, share("8", "2026-11-26")));
        perPerson.put("u2", Map.of(
                TimesheetEntryType.WORK, share("32", "2026-11-23", "2026-11-24"),
                TimesheetEntryType.HOLIDAY, share("0", "2026-11-26"),
                TimesheetEntryType.SICK_LEAVE, share("8", "2026-11-11", "2026-11-12")));
        perPerson.put("u3", Map.of(TimesheetEntryType.WORK, share("40", "2026-11-23")));
        Map<String, String> labels = Map.of("u1", "Ann Lee", "u2", "Ben Ito", "u3", "you");

        String split = WaviRecordTools.entryTypeSplit(perPerson, null, labels);

        assertThat(split).contains("Holiday 8 h on 2 days across 2 people: Ann Lee 8 h (2026-11-26), Ben Ito 0 h (2026-11-26)")
                .contains("across 1 person: Ben Ito 8 h (2026-11-11, 2026-11-12)")
                // Work days are counted, not listed by person; someone with only Work days is not named.
                .doesNotContain("you 40 h");
    }

    private static TimesheetEffectiveHours.TypeShare share(String hours, String... dates) {
        return new TimesheetEffectiveHours.TypeShare(new BigDecimal(hours), java.util.Arrays.stream(dates).map(LocalDate::parse).toList());
    }

    @Test
    void timesheetsRunningPastTheRangeAreCountedOverAllOfThem() {
        var range = new WaviToolArguments.DateRange(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        List<com.waypoint.dto.myhr.TimesheetResponse> sheets = List.of(
                sheet("2026-11-23", "2026-11-29"), sheet("2026-11-30", "2026-12-06"), sheet("2026-11-30", "2026-12-06"));
        assertThat(WaviRecordTools.pastEnd(sheets, range)).isEqualTo("Of these, 2 run past 2026-11-30 (ending 2026-12-06); "
                + "only their days up to 2026-11-30 count in Hours Overview below.\n");
        assertThat(WaviRecordTools.pastEnd(sheets.subList(0, 1), range)).isEmpty();
    }

    private static com.waypoint.dto.myhr.TimesheetResponse sheet(String from, String to) {
        return WaviEvaluationWorld.timesheet(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                new com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus(LocalDate.parse(from), LocalDate.parse(to),
                        TimesheetStatus.SUBMITTED, java.time.LocalDateTime.of(2026, 12, 6, 9, 0)));
    }

    // --- Answers: period names and figures combined from what was read ----------------------------------------------------

    private static List<WaviAnswerVerifier.Problem> check(String answer, String... results) {
        var evidence = new WaviAnswerVerifier.Evidence();
        for (String result : results) evidence.addResult(result);
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    @Test
    void aQuarterLabelIsAPeriodNotAFigure() {
        assertThat(check("In Q4 you logged 227 h: 200 h approved and 27 h submitted and awaiting review.",
                "Hours Overview within 2026-10-01 to 2026-12-31: 227 h in total (approved 200 h, submitted awaiting review 27 h)."))
                .noneMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.NUMBER);
    }

    @Test
    void twoFiguresFromTwoReadsMayBeAddedOrCompared() {
        String november = "Hours Overview within 2026-11-01 to 2026-11-30: 73 h in total (approved 56 h, submitted awaiting review 17 h).";
        String december = "Hours Overview within 2026-12-01 to 2026-12-15: 28 h in total (approved 0 h, submitted awaiting review 28 h).";
        assertThat(check("73 h in November plus 28 h in the first half of December make 101 h together (73 + 28 = 101).",
                november, december)).noneMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.NUMBER);
        assertThat(check("November has 45 h more than the first half of December (73 h vs 28 h).", november, december))
                .noneMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.NUMBER);
    }

    // --- The fallback: the total, never week lines without their explanation ----------------------------------------------

    @Test
    void theFallbackKeepsTheTotalAndLeavesOutWholeWeeksOutsideTheRange() {
        String result = """
                Timesheets you can see that match: 3; by status: APPROVED 2, SUBMITTED 1.
                Hours Overview within 2026-11-01 to 2026-11-15: 66 h in total (approved 56 h, submitted awaiting review 10 h). Rule: for each date the latest submission decides.
                Weeks: Waypoint's weekly timesheets run Monday to Sunday, and 2026-11-01 to 2026-11-15 cuts across them. Hours Overview for each whole week it touches:
                - 2026-10-26 to 2026-11-01: Alex Morgan 24 h
                - 2026-11-02 to 2026-11-08: Alex Morgan 31 h
                Records (newest first):
                - Alex Morgan | 2026-11-09 to 2026-11-15 | APPROVED | 35 h""";
        assertThat(WaviAgentLoop.brief(result, 2_000))
                .contains("Hours Overview within 2026-11-01 to 2026-11-15: 66 h in total (approved 56 h, submitted awaiting review 10 h).",
                        "- Alex Morgan | 2026-11-09 to 2026-11-15")
                .doesNotContain("2026-10-26 to 2026-11-01", "Rule:");
    }

    // --- Accounts: who creates which role, and what deactivating an HR user needs ----------------------------------------

    @Test
    void onlyACompanyAdminCreatesHrAccountsAndEveryAccountNeedsAReportingManager() {
        assertThat(WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.EMPLOYEE_CREATE, UserRole.HR))
                .startsWith("HR users can create Employee accounts only; an HR account can be created only by a Company Admin.")
                .contains("choose the Reporting Manager (required)");
        assertThat(WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.EMPLOYEE_CREATE, UserRole.COMPANY_ADMIN))
                .startsWith("Only a Company Admin can create HR accounts")
                .contains("Choose the Role (HR or Employee)", "Reporting Manager (required for both roles)");
        assertThat(WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.EMPLOYEE_ACCOUNT, UserRole.COMPANY_ADMIN))
                .contains("Reassign Employees To", "the Deactivate button stays disabled until you do");
    }
}
