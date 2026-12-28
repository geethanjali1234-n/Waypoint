package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrEmployeeHoursReportResponse;
import com.waypoint.dto.myhr.MyHrTimesheetEntryRow;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.security.MyHrAuthenticatedUserService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.waypoint.service.WaviConsolidatedRegressionTest.say;
import static com.waypoint.service.WaviConsolidatedRegressionTest.use;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Live defects (testing logs 2026-12-14) in what Sonnet could retrieve, replayed offline against the real tools:
 * <ol>
 *   <li>get_employee_hours_report and get_compensation filter by one person, but the agent offered them no person
 *       argument: Sonnet called the report with a period alone and the user was asked "whose report?".</li>
 *   <li>"What needs my attention?" took one get_review_queue call per queue (queue was required), spending the turn's
 *       tool budget before the answer.</li>
 *   <li>open_page offered every page, so Sonnet could pick one the user's role does not have.</li>
 * </ol>
 * Authorization is unchanged: each read still goes through its own role-scoped service call.
 */
class WaviRetrievalCoverageTest {

    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;

    /** What the scripted model was sent: the tools it was offered and every message of the turn. */
    private record Sent(List<ClaudeChatClient.ToolDefinition> tools, List<List<Map<String, Object>>> requests,
                        String reply, List<String> rejections) {
        String toolResults() {
            StringBuilder results = new StringBuilder();
            for (Map<String, Object> message : requests.get(requests.size() - 1)) {
                if (message.get("content") instanceof List<?> blocks) {
                    for (Object block : blocks) {
                        if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                            results.append(map.get("content")).append('\n');
                        }
                    }
                }
            }
            return results.toString();
        }

