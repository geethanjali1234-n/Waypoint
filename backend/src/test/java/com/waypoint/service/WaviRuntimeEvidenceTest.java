package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrReportEmployeeRow;
import com.waypoint.dto.myhr.MyHrReportManagerRow;
import com.waypoint.dto.myhr.MyHrWorkforceReportResponse;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.EmploymentType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OFFLINE, no paid calls. The failures of the December 7 Company Admin run, replayed through the real loop, tools and
 * verifier with a scripted model: answers that state what the server itself computed must pass, answers that invent
 * must still fail.
 */
class WaviRuntimeEvidenceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
    private static final WaviAgentLoop.Settings DEFAULTS = WaviAgentLoop.Settings.defaults(true);
    /** Records and person names approved, as for an organization that enabled Wavy AI for reviewers. */
    private static final ExternalRecordProcessingAuthorization ALLOW = new ExternalRecordProcessingAuthorization() {
        @Override
        public boolean permits(String organization, UserRole role) {
            return true;
        }

        @Override
        public boolean permitsPersonNames(String organization, UserRole role) {
            return true;
        }
    };
    private static final VerifiedMyHrActor ADMIN = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);

    private static final class Script implements ClaudeChatClient.ToolConversation {
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> behaviour;

        Script(Function<Integer, ClaudeChatClient.ToolTurn> behaviour) {
            this.behaviour = behaviour;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            requests.add(List.copyOf(messages));
            systems.add(system);
            return behaviour.apply(calls.incrementAndGet());
        }
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviAgentLoop.Outcome run(WaviEvaluationWorld.Person person, Script script, String question) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, options);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(CompliantModel.cite(script), ALLOW, DEFAULTS, Clock.systemUTC());
        world.service.useAgentLoop(loop);
        return loop.run(world.actor, question, List.of(), null, TODAY, world.service.toolLayer());
    }

    // --- 1. The verifier knows what Claude was told ------------------------------------------------------------------

    @Test
    void anAnswerQuotingTheServerComputedWeekIsAccepted() {
        // Q5/Q9 of the run: an empty read for "this week", answered with the week the server computed.
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"))
                : say("No timesheets were found for this week, 2026-12-07 to 2026-12-13.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "who submitted timesheets this week?");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("2026-12-07 to 2026-12-13");
        // The same periods reached Claude, and the result said what it searched.
        assertThat(claude.systems.getFirst()).contains("This week is 2026-12-07 to 2026-12-13");
        assertThat(String.valueOf(claude.requests.get(1))).contains(". Searched with: {period=2026-12-07/2026-12-13}");
    }

    @Test
    void anAnswerQuotingLastMonthFromTheCalendarIsAccepted() {
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-01/2026-11-30"))
                : say("For last month (2026-11-01 to 2026-11-30) here is what the records show.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "timesheets last month");
        assertThat(outcome.problems()).noneMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.DATE);
    }

    @Test
    void aCalendarDayNeverBacksAnInventedFigure() {
        // "13" appears only as a day of the server's calendar (this week ends 2026-12-13): never a supported count.
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"))
                : say("There are 13 timesheets waiting this week.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "how many timesheets are waiting this week?");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
        assertThat(outcome.text()).doesNotContain("13 timesheets");
    }

    @Test
    void anInventedPeriodIsStillRejected() {
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"))
                : say("No timesheets were found between 2026-08-03 and 2026-08-09.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "who submitted timesheets this week?");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
        assertThat(outcome.reason()).contains("DATE");
        assertThat(outcome.text()).doesNotContain("2026-08-03");
    }

    @Test
    void theCalendarIsWholeWeeksAndMonths() {
        assertThat(WaviAgentLoop.calendar(TODAY)).contains("This week is 2026-12-07 to 2026-12-13",
                "last week was 2026-11-30 to 2026-12-06", "This month is 2026-12-01 to 2026-12-31",
                "last month was 2026-11-01 to 2026-11-30");
        assertThat(WaviAgentLoop.searched("")).isEmpty();
        assertThat(WaviAgentLoop.searched(" {period=2026-12-01/2026-12-31}")).contains("2026-12-01/2026-12-31");
    }

    // --- 7. Navigation supplements an answer ------------------------------------------------------------------------

    @Test
    void aPageAloneIsNotAnAnswerAfterRecordsWereRead() {
        // Q6 of the run: records read, then only a page offered. The answer is sent back once; a real answer passes.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"));
            case 2 -> use(WaviTools.OPEN_PAGE, Map.of("page", "TIMESHEETS"));
            case 3 -> say("You can review them on the Timesheets page.\nBasis: R2");
            default -> say("No timesheets were found for 2026-12-07 to 2026-12-13; the Timesheets page has the details.\nBasis: R1, R2");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "who submitted timesheets this week?");
        assertThat(claude.requests).as(outcome.kind() + " " + outcome.reason() + " " + outcome.text()).hasSizeGreaterThan(3);
        assertThat(String.valueOf(claude.requests.get(3))).contains("only points to a page");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("No timesheets were found");
    }

    @Test
    void anExplicitNavigationRequestMayBeAnsweredWithAPage() {
        Script claude = new Script(call -> call == 1
                ? use(WaviTools.OPEN_PAGE, Map.of("page", "TIMESHEETS"))
                : say("Here is the Timesheets page.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "open the timesheets page");
        assertThat(outcome.problems()).noneMatch(problem -> "navigation-only".equals(problem.token()));
    }

    // --- December 7 manual run, second pass: the remaining common mechanisms ----------------------------------------

    /** The count the server states for "my team": the people the HR user sees, without the HR user. */
    private static String teamCount(Script claude) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("not counting you: (\\d+)")
                .matcher(String.valueOf(claude.requests.get(1)));
        assertThat(m.find()).as(String.valueOf(claude.requests.get(1))).isTrue();
        return m.group(1);
    }

    @Test
    void anHrTeamCountWithoutTheUserIsAServerFigureNotAnUnsupportedSubtraction() {
        // HR-03/HR-04: "who among them is active" - a count of the people the HR user manages, without themselves.
        String[] count = new String[1];
        Script[] holder = new Script[1];
        holder[0] = new Script(call -> {
            if (call == 1) return use(WaviRecordTools.GET_PEOPLE, Map.of());
            count[0] = teamCount(holder[0]);
            return say(count[0] + " people report to you.\nBasis: R1");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.HR, holder[0], "how many people do i manage?");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).startsWith(count[0] + " people report to you");
    }

    @Test
    void anInventedTeamCountIsStillRejected() {
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("97 people report to you.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.HR, claude, "how many people do i manage?");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
        assertThat(outcome.text()).doesNotContain("97");
    }

    @Test
    void aPageAloneIsNotAnAnswerToAHowToQuestionEither() {
        // EMP-12/EMP-15: guidance read, then only a button offered. The page is sent back once as navigation-only.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of("type", "LCA"));
            case 2 -> use(WaviTools.OPEN_PAGE, Map.of("page", "DOCUMENT_REQUESTS"));
            case 3 -> say("The Document Requests button below opens the page where you can start the LCA request.\nBasis: R2");
            default -> say("LCA is one of the document types on the Request Documents form; your request goes to your "
                    + "reporting manager.\nBasis: R1, R2");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.EMPLOYEE, claude, "what is the procedure to request lca?");
        assertThat(claude.requests).as(outcome.kind() + " " + outcome.reason()).hasSizeGreaterThan(3);
        assertThat(String.valueOf(claude.requests.get(3))).contains("only points to a page");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("Request Documents form");
    }

    @Test
    void theModelIsToldAButtonAnswersNothing() {
        Script claude = new Script(call -> call == 1
                ? use(WaviTools.OPEN_PAGE, Map.of("page", "TIMESHEETS"))
                : say("Here is the Timesheets page.\nBasis: R1"));
        run(WaviEvaluationWorld.EMPLOYEE, claude, "open timesheets");
        assertThat(String.valueOf(claude.requests.get(1))).contains("It answers nothing");
    }

    @Test
    void theSystemPromptCarriesTheGeneralScopeAndAmbiguityRules() {
        Script claude = new Script(call -> say("Hello! How can I help?\nBasis: none"));
        run(WaviEvaluationWorld.HR, claude, "hi");
        assertThat(claude.systems.getFirst()).contains("leave out rows marked (you)", "malformed or impossible",
                "refers first to the subject of the latest exchange", "a date or period a result does not show");
    }

    // --- 3. Missing timesheets ---------------------------------------------------------------------------------------

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static WaviToolArguments.Validated period(String range) {
        var schema = tool(mock(WaviRecordTools.Sources.class), WaviRecordTools.GET_TIMESHEET_COVERAGE).schema();
        return schema.validate(Map.of("period", range), TODAY).arguments();
    }

    @Test
    void coverageSeparatesNoRecordIncompleteCoveredAndNotYetDue() {
        var sources = mock(WaviRecordTools.Sources.class);
        LocalDate from = LocalDate.of(2026, 12, 7), to = LocalDate.of(2026, 12, 13);
        when(sources.timesheetCoverage(eq(ADMIN), eq(from), eq(to))).thenReturn(List.of(
                new PayrollReadinessService.RangeCoverage("u1", "Ann One", "Mo", null, List.of(), 0, 5, 0, 0, 0, false, false, 1, 1),
                new PayrollReadinessService.RangeCoverage("u2", "Ben Two", "Mo", null, List.of(TimesheetStatus.DRAFT), 1, 5, 0, 0, 0, true, false, 1, 1),
                new PayrollReadinessService.RangeCoverage("u3", "Cy Three", "Mo", null, List.of(TimesheetStatus.SUBMITTED), 1, 5, 1, 0, 1, false, false, 1, 0),
                new PayrollReadinessService.RangeCoverage("u4", "Di Four", "Mo", LocalDate.of(2026, 12, 9), List.of(), 0, 5, 0, 0, 0, false, false, 0, 0)));
        WaviToolResult result = tool(sources, WaviRecordTools.GET_TIMESHEET_COVERAGE)
                .execute(ADMIN, period("2026-12-07/2026-12-13"), new WaviTool.Context(TODAY));
        assertThat(result.text()).contains("people 4", "people with required days not covered up to today 2",
                "with no timesheet record in the period (MISSING_TIMESHEET) 2", "INCOMPLETE_TIMESHEET) 1",
                "historical account status is not recorded", "not payroll readiness", "has DRAFT days",
                "start date 2026-12-09 (after the period began)");
        assertThat(result.evidence().rows()).extracting(WaviToolResult.Row::status)
                .containsExactly("MISSING_TIMESHEET", "INCOMPLETE_TIMESHEET", "COVERED", "NOT_YET_DUE");
        assertThat(result.evidence().rows().getFirst().figures()).containsEntry("missing days", new BigDecimal("1"));
    }

    @Test
    void coverageRefusesRangesLongerThanTheServiceComputes() {
        var sources = mock(WaviRecordTools.Sources.class);
        WaviToolResult result = tool(sources, WaviRecordTools.GET_TIMESHEET_COVERAGE)
                .execute(ADMIN, period("2026-06-01/2026-12-01"), new WaviTool.Context(TODAY));
        assertThat(result.kind()).isEqualTo(WaviToolResult.Kind.NOT_AVAILABLE);
        assertThat(result.text()).contains("at most 93 days");
    }

    @Test
    void coverageIsForReviewersOnly() {
        var tool = tool(mock(WaviRecordTools.Sources.class), WaviRecordTools.GET_TIMESHEET_COVERAGE);
        assertThat(tool.allowedRoles()).containsExactlyInAnyOrder(UserRole.HR, UserRole.COMPANY_ADMIN);
        assertThat(WaviExternalDisclosure.classify(WaviRecordTools.GET_TIMESHEET_COVERAGE, Map.of(), UserRole.HR))
                .isEqualTo(WaviExternalDisclosure.classify(WaviRecordTools.GET_TIMESHEETS, Map.of(), UserRole.HR));
    }

    // --- 2/8. Workforce totals ---------------------------------------------------------------------------------------

    @Test
    void workforceBreakdownsCountEveryRowSoTheyAddUpToTheReportsTotals() {
        var sources = mock(WaviRecordTools.Sources.class);
        var employees = List.of(
                new MyHrReportEmployeeRow("E1", "Ann One", "Analyst", EmploymentType.FULL_TIME, AccountStatus.ACTIVE, "Mo", new BigDecimal("40"), TimesheetStatus.APPROVED),
                new MyHrReportEmployeeRow("E2", "Ben Two", "Analyst", null, AccountStatus.INACTIVE, "Mo", BigDecimal.ZERO, null),
                new MyHrReportEmployeeRow("E3", "Cy Three", "Intern", EmploymentType.INTERNSHIP, null, "Mo", BigDecimal.ZERO, null));
        // The service: 1 active, 2 "inactive" (every account that is not ACTIVE, the missing status included).
        when(sources.workforceReport(ADMIN, 30)).thenReturn(new MyHrWorkforceReportResponse("ORGANIZATION", 30, 3, 1, 2, 1,
                employees, List.of(new MyHrReportManagerRow("Mo", 3))));
        WaviToolResult result = tool(sources, WaviRecordTools.GET_WORKFORCE_REPORT)
                .execute(ADMIN, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(TODAY));
        assertThat(result.text()).contains("inactive (every account that is not ACTIVE: INACTIVE, BLOCKED or no status recorded) 2",
                "by account status: ACTIVE 1, INACTIVE 1, NOT_RECORDED 1",
                "by employment type: FULL_TIME 1, NOT_RECORDED 1, INTERNSHIP 1");
        // Its totals line is shareable; the people in its rows are not part of it.
        assertThat(result.evidence().shareableSummary()).contains("employees 3", "active 1").doesNotContain("Ann", "Ben", "Cy ");
    }

    // --- 5. Manager identity -------------------------------------------------------------------------------------------

    @Test
    void aManagerIsResolvedOnlyThroughTheVerifiedAssignment() {
        Map<String, String> listed = Map.of("hr-1", "Rita Rao");
        // The assignment names the signed-in admin: "you", with the recorded login-ID name kept beside it.
        assertThat(WaviRecordTools.managerReference(ADMIN, "admin-a1", "TARDUADMIN", listed)).isEqualTo("you (recorded as TARDUADMIN)");
        assertThat(WaviRecordTools.managerReference(ADMIN, "hr-1", "Rita Rao", listed)).isEqualTo("Rita Rao");
        assertThat(WaviRecordTools.managerReference(ADMIN, "hr-1", "rrao", listed)).isEqualTo("Rita Rao (recorded as rrao)");
        // No verified assignment, or someone outside the list: never assumed to be anyone.
        assertThat(WaviRecordTools.managerReference(ADMIN, null, "TARDUADMIN", listed)).isEqualTo("TARDUADMIN");
        assertThat(WaviRecordTools.managerReference(ADMIN, "other-9", "TARDUADMIN", listed)).isEqualTo("TARDUADMIN");
    }

    // --- 4. Diagnostics ---------------------------------------------------------------------------------------------------

    @Test
    void exceptionOriginNamesTheCodeLocationNeverTheMessage() {
        IllegalArgumentException failure = new IllegalArgumentException("Ann One's secret value");
        String origin = WaviAgentLoop.origin(failure);
        assertThat(origin).contains("WaviRuntimeEvidenceTest.exceptionOriginNamesTheCodeLocationNeverTheMessage:")
                .doesNotContain("Ann", "secret");
    }
}
