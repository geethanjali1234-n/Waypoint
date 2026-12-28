package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrReportEmployeeRow;
import com.waypoint.dto.myhr.MyHrReportManagerRow;
import com.waypoint.dto.myhr.MyHrTimesheetReportResponse;
import com.waypoint.dto.myhr.MyHrTimesheetReportSummary;
import com.waypoint.dto.myhr.MyHrWorkforceReportResponse;
import com.waypoint.dto.myhr.PayrollReadinessPeriodResponse;
import com.waypoint.dto.myhr.PayrollReadinessResponse;
import com.waypoint.dto.myhr.PayrollReadinessRowResponse;
import com.waypoint.dto.myhr.PayrollReadinessSummaryResponse;
import com.waypoint.dto.myhr.ProfileChangeRequestResponse;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.EmploymentType;
import com.waypoint.enums.PayrollReadinessResponsibility;
import com.waypoint.enums.PayrollReadinessState;
import com.waypoint.enums.ProfileChangeStatus;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Record tools read the same services as the application pages, state the service's own counts, and return the listed
 * records as typed rows: payroll readiness, the Reports page reports, and the review page's profile change requests.
 */
class WaviRecordCoverageTest {

    private static final VerifiedMyHrActor ADMIN = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
    private static final VerifiedMyHrActor HR = TestActors.actor("hr-a1", WaviEvaluationWorld.ORG, UserRole.HR);
    private static final LocalDate START = LocalDate.of(2026, 11, 1);
    private static final LocalDate END = LocalDate.of(2026, 11, 30);

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static PayrollReadinessRowResponse readiness(int index, PayrollReadinessState state) {
        return new PayrollReadinessRowResponse("u" + index, "E" + index, "Person " + index, UserRole.EMPLOYEE, "Analyst",
                "Manager", START, END, List.of(TimesheetStatus.APPROVED), 21, 21, 0, 21, 0, true, 100.0,
                new BigDecimal("168"), new BigDecimal("168"), BigDecimal.ZERO, BigDecimal.ZERO, state,
                PayrollReadinessResponsibility.NONE, null, false, null);
    }

    private static PayrollReadinessResponse page(int page, int totalPages, long total, List<PayrollReadinessRowResponse> rows) {
        return new PayrollReadinessResponse(
                new PayrollReadinessPeriodResponse(START, "November 2026", START, END, LocalDate.of(2026, 12, 3), 4),
                new PayrollReadinessSummaryResponse(total, total - 7, total - 7, 3, 4, 1, 1, 1, 1,
                        new BigDecimal("100"), new BigDecimal("120"), BigDecimal.ZERO),
                rows, page, 100, total, totalPages, 0);
    }

    private static List<PayrollReadinessRowResponse> rows(int from, int count) {
        List<PayrollReadinessRowResponse> rows = new ArrayList<>();
        for (int i = from; i < from + count; i++) rows.add(readiness(i, i % 50 == 0 ? PayrollReadinessState.PARTIALLY_APPROVED : PayrollReadinessState.READY));
        return rows;
    }

    @Test
    void payrollReadinessReadsEveryPageAndStatesTheServicesOwnSummary() {
        var sources = mock(WaviRecordTools.Sources.class);
        when(sources.payrollReadinessPage(eq(ADMIN), isNull(), eq(0), anyInt())).thenReturn(page(0, 3, 250, rows(0, 100)));
        when(sources.payrollReadinessPage(eq(ADMIN), isNull(), eq(1), anyInt())).thenReturn(page(1, 3, 250, rows(100, 100)));
        when(sources.payrollReadinessPage(eq(ADMIN), isNull(), eq(2), anyInt())).thenReturn(page(2, 3, 250, rows(200, 50)));

        WaviToolResult result = tool(sources, WaviRecordTools.GET_PAYROLL)
                .execute(ADMIN, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()));