        ClaudeChatClient.ToolDefinition tool(String name) {
            return tools.stream().filter(tool -> tool.name().equals(name)).findFirst().orElse(null);
        }
    }

    private static Sent run(WaviEvaluationWorld world, String question,
                            List<Map.Entry<String, Map<String, Object>>> calls) {
        return run(world, question, calls, "Done.");
    }

    private static Sent run(WaviEvaluationWorld world, String question,
                            List<Map.Entry<String, Map<String, Object>>> calls, String answer) {
        List<ClaudeChatClient.ToolTurn> turns = new ArrayList<>();
        int index = 0;
        for (var call : calls) turns.add(use("t" + (++index), call.getKey(), call.getValue()));
        turns.add(say(answer));
        turns.add(say(answer));
        List<List<Map<String, Object>>> requests = new ArrayList<>();
        List<ClaudeChatClient.ToolDefinition> offered = new ArrayList<>();
        CompliantModel.ReviewStub model = (system, messages, tools, allowTools, max) -> {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return say(CompliantModel.reviewVerdict(String.valueOf(messages)));
            }
            if (offered.isEmpty() && tools != null) offered.addAll(tools);
            requests.add(List.copyOf(messages));
            return turns.get(Math.min(requests.size(), turns.size()) - 1);
        };
        var loop = new WaviAgentLoop(CompliantModel.cite(model), ALLOW, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC());
        List<String> rejections = new ArrayList<>();
        loop.observeRejections(rejection -> rejections.add(String.valueOf(rejection.problems())));
        world.service.useAgentLoop(loop);
        String reply = world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
        return new Sent(List.copyOf(offered), requests, reply, rejections);
    }

    /** The data lines of the turn's tool results: without the untrusted-data banner and the result header. */
    private static List<String> dataLines(Sent sent) {
        return sent.toolResults().lines().map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("UNTRUSTED TOOL DATA") && !line.startsWith("Result R"))
                .toList();
    }

    /** The Reports page's services, which this world does not set up: the HR actor's report identity and one report. */
    private static MyHrReportService reports(WaviEvaluationWorld world, WaviEvaluationWorld.Person who) {
        MyHrReportService reports = mock(MyHrReportService.class);
        MyHrAuthenticatedUserService users = mock(MyHrAuthenticatedUserService.class);
        when(users.require(eq(who.userId()), any(), anyBoolean())).thenReturn(new MyHrAuthenticatedUserService
                .AuthenticatedMyHrUser(who.userId(), "login", "user@example.invalid", who.role(), WaviEvaluationWorld.ORG,
                AccountStatus.ACTIVE, false));
        when(reports.getEmployeeHoursReport(any(), anyString(), any(), any())).thenAnswer(call -> {
            WaviEvaluationWorld.Person person = WaviEvaluationWorld.COLLEAGUE;
            if (!person.employeeId().equals(call.getArgument(1))) throw new IllegalStateException("not in scope");
            return new MyHrEmployeeHoursReportResponse(person.employeeId(), person.name(), call.getArgument(2),
                    call.getArgument(3), new BigDecimal("40.00"), List.of(new MyHrTimesheetEntryRow(
                    LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8), new BigDecimal("40.00"),
                    TimesheetStatus.SUBMITTED, true)));
        });
        ReflectionTestUtils.setField(world.service, "myHrReportService", reports);
        ReflectionTestUtils.setField(world.service, "reportAuthenticatedUserService", users);
        return reports;
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person who) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        return new WaviEvaluationWorld(who, options);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(ClaudeChatClient.ToolDefinition tool) {
        return (Map<String, Object>) tool.inputSchema().get("properties");
    }

    /** Every tool that filters by one person is offered the person argument, so Sonnet can pass the handle. */
    @Test
    void personFilteredToolsTakeThePersonTheQuestionIsAbout() {
        Sent hr = run(world(WaviEvaluationWorld.HR), "Hi", List.of());
        Sent admin = run(world(WaviEvaluationWorld.ADMIN), "Hi", List.of());
        for (String name : WaviRecordTools.PERSON_FILTERED) {
            var tool = hr.tool(name) != null ? hr.tool(name) : admin.tool(name);
            if (tool == null) continue;
            assertThat(properties(tool)).as(name).containsKey("person");
        }
        assertThat(properties(hr.tool(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT))).containsKey("person");
        assertThat(properties(admin.tool(WaviRecordTools.GET_COMPENSATION))).containsKey("person");
        // A tool about the user's own record still takes no one else.
        assertThat(properties(hr.tool(WaviTools.OPEN_PAGE))).doesNotContainKey("person");
    }

    /** Live: get_employee_hours_report(period) = "Whose Employee Hours report do you mean?" after naming the person. */
    @Test
    void theEmployeeHoursReportIsReadForTheNamedPerson() {
        var world = world(WaviEvaluationWorld.HR);
        MyHrReportService reports = reports(world, WaviEvaluationWorld.HR);
        Sent sent = run(world, "Show Ravi Teja's employee hours report for November",
                List.of(Map.entry(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT,
                        Map.of("person", "P1", "period", "2026-11-01/2026-11-30"))),
                "[P1]'s Employee Hours report for November: 40 h from 1 timesheet.");
        verify(reports).getEmployeeHoursReport(any(), eq(WaviEvaluationWorld.COLLEAGUE.employeeId()),
                eq(LocalDate.of(2026, 11, 1)), eq(LocalDate.of(2026, 11, 30)));
        assertThat(sent.toolResults()).contains("Employee Hours report").contains("40")
                .doesNotContain("Whose Employee Hours report");
        assertThat(sent.rejections()).isEmpty();
        assertThat(sent.reply()).contains("Ravi Teja").contains("40 h");

        // The wrong figure for that person is refused.
        var again = world(WaviEvaluationWorld.HR);
        reports(again, WaviEvaluationWorld.HR);
        Sent wrong = run(again, "Show Ravi Teja's employee hours report for November",
                List.of(Map.entry(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT,
                        Map.of("person", "P1", "period", "2026-11-01/2026-11-30"))),
                "[P1]'s Employee Hours report for November: 64 h from 1 timesheet.");
        assertThat(wrong.rejections()).isNotEmpty();
        assertThat(wrong.reply()).doesNotContain("64 h");
    }

    /** A handle this conversation never issued names no one: nothing is read for it. */
    @Test
    void aHandleNoOneWasGivenReadsNothing() {
        var world = world(WaviEvaluationWorld.HR);
        MyHrReportService reports = reports(world, WaviEvaluationWorld.HR);
        run(world, "Show the employee hours report for November",
                List.of(Map.entry(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT,
                        Map.of("person", "P7", "period", "2026-11-01/2026-11-30"))));
        verify(reports, never()).getEmployeeHoursReport(any(), any(), any(), any());
    }

    /** Reports and compensation stay with the roles whose pages have them. */
    @Test
    void anEmployeeIsNotOfferedReviewerOrAdminReads() {
        Sent employee = run(world(WaviEvaluationWorld.EMPLOYEE), "Hi", List.of());
        assertThat(employee.tool(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT)).isNull();
        assertThat(employee.tool(WaviRecordTools.GET_COMPENSATION)).isNull();
        assertThat(employee.tool(WaviTools.GET_REVIEW_QUEUE)).isNull();
        Sent hr = run(world(WaviEvaluationWorld.HR), "Hi", List.of());
        assertThat(hr.tool(WaviRecordTools.GET_COMPENSATION)).isNull();
    }

    /** Live: one get_review_queue call per queue spent the tool budget. With no queue, one call reads them all. */
    @Test
    void oneReviewQueueCallReadsEveryQueueTheUserReviews() {
        for (WaviEvaluationWorld.Person who : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            List<String> combined = dataLines(run(world(who), "What needs my attention?",
                    List.of(Map.entry(WaviTools.GET_REVIEW_QUEUE, Map.of()))));
            List<String> separately = new ArrayList<>();
            for (WaviTools.ReviewQueue queue : WaviTools.ReviewQueue.values()) {
                separately.addAll(dataLines(run(world(who), "How many are waiting?",
                        List.of(Map.entry(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", queue.name()))))));
            }
            // The same scoped reads, each queue once, and nothing a reviewer of this role cannot see.
            assertThat(combined).as(who.name()).containsExactlyElementsOf(separately);
            assertThat(String.join(" ", combined)).as(who.name()).doesNotContain("available only to");
        }
        // The answer from the combined result is verified; a count it does not state is refused.
        Sent right = run(world(WaviEvaluationWorld.HR), "What needs my attention?",
                List.of(Map.entry(WaviTools.GET_REVIEW_QUEUE, Map.of())),
                "You have 3 submitted timesheets and 2 profile change requests awaiting your review, and 2 document "
                        + "requests assigned to you for fulfillment.");
        assertThat(right.rejections()).isEmpty();
        assertThat(right.reply()).contains("3 submitted timesheets");
        // Known limitation, not changed here: the turn's calendar periods are evidence, so a wrong count that equals a
        // day or month number (11 = November) is not caught by the number check. 47 cannot be a date part.
        Sent wrong = run(world(WaviEvaluationWorld.HR), "What needs my attention?",
                List.of(Map.entry(WaviTools.GET_REVIEW_QUEUE, Map.of())),
                "You have 47 submitted timesheets awaiting your review.");
        assertThat(wrong.rejections()).isNotEmpty();
        assertThat(wrong.reply()).doesNotContain("47 submitted timesheets");
    }

    /** An employee without delegated review access reads no queue, named or not. */
    @Test
    void aUserWhoReviewsNothingReadsNoQueue() {
        for (Map<String, Object> input : List.<Map<String, Object>>of(Map.of(), Map.of("queue", "TIMESHEETS"))) {
            Sent sent = run(world(WaviEvaluationWorld.EMPLOYEE), "What needs my attention?",
                    List.of(Map.entry(WaviTools.GET_REVIEW_QUEUE, input)));
            assertThat(sent.toolResults()).as(String.valueOf(input)).doesNotContain("awaiting your review");
        }
    }

    /** open_page offers only the pages the user's role has; the tool itself still refuses any other page. */
    @Test
    @SuppressWarnings("unchecked")
    void openPageOffersOnlyThePagesTheRoleHas() {
        for (WaviEvaluationWorld.Person who : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.ADMIN)) {
            Sent sent = run(world(who), "Hi", List.of());
            List<String> offered = (List<String>) ((Map<String, Object>) properties(sent.tool(WaviTools.OPEN_PAGE))
                    .get("page")).get("enum");
            List<String> expected = java.util.Arrays.stream(MyHrConversationIntents.Page.values())
                    .filter(page -> page.availableTo(who.role())).map(Enum::name).toList();
            assertThat(offered).as(who.name()).containsExactlyElementsOf(expected);
        }
        // Not offered, and refused if asked for anyway.
        Sent employee = run(world(WaviEvaluationWorld.EMPLOYEE), "Open reports",
                List.of(Map.entry(WaviTools.OPEN_PAGE, Map.of("page", "REPORTS"))));
        assertThat(employee.toolResults()).doesNotContain("Open Reports");
        assertThat(employee.reply()).doesNotContainIgnoringCase("opening reports");
        Map<String, Object> hrPages = (Map<String, Object>) properties(run(world(WaviEvaluationWorld.HR), "Hi",
                List.of()).tool(WaviTools.OPEN_PAGE)).get("page");
        assertThat((List<String>) hrPages.get("enum")).contains("REPORTS", "DELEGATED_ACCESS")
                .doesNotContain("AUDIT_LOG", "ORGANIZATION_SETTINGS");
    }
}