        verify(sources).payrollReadinessPage(eq(ADMIN), isNull(), eq(2), anyInt());
        verify(sources, never()).payrollReadiness(any(), any());
        assertThat(result.text()).contains("required period 2026-11-01 to 2026-11-30", "cutoff 2026-12-03",
                "employees 250", "PARTIALLY_APPROVED 3", "AWAITING_APPROVAL 1", "CORRECTION_REQUIRED 1")
                .doesNotContain("Only the first");
        assertThat(result.evidence().matchingRecords()).isEqualTo(250);
        // Each shown row is typed: the person, their state, the required period and the coverage figures.
        assertThat(result.evidence().rows()).isNotEmpty().allSatisfy(row -> {
            assertThat(row.status()).isIn("READY", "PARTIALLY_APPROVED");
            assertThat(row.from()).isEqualTo(START);
            assertThat(row.figures()).containsKeys("covered days", "approved days", "approved hours");
        });
    }

    @Test
    void payrollReadinessSaysWhenNotEveryPersonCouldBeListed() {
        var sources = mock(WaviRecordTools.Sources.class);
        for (int p = 0; p < 6; p++) {
            when(sources.payrollReadinessPage(eq(ADMIN), isNull(), eq(p), anyInt())).thenReturn(page(p, 6, 600, rows(p * 100, 100)));
        }
        WaviToolResult result = tool(sources, WaviRecordTools.GET_PAYROLL)
                .execute(ADMIN, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()));
        assertThat(result.text()).contains("Only the first 500 of 600 people", "the summary above covers everyone");
        assertThat(result.evidence().completeness()).isEqualTo(WaviToolResult.Completeness.PARTIAL);
        verify(sources, never()).payrollReadinessPage(eq(ADMIN), isNull(), eq(5), anyInt());
    }

    @Test
    void anEmployeeGetsTheScheduleOnlyNeverReadiness() {
        var sources = mock(WaviRecordTools.Sources.class);
        VerifiedMyHrActor employee = TestActors.actor("emp-a1", WaviEvaluationWorld.ORG, UserRole.EMPLOYEE);
        when(sources.payrollSchedule(employee)).thenReturn("Payroll runs monthly.");
        WaviToolResult result = tool(sources, WaviRecordTools.GET_PAYROLL)
                .execute(employee, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()));
        assertThat(result.text()).contains("Payroll runs monthly.").doesNotContain("readiness");
        verify(sources, never()).payrollReadinessPage(any(), any(YearMonth.class), anyInt(), anyInt());
    }

    @Test
    void theWorkforceReportStatesWhatItCountsAndCountsEveryRow() {
        var sources = mock(WaviRecordTools.Sources.class);
        List<MyHrReportEmployeeRow> employees = List.of(
                new MyHrReportEmployeeRow("E1", "Ann One", "Analyst", EmploymentType.FULL_TIME, AccountStatus.ACTIVE, "Mo", new BigDecimal("40"), TimesheetStatus.APPROVED),
                new MyHrReportEmployeeRow("E2", "Ben Two", "Analyst", EmploymentType.FULL_TIME, AccountStatus.ACTIVE, "Mo", new BigDecimal("32"), TimesheetStatus.SUBMITTED),
                new MyHrReportEmployeeRow("E3", "Cy Three", "Intern", EmploymentType.INTERNSHIP, AccountStatus.INACTIVE, "Mo", BigDecimal.ZERO, null));
        when(sources.workforceReport(ADMIN, 30)).thenReturn(new MyHrWorkforceReportResponse("ORGANIZATION", 30, 3, 2, 1, 1,
                employees, List.of(new MyHrReportManagerRow("Mo", 3))));
        WaviToolResult result = tool(sources, WaviRecordTools.GET_WORKFORCE_REPORT)
                .execute(ADMIN, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()));
        assertThat(result.text()).contains("every employee profile in scope", "active and inactive accounts",
                "SUBMITTED and APPROVED timesheets submitted in the last 30 days",
                "by employment type: FULL_TIME 2, INTERNSHIP 1", "by account status: ACTIVE 2, INACTIVE 1");
        assertThat(result.evidence().matchingRecords()).isEqualTo(3);
        // People outside the actor's people scope are private values (filled in locally), so compare them unmarked.
        assertThat(result.evidence().rows()).extracting(row -> WaviDataMinimizer.unmark(row.subject())).contains("Ann One", "Mo");
    }

    @Test
    void theTimesheetReportCountsEveryMatchingTimesheet() {
        var sources = mock(WaviRecordTools.Sources.class);
        var summary = mock(MyHrTimesheetReportSummary.class);
        var report = mock(MyHrTimesheetReportResponse.class);
        when(report.summary()).thenReturn(summary);
        when(report.totalElements()).thenReturn(37L);
        when(report.totalPages()).thenReturn(1);
        when(report.content()).thenReturn(List.of());
        when(sources.timesheetReport(any(), any(), any(), anyInt())).thenReturn(report);
        WaviToolResult result = tool(sources, WaviRecordTools.GET_TIMESHEET_REPORT).execute(ADMIN,
                new WaviToolArguments.Validated(Map.of("period", new WaviToolArguments.DateRange(START, END))),
                new WaviTool.Context(LocalDate.now()));
        assertThat(result.evidence().matchingRecords()).isEqualTo(37);
    }

    @Test
    void hrSeesEveryRequestTheReviewPageAssignsThemAndAFormerReportOnlyAsAFilledInValue() {
        var sources = mock(WaviRecordTools.Sources.class);
        when(sources.people(HR)).thenReturn(List.of());
        var former = mock(ProfileChangeRequestResponse.class);
        when(former.id()).thenReturn("pcr-1");
        when(former.requesterUserId()).thenReturn("former-report");
        when(former.employeeName()).thenReturn("Dana Former");
        when(former.assignedToUserId()).thenReturn(HR.userId());
        when(former.status()).thenReturn(ProfileChangeStatus.PENDING);
        when(former.requestedAt()).thenReturn(LocalDateTime.of(2026, 11, 20, 9, 0));
        when(sources.profileChangesToReview(HR)).thenReturn(List.of(former));
        // ProfileChangeRequestService's own decide rule says HR may approve or reject it now.
        when(sources.decidableProfileChangeIds(HR)).thenReturn(java.util.Set.of("pcr-1"));
        WaviToolResult result = tool(sources, WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS)
                .execute(HR, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()));
        assertThat(result.text()).contains("match: 1", "PENDING", "awaiting your review");
        // The model never sees the name of someone outside the people the user can see now.
        assertThat(WaviDataMinimizer.unmark(result.text())).contains("Dana Former");
        assertThat(result.text()).doesNotContain("- Dana Former");
    }

    @Test
    void aLongResultIsCutOnlyBetweenRows() {
        StringBuilder rows = new StringBuilder("Header.\n");
        for (int i = 0; i < 200; i++) rows.append("- [P1] | 2026-11-02 to 2026-11-08 | APPROVED | ").append(i).append(" h\n");
        WaviTool long_ = new WaviTools.Definition("long_tool", "Test only.", WaviToolArguments.Schema.NONE,
                WaviTools.ALL_ROLES, WaviTool.DataClass.PUBLIC_APP, false, null,
                (actor, arguments, context) -> WaviToolResult.answer(rows.toString(), List.of()), null);
        WaviToolLayer layer = new WaviToolLayer(new WaviToolRegistry(List.of(long_)));
        String text = layer.execute(new WaviRouterDecision(WaviRouterDecision.Intent.EXPLAIN, "long_tool", Map.of(),
                WaviRouterDecision.Confidence.HIGH, List.of(), null, WaviRouterDecision.Source.CLAUDE), ADMIN, LocalDate.now()).result().text();
        assertThat(text).endsWith("\n…");
        for (String line : text.split("\n")) {
            if (line.startsWith("- ")) assertThat(line).endsWith(" h");
        }
    }

    @Test
    void waypointVocabularyIsNotTakenForAPersonButAnInventedNameStillIs() {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        evidence.addResult("Payroll readiness | payroll month November 2026.", true);
        assertThat(WaviAnswerVerifier.verify("Most people are Partially Approved this month.", evidence))
                .extracting(WaviAnswerVerifier.Problem::kind).doesNotContain(WaviAnswerVerifier.Kind.NAME);
        assertThat(WaviAnswerVerifier.verify("Jordan Pierce approved them all.", evidence))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.NAME);
    }
}
