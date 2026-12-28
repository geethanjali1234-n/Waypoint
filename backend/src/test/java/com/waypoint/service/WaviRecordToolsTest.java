package com.waypoint.service;

import com.waypoint.dto.myhr.AuditHistoryResponse;
import com.waypoint.dto.myhr.AuditLogEntryResponse;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalListResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalResponse;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.AuditEventCategory;
import com.waypoint.enums.UserRole;
import com.waypoint.enums.AccountStatus;
import com.waypoint.entity.AuditLog;
import com.waypoint.security.MyHrAuthenticatedUserService;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The five record tools as production offers them, for each role, through the real agent loop and chat service with a
 * scripted model: what the model may call, what it is given (records within the role's scope, names as handles,
 * identifiers as placeholders, personal values never), and what the user gets back. Synthetic data only; no paid call.
 */
class WaviRecordToolsTest {

    private static final Pattern HANDLE = Pattern.compile("\\[(P\\d+)\\]");
    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    /** A scripted model: each call asks for the next step; records everything it was sent. */
    static final class Model implements CompliantModel.ReviewStub {
        final List<Function<Model, ClaudeChatClient.ToolTurn>> steps;
        final List<String> toolResults = new ArrayList<>();
        final List<String> firstUserMessage = new ArrayList<>();
        final List<List<String>> offered = new ArrayList<>();
        final StringBuilder everythingSent = new StringBuilder();
        /** The messages of the latest call, as sent (history, question, reminders, tool results). */
        String lastSent = "";
        int calls;
        String reviewVerdict;

        @SafeVarargs
        Model(Function<Model, ClaudeChatClient.ToolTurn>... steps) {
            this.steps = List.of(steps);
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                everythingSent.append(system).append(messages);
                String input = String.valueOf(messages);
                String verdict = reviewVerdict != null ? reviewVerdict
                        : CompliantModel.reviewVerdict(input);
                return new ClaudeChatClient.ToolTurn(verdict, List.of(), List.of(), ClaudeChatClient.RouteUsage.NONE, "review-stub");
            }
            calls++;
            everythingSent.append(system).append(messages).append(tools);
            lastSent = String.valueOf(messages);
            offered.add(tools.stream().map(ClaudeChatClient.ToolDefinition::name).toList());
            if (firstUserMessage.isEmpty()) firstUserMessage.add(String.valueOf(messages.getLast().get("content")));
            Object last = messages.getLast().get("content");
            if (last instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                        toolResults.add(String.valueOf(map.get("content")));
                    }
                }
            }
            return steps.get(Math.min(calls - 1, steps.size() - 1)).apply(this);
        }

        String lastResult() {
            return toolResults.getLast();
        }

        /** The handle the question's own name became. */
        String handleInQuestion() {
            Matcher matcher = HANDLE.matcher(firstUserMessage.getFirst());
            return matcher.find() ? matcher.group(1) : null;
        }
    }

    static Function<Model, ClaudeChatClient.ToolTurn> call(String tool, Map<String, Object> input) {
        return model -> {
            String id = "call-" + model.calls;
            return new ClaudeChatClient.ToolTurn("", List.of(new ClaudeChatClient.ToolCall(id, tool, input)),
                    List.of(Map.of("type", "tool_use", "id", id, "name", tool, "input", input)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        };
    }

    static Function<Model, ClaudeChatClient.ToolTurn> callForQuestionPerson(String tool) {
        return model -> call(tool, Map.of("person", model.handleInQuestion())).apply(model);
    }

    static Function<Model, ClaudeChatClient.ToolTurn> say(Function<Model, String> text) {
        return model -> {
            String reply = text.apply(model);
            return new ClaudeChatClient.ToolTurn(reply, List.of(), List.of(Map.of("type", "text", "text", reply)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        };
    }

    static Function<Model, ClaudeChatClient.ToolTurn> say(String text) {
        return say(model -> text);
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, Model model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }

    private static List<String> recordToolsAndNonDataTools() {
        return List.copyOf(WaviAgentTools.OFFERED);
    }

    // --- What the model is offered ------------------------------------------------------------------------------------

    @Test
    void everyRoleIsOfferedTheRecordToolsAndNoneOfTheQuestionShapedTools() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Model model = new Model(say("Hello."));
            ask(world(person, model), "hi");
            List<String> offered = model.offered.getFirst();
            // The Audit History is a Company Admin page, so its tool is offered to Company Admins only.
            List<String> expected = WaviRecordTools.NAMES.stream().filter(tool -> person.role() == UserRole.COMPANY_ADMIN
                    || (!WaviRecordTools.GET_AUDIT_HISTORY.equals(tool) && !WaviRecordTools.GET_ORGANIZATION_SETTINGS.equals(tool)
                    && !WaviRecordTools.GET_COMPENSATION.equals(tool)))
                    .filter(tool -> person.role() != UserRole.EMPLOYEE || (!WaviRecordTools.GET_WORKFORCE_REPORT.equals(tool)
                            && !WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT.equals(tool)
                            && !WaviRecordTools.GET_TIMESHEET_REPORT.equals(tool)
                            && !WaviRecordTools.GET_TIMESHEET_COVERAGE.equals(tool))).toList();
            assertThat(offered).as(person.role().name()).containsAll(expected)
                    .allMatch(recordToolsAndNonDataTools()::contains)
                    .doesNotContain(WaviTools.GET_MY_PROFILE_FIELD, WaviTools.GET_MY_TIMESHEETS, WaviTools.LIST_MY_TIMESHEETS,
                            WaviTools.GET_TEAM_TIMESHEETS, WaviTools.ANALYZE_TEAM_HOURS, WaviTools.FIND_PEOPLE,
                            WaviAgentTools.LIST_PEOPLE, WaviTools.GET_TEAM_MEMBER, WaviTools.UNSUPPORTED_FIELD);
            // The review queues are reviewers' only, as before.
            if (person.role() == UserRole.EMPLOYEE) assertThat(offered).doesNotContain(WaviTools.GET_REVIEW_QUEUE);
            else assertThat(offered).contains(WaviTools.GET_REVIEW_QUEUE);
            if (person.role() != UserRole.COMPANY_ADMIN) assertThat(offered).doesNotContain(WaviRecordTools.GET_AUDIT_HISTORY);
        }
    }

    @Test
    void theServersOwnWiringOffersTheRecordTools() {
        List<String> offered = new ArrayList<>();
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withInitializer(context -> {
                    context.getBeanFactory().setConversionService(
                            org.springframework.boot.convert.ApplicationConversionService.getSharedInstance());
                    ClaudeChatClient claude = org.mockito.Mockito.mock(ClaudeChatClient.class);
                    org.mockito.Mockito.when(claude.converse(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean(),
                            org.mockito.ArgumentMatchers.anyInt())).thenAnswer(invocation -> {
                                List<ClaudeChatClient.ToolDefinition> tools = invocation.getArgument(2);
                                tools.forEach(tool -> offered.add(tool.name()));
                                return new ClaudeChatClient.ToolTurn("Hello.", List.of(),
                                        List.of(Map.of("type", "text", "text", "Hello.")), ClaudeChatClient.RouteUsage.NONE, "s");
                            });
                    context.getBeanFactory().registerSingleton("claudeChatClient", claude);
                    context.getBeanFactory().registerSingleton("approvals", APPROVED);
                })
                .withUserConfiguration(WaviAgentLoop.class)
                .withPropertyValues("waypoint.myhr.agent.enabled=true")
                .run(context -> {
                    var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, new WaviEvaluationWorld.Options());
                    world.service.useWavyAiAuthorization(APPROVED);
                    world.service.useAgentLoop(context.getBean(WaviAgentLoop.class));
                    ask(world, "hi");
                });
        // HR is asking: every record tool except the Company Admin's Audit History.
        assertThat(offered).containsAll(WaviRecordTools.NAMES.stream()
                        .filter(tool -> !WaviRecordTools.GET_AUDIT_HISTORY.equals(tool)
                                && !WaviRecordTools.GET_ORGANIZATION_SETTINGS.equals(tool)
                                && !WaviRecordTools.GET_COMPENSATION.equals(tool)).toList())
                .allMatch(WaviAgentTools.OFFERED::contains)
                .doesNotContain(WaviTools.GET_MY_PROFILE_FIELD, WaviTools.GET_TEAM_TIMESHEETS, WaviRecordTools.GET_AUDIT_HISTORY,
                        WaviRecordTools.GET_COMPENSATION);
    }

    // --- Employee ------------------------------------------------------------------------------------------------------

    @Test
    void sameNamedEmployeesAreNotCombinedIntoOnePersonsTimesheetTotal() {
        var world = world(WaviEvaluationWorld.ADMIN, new Model(say("Done.")));
        var sources = mock(WaviRecordTools.Sources.class);
        var first = new WaviEvaluationWorld.Person("shared-one", UserRole.EMPLOYEE, "Alex Jordan", "E1", "Analyst", "Manager");
        var second = new WaviEvaluationWorld.Person("shared-two", UserRole.EMPLOYEE, "Alex Jordan", "E2", "Analyst", "Manager");
        var firstRow = mock(EmployeeSummaryResponse.class);
        var secondRow = mock(EmployeeSummaryResponse.class);
        when(firstRow.userId()).thenReturn(first.userId());
        when(secondRow.userId()).thenReturn(second.userId());
        when(sources.people(world.actor)).thenReturn(List.of(firstRow, secondRow));
        when(sources.timesheets(world.actor)).thenReturn(List.of(
                WaviEvaluationWorld.timesheet(first, null, WaviEvaluationWorld.TIMESHEETS.getFirst()),
                WaviEvaluationWorld.timesheet(second, null, WaviEvaluationWorld.TIMESHEETS.getLast())));
        var tool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> t.name().equals(WaviRecordTools.GET_TIMESHEETS)).findFirst().orElseThrow();
        String result = WaviDataMinimizer.named(tool.execute(world.actor, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now())).text());
        assertThat(result).contains("match: 2", "indistinguishable names", "80 h in total")
                .doesNotContain("Per person:", "Alex Jordan: 80 h");
    }

    @Test
    void aRecordsPermittedActionComesFromTimesheetServicesReviewRuleAndStaysWithItsOwnersAccount() {
        var world = world(WaviEvaluationWorld.ADMIN, new Model(say("Done.")));
        var sources = mock(WaviRecordTools.Sources.class);
        var first = new WaviEvaluationWorld.Person("owner-one", UserRole.EMPLOYEE, "Alex Jordan", "E1", "Analyst", "Manager");
        var second = new WaviEvaluationWorld.Person("owner-two", UserRole.EMPLOYEE, "Alex Jordan", "E2", "Analyst", "Manager");
        var submitted = WaviEvaluationWorld.TIMESHEETS.getLast();
        var reviewable = WaviEvaluationWorld.timesheet(first, null, submitted);
        when(sources.timesheets(world.actor)).thenReturn(List.of(reviewable,
                WaviEvaluationWorld.timesheet(second, null, submitted)));
        // TimesheetService decides: only the first submitted sheet may be approved or rejected by this user now.
        when(sources.reviewableTimesheetIds(world.actor)).thenReturn(java.util.Set.of(reviewable.id()));
        var tool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> t.name().equals(WaviRecordTools.GET_TIMESHEETS)).findFirst().orElseThrow();
        var rows = tool.execute(world.actor, WaviToolArguments.Validated.EMPTY, new WaviTool.Context(LocalDate.now()))
                .evidence().rows();
        assertThat(rows).hasSize(2);
        // The action is typed on the record it belongs to, keyed to the owner's account, never moved by name.
        assertThat(rows).filteredOn(row -> row.subject().contains(first.userId()))
                .singleElement().extracting(WaviToolResult.Row::actions).isEqualTo(java.util.Set.of("REVIEW"));
        assertThat(rows).filteredOn(row -> row.subject().contains(second.userId()))
                .singleElement().extracting(WaviToolResult.Row::actions).isEqualTo(java.util.Set.of());
    }

    @Test
    void aSelfReferenceIsAlwaysTheSignedInAccountNeverASearchOfOtherNames() {
        // "me", "my own" and the user's own name all mean the authenticated account: its records are "you", and no
        // one else's record (a direct report's) is read in its place.
        for (String reference : List.of("me", "my own", WaviEvaluationWorld.HR.name())) {
            Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("person", reference)), say("Done."));
            ask(world(WaviEvaluationWorld.HR, model), "show my timesheets");
            assertThat(model.lastResult()).as(reference).contains("- you |").doesNotContain("[P", "Asha", "Ravi");
        }
    }

    @Test
    void aQuestionAboutTheUserThemselfStillSaysWhoReportsToThem() {
        // Read for "me" only, the user's own row still states their direct reports (the Employees page's list), so
        // "do I have direct reports?" is never answered "none" from a row that simply did not list them.
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of("person", "me")), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "do I have any direct reports?");
        assertThat(model.lastResult()).contains("(you)", "your direct reports: 2 ([P").doesNotContain("Asha", "Ravi");
    }

    @Test
    void aRecordWhoseDaysALaterSubmissionAlsoCoversSaysSo() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-10-12/2026-10-12")), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "hours on oct 12");
        // The two submissions overlap: the rejected one states that it supplies nothing to Hours Overview, the
        // resubmission (whose 8 h are the day's Hours Overview) needs no note.
        assertThat(model.lastResult()).containsOnlyOnce("counted in Hours Overview: 0 h (rejected hours are not counted)")
                .contains("Hours Overview within 2026-10-12 to 2026-10-12: 8 h in total");
    }

    @Test
    void aTotalAddingARejectedWeeksHoursToItsResubmissionIsNeverGiven() {
        // Week of Oct 12: a rejected 40 h timesheet and a 24 h resubmission of Oct 12-14. Hours Overview is 24 h.
        String wrong = "You logged 64 h that week: 40 h in the rejected timesheet and 24 h in the resubmission.";
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-10-12/2026-10-18")),
                say(wrong), say(wrong), say(wrong));
        String answer = ask(world(WaviEvaluationWorld.EMPLOYEE, model), "how many hours did I log the week of oct 12");
        assertThat(model.toolResults.getFirst()).contains("Hours Overview within 2026-10-12 to 2026-10-18: 24 h in total",
                "counted in Hours Overview: 0 h (rejected hours are not counted)");
        assertThat(answer).doesNotContain("64");
    }

    @Test
    void theHoursOverviewTotalAndEachRecordsCountedPartAreGivenAsWritten() {
        String right = "Hours Overview counts 24 h for that week. Your rejected timesheet has 40 h, but rejected hours "
                + "are not counted; the 24 h of your resubmission are.";
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-10-12/2026-10-18")), say(right));
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE, model), "how many hours did I log the week of oct 12"))
                .isEqualTo(right);
    }

    @Test
    void everyListedRecordsCountedHoursAddUpToTheHoursOverviewTotal() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "how many hours did I log in total");
        String shown = model.lastResult();
        java.util.regex.Matcher total = java.util.regex.Pattern.compile("Hours Overview: (\\d+(?:\\.\\d+)?) h in total").matcher(shown);
        assertThat(total.find()).as(shown).isTrue();
        // Each record supplies its counted hours (its own hours when no note says otherwise): they add up exactly to
        // the total the Timesheets page shows, while the records' own hours add up to more.
        java.math.BigDecimal counted = java.math.BigDecimal.ZERO;
        java.math.BigDecimal entered = java.math.BigDecimal.ZERO;
        java.util.regex.Pattern record = java.util.regex.Pattern.compile(
                "^- you \\| [^|]+ \\| (\\w+) \\| (\\d+(?:\\.\\d+)?) h(?:.*counted in Hours Overview: (\\d+(?:\\.\\d+)?) h)?",
                java.util.regex.Pattern.MULTILINE);
        int records = 0;
        for (java.util.regex.Matcher row = record.matcher(shown); row.find(); records++) {
            java.math.BigDecimal own = new java.math.BigDecimal(row.group(2));
            entered = entered.add(own);
            counted = counted.add(row.group(3) == null ? own : new java.math.BigDecimal(row.group(3)));
        }
        assertThat(records).as(shown).isGreaterThan(1);
        assertThat(counted).as(shown).isEqualByComparingTo(total.group(1));
        assertThat(entered).as(shown).isGreaterThan(counted);
    }

    @Test
    void anEmployeeGetsOnlyTheirOwnRecordAndTheirManagersName() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Here you are."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "who am i and who do I report to");
        String shown = model.lastResult();
        assertThat(shown).contains("(you)", "Senior Data Analyst", "your reporting manager", "[[V")
                .doesNotContain(WaviEvaluationWorld.EMPLOYEE.employeeId(), "Asha", "Priya", "Ravi",
                        WaviEvaluationWorld.COLLEAGUE.jobTitle(), WaviEvaluationWorld.HR.jobTitle());
    }

    @Test
    void anEmployeeSeesOnlyTheirOwnTimesheetsWithWaypointsTotalsAndDailyHours() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("detail", "DAILY")), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "show my timesheets with daily hours");
        String shown = model.lastResult();
        assertThat(shown).contains("h in total", "- you |", "daily: ").doesNotContain("Ravi", "awaiting your review");
        assertThat(shown).doesNotContain("Per person");
    }

    @Test
    void aPeriodFilterCountsOnlyTheHoursInsideIt() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-10-12/2026-10-12")), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "hours on oct 12");
        // The two submissions overlap: Hours Overview chooses one entry instead of adding both.
        assertThat(model.lastResult()).contains("Hours Overview within 2026-10-12 to 2026-10-12: 8 h in total",
                "Latest submission date among matching records: 2026-10-20", "not a payroll total");
    }

    // --- HR ------------------------------------------------------------------------------------------------------------

    @Test
    void hrSeesTheirCurrentDirectReportsOnlyAsHandlesWithIdsAsPlaceholders() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "list my team");
        String shown = model.lastResult();
        assertThat(shown).contains("match: 3", "(you)", "QA Engineer", "Senior Data Analyst", "[P")
                .doesNotContain("Asha", "Ravi", "Hari", WaviEvaluationWorld.COLLEAGUE.employeeId(),
                        WaviEvaluationWorld.EMPLOYEE.employeeId(), WaviEvaluationWorld.FORMER_REPORT.employeeId(),
                        "Former Report");
    }

    @Test
    void hrSeesTheirTeamsTimesheetsWithTotalsAndWhatAwaitsThemButNeverAFormerReports() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "what has my team logged?");
        String shown = model.lastResult();
        // Page parity: the Timesheets page still lists the former report's earlier submission as history, so Wavy does
        // too - unnamed (outside HR's current scope) and never awaiting HR's review.
        assertThat(shown).contains("Per person:", "awaiting your review").doesNotContain("Asha", "Ravi", "Former");
        for (String line : shown.split("\n")) {
            if (line.contains("[another person]")) assertThat(line).doesNotContain("awaiting your review");
        }
        // 3 team submissions are awaiting HR (the former report's is not reviewable, as in the review queue).
        assertThat(shown.split("awaiting your review", -1)).hasSize(4);
    }

    @Test
    void aPersonHandleNarrowsTheRecordsToThatPerson() {
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_TIMESHEETS), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "show the timesheets of Ravi Teja");
        String shown = model.lastResult();
        assertThat(shown).contains("match: 3", "Per person:\n- [P").doesNotContain("(you)");
        // One person's three records, and only theirs.
        List<String> rows = shown.lines().filter(line -> line.startsWith("- [P") && line.contains(" | ")).toList();
        assertThat(rows).hasSize(3);
        assertThat(rows.stream().map(row -> row.substring(0, row.indexOf(' ', 2))).distinct()).hasSize(1);
    }

    @Test
    void aMisspelledOrLowercaseNameIsMarkedSoTheModelKnowsWhoWasMeant() {
        for (String question : List.of("how many hours did ravii log?", "how many hours did ravi teja log?",
                "hours for teja please")) {
            Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Done."));
            ask(world(WaviEvaluationWorld.HR, model), question);
            String shown = model.lastResult();
            assertThat(shown).as(question).contains("| possible name match | role EMPLOYEE | job title QA Engineer");
            assertThat(shown.split("possible name match", -1)).as(question).hasSize(2);
        }
    }

    @Test
    void anEmployeeIdIsFilledIntoTheAnswerButNeverSentToClaude() {
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_PEOPLE),
                say(m -> {
                    Matcher id = Pattern.compile("employee ID (\\[\\[V\\d+\\]\\])").matcher(m.lastResult());
                    return "[" + m.handleInQuestion() + "]'s employee ID is " + (id.find() ? id.group(1) : "?") + ".";
                }));
        String answer = ask(world(WaviEvaluationWorld.HR, model), "What is Ravi Teja's employee ID?");
        assertThat(answer).isEqualTo("Ravi Teja's employee ID is " + WaviEvaluationWorld.COLLEAGUE.employeeId() + ".");
        assertThat(model.everythingSent.toString()).doesNotContain(WaviEvaluationWorld.COLLEAGUE.employeeId(), "Ravi");
    }

    @Test
    void profileChangeRequestsNeverCarryTheRequestedValues() {
        Model model = new Model(call(WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of("whose", "OTHERS")),
                say("Two requests are waiting."));
        String answer = ask(world(WaviEvaluationWorld.HR, model), "which profile changes are waiting for me?");
        String shown = model.lastResult();
        assertThat(shown).contains("field ADDRESS", "field PHONE_NUMBER", "awaiting your review",
                "values: shown on the Profile Change Requests page");
        assertThat(model.everythingSent.toString() + answer).doesNotContain(WaviEvaluationWorld.REQUESTED_VALUE_SENTINEL);
    }

    // --- Company Admin --------------------------------------------------------------------------------------------------

    @Test
    void aCompanyAdminSeesTheOrganizationsPeopleAndSubmittedTimesheets() {
        Model people = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.ADMIN, people), "how many people do we have?");
        assertThat(people.lastResult()).contains("match: 4", "by role: COMPANY_ADMIN 1, EMPLOYEE 2, HR 1")
                .doesNotContain("Asha", "Ravi", "Hari", "Anil");

        Model sheets = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.ADMIN, sheets), "timesheets across the company");
        assertThat(sheets.lastResult()).contains("match: 4", "Per person:", "awaiting your review").doesNotContain("Former");
    }

    @Test
    void documentRequestsAreListedWithoutPersonalDetailsOrDescriptions() {
        Model model = new Model(call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.ADMIN, model), "any document requests?");
        assertThat(model.lastResult()).contains("match: 3", "EMPLOYMENT_VERIFICATION", "PENDING")
                .doesNotContain(WaviEvaluationWorld.REQUESTED_VALUE_SENTINEL, "Asha", "Ravi", "Hari");
    }

    @Test
    void payrollReadinessIsForReviewersOnly() {
        Model employee = new Model(call(WaviRecordTools.GET_PAYROLL, Map.of()), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, employee), "when is payroll?");
        assertThat(employee.lastResult()).doesNotContain("Payroll readiness");
    }

    // --- Contact details, Audit History, offer letter approvals, payroll months -------------------------------------------

    /** The placeholder a result shows after a label ("phone [[V3]]"). */
    private static String placeholder(String result, String label) {
        Matcher matcher = Pattern.compile(Pattern.quote(label) + " (\\[\\[V\\d+\\]\\])").matcher(result);
        return matcher.find() ? matcher.group(1) : "?";
    }

    @Test
    void ownContactDetailsAreFilledIntoTheAnswerButNeverSentToClaudeNowOrInAFollowUp() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "Your phone number is " + placeholder(m.lastResult(), "phone") + " and your address is "
                        + placeholder(m.lastResult(), "address") + "."));
        var world = world(WaviEvaluationWorld.EMPLOYEE, model);
        var profile = world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId());
        when(profile.phoneNumber()).thenReturn("+1 312 555 0147");
        when(profile.personalEmail()).thenReturn("asha.home@example.org");
        when(profile.streetAddress()).thenReturn("12 Lake Road");
        when(profile.city()).thenReturn("Springfield");
        var history = StampedHistory.asked(world.service, world.actor, List.of(), "what phone and address do I have on file?");
        assertThat(history.getLast().content())
                .isEqualTo("Your phone number is +1 312 555 0147 and your address is 12 Lake Road, Springfield.");
        assertThat(model.lastResult()).contains("personal email [[V");
        // The follow-up replays that answer as history: its filled-in values go back to Claude only as placeholders.
        StampedHistory.asked(world.service, world.actor, history, "and is that the address payroll uses?");
        assertThat(model.calls).isGreaterThan(2);
        assertThat(model.everythingSent.toString()).doesNotContain("555 0147", "asha.home", "Lake Road", "Springfield");
    }

    @Test
    void aReviewerSeesSomeonesPersonalEmailOnlyAsAPlaceholder() {
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_PEOPLE),
                say(m -> "[" + m.handleInQuestion() + "]'s personal e-mail is " + placeholder(m.lastResult(), "personal email") + "."));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(new EmployeeSummaryResponse(
                WaviEvaluationWorld.COLLEAGUE.userId(), WaviEvaluationWorld.COLLEAGUE.employeeId(),
                WaviEvaluationWorld.COLLEAGUE.name(), "EMPLOYEE", null, "ravi.personal@example.org",
                WaviEvaluationWorld.COLLEAGUE.jobTitle(), null, null, WaviEvaluationWorld.HR.name(), null)));
        String answer = ask(world, "what is Ravi Teja's personal email?");
        assertThat(answer).isEqualTo("Ravi Teja's personal e-mail is ravi.personal@example.org.");
        assertThat(model.everythingSent.toString()).doesNotContain("ravi.personal", "Ravi");
    }

    private static AuditLogEntryResponse auditEvent(String id, LocalDateTime at, AuditActionType type, String label,
                                                    AuditEventCategory category, String description,
                                                    WaviEvaluationWorld.Person by, String byId, String byName,
                                                    String entityType, String entityId, String entityName,
                                                    Object before, Object after) {
        return new AuditLogEntryResponse(id, at, type, label, category, description, by == null ? byId : by.userId(),
                "login-of-" + (by == null ? byId : by.userId()), by == null ? byName : by.name(), "COMPANY_ADMIN",
                entityType, entityId, entityName, before, after, "SUCCESS", "WEB");
    }

    @Test
    void aCompanyAdminGetsAccountHistoryFromTheAuditHistoryWithoutChangedValuesOrDescriptions() {
        var colleague = WaviEvaluationWorld.COLLEAGUE;
        var admin = WaviEvaluationWorld.ADMIN;
        AuditLogEntryResponse deactivated = auditEvent("ev-1", LocalDateTime.of(2026, 10, 20, 15, 30),
                AuditActionType.ACCOUNT_STATUS_CHANGED, "Account status changed", AuditEventCategory.ACCOUNT_MANAGEMENT,
                "Deactivated ravi.teja@eval.example after notice", admin, null, null, "USER", colleague.userId(),
                colleague.name(), Map.of("accountStatus", "ACTIVE"), Map.of("accountStatus", "INACTIVE", "note", "SECRET-NOTE"));
        AuditQueryService audit = mock(AuditQueryService.class);
        when(audit.getHistory(eq(admin.userId()), any())).thenAnswer(call -> {
            AuditQueryService.AuditHistoryQuery query = call.getArgument(1);
            List<AuditLogEntryResponse> items = colleague.userId().equals(query.entityId()) ? List.of(deactivated) : List.of();
            return new AuditHistoryResponse(items, 0, 100, items.size(), 1, List.of(), List.of());
        });
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_AUDIT_HISTORY),
                say(m -> "You deactivated [" + m.handleInQuestion() + "]'s account on 2026-10-20."));
        var world = world(admin, model);
        world.service.useAuditQueryService(audit);
        when(world.employees.accountCreatedAt(admin.userId(), colleague.userId())).thenReturn(LocalDateTime.of(2024, 3, 4, 10, 0));
        String answer = ask(world, "when was Ravi Teja's account deactivated, and by whom?");
        assertThat(answer).isEqualTo("You deactivated Ravi Teja's account on 2026-10-20.");
        assertThat(model.lastResult()).contains("account record created 2024-03-04", "2026-10-20 | Account status changed",
                "by you", "about [P", "account status ACTIVE to INACTIVE");
        assertThat(model.everythingSent.toString()).doesNotContain("Ravi", "ravi.teja", "SECRET-NOTE", "after notice", "login-of-");
    }

    @Test
    void aFailedAccountCreationLookupNeverHidesTheAuditEvents() {
        // Q10 of the December 7 run: an optional read failing must not take the events already read with it.
        var colleague = WaviEvaluationWorld.COLLEAGUE;
        var admin = WaviEvaluationWorld.ADMIN;
        AuditLogEntryResponse activated = auditEvent("ev-3", LocalDateTime.of(2026, 11, 5, 9, 0),
                AuditActionType.ACCOUNT_STATUS_CHANGED, "Account status changed", AuditEventCategory.ACCOUNT_MANAGEMENT,
                "Activated", admin, null, null, "USER", colleague.userId(), colleague.name(),
                Map.of("accountStatus", "INACTIVE"), Map.of("accountStatus", "ACTIVE"));
        AuditQueryService audit = mock(AuditQueryService.class);
        when(audit.getHistory(eq(admin.userId()), any())).thenAnswer(call -> {
            AuditQueryService.AuditHistoryQuery query = call.getArgument(1);
            List<AuditLogEntryResponse> items = colleague.userId().equals(query.entityId()) ? List.of(activated) : List.of();
            return new AuditHistoryResponse(items, 0, 100, items.size(), 1, List.of(), List.of());
        });
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_AUDIT_HISTORY),
                say(m -> "You activated [" + m.handleInQuestion() + "]'s account on 2026-11-05."));
        var world = world(admin, model);
        world.service.useAuditQueryService(audit);
        when(world.employees.accountCreatedAt(admin.userId(), colleague.userId()))
                .thenThrow(new IllegalArgumentException("lookup failed"));
        String answer = ask(world, "when was Ravi Teja's account activated?");
        assertThat(answer).isEqualTo("You activated Ravi Teja's account on 2026-11-05.");
        assertThat(model.lastResult()).contains("account status INACTIVE to ACTIVE",
                "The account record's creation date could not be read").doesNotContain("lookup failed");
    }

    @Test
    void theAuditToolReadsTheRealAuditServiceOverControlledRecords() {
        var admin = WaviEvaluationWorld.ADMIN;
        MongoTemplate mongo = mock(MongoTemplate.class);
        MyHrAuthenticatedUserService users = mock(MyHrAuthenticatedUserService.class);
        when(users.require(eq(admin.userId()), any(), eq(false))).thenReturn(new MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                admin.userId(), "ADMINLOGIN", "admin@eval.example", UserRole.COMPANY_ADMIN, WaviEvaluationWorld.ORG,
                AccountStatus.ACTIVE, false));
        AuditLog created = AuditLog.builder().id("log-1").organizationId(WaviEvaluationWorld.ORG)
                .actionType(AuditActionType.ACCOUNT_STATUS_CHANGED).performedAt(LocalDateTime.of(2026, 11, 20, 10, 0))
                .performedByUserId(admin.userId()).build();
        when(mongo.count(any(Query.class), eq(AuditLog.class))).thenReturn(1L);
        when(mongo.find(any(Query.class), eq(AuditLog.class))).thenReturn(List.of(created));
        Model model = new Model(call(WaviRecordTools.GET_AUDIT_HISTORY, Map.of("category", "ACCOUNT_MANAGEMENT")),
                say("There was 1 account management event, on 2026-11-20."));
        var world = world(admin, model);
        world.service.useAuditQueryService(new AuditQueryService(mongo, users));
        String answer = ask(world, "show recent account activations");
        assertThat(model.lastResult()).contains("Audit History events that match: 1", "2026-11-20", "by you");
        assertThat(answer).contains("1 account management event", "2026-11-20");
    }

    @Test
    void auditEventsByOrAboutSomeoneOutsideTheUsersViewNameThemOnlyAsFilledInValues() {
        AuditLogEntryResponse upload = auditEvent("ev-2", LocalDateTime.of(2026, 11, 2, 9, 0),
                AuditActionType.DOCUMENT_UPLOADED, "Document uploaded", AuditEventCategory.DOCUMENT,
                "Uploaded Relocation Policy 2026 for the team", null, "admin-a2", "Meera Iyer", "KNOWLEDGE_DOCUMENT",
                "kd-7", "Relocation Policy 2026", null, null);
        AuditQueryService audit = mock(AuditQueryService.class);
        when(audit.getHistory(eq(WaviEvaluationWorld.ADMIN.userId()), any()))
                .thenReturn(new AuditHistoryResponse(List.of(upload), 0, 100, 1, 1, List.of(), List.of()));
        Model model = new Model(call(WaviRecordTools.GET_AUDIT_HISTORY, Map.of("category", "DOCUMENT")),
                say(m -> placeholder(m.lastResult(), "| by") + " uploaded " + placeholder(m.lastResult(), "knowledge document")
                        + " on 2026-11-02."));
        var world = world(WaviEvaluationWorld.ADMIN, model);
        world.service.useAuditQueryService(audit);
        String answer = ask(world, "what was uploaded recently?");
        assertThat(answer).isEqualTo("Meera Iyer uploaded Relocation Policy 2026 on 2026-11-02.");
        assertThat(model.lastResult()).contains("Audit History events that match: 1", "Document uploaded", "category DOCUMENT");
        assertThat(model.everythingSent.toString()).doesNotContain("Meera", "Relocation", "Uploaded", "login-of-");
    }

    @Test
    void documentRequestsShowWhoRejectedThemAndEachOfferLettersApprovalButNeverItsPayOrForm() {
        var admin = WaviEvaluationWorld.ADMIN;
        var hr = WaviEvaluationWorld.HR;
        OfferLetterApprovalResponse pending = new OfferLetterApprovalResponse("dr-emp-a1-hr-a1", "PENDING_APPROVAL",
                "Asha Rao", "Data Analyst", "FULL_TIME", "W2", "2026-12-01", "2026-11-03", "PAYRATE-SENTINEL 185000",
                "Remote", "Duties text", hr.userId(), hr.name(), LocalDateTime.of(2026, 11, 3, 11, 0), null, null, null,
                "doc-9", "{\"form\":\"FORM-SENTINEL\"}", false, true, false, "OFFER_LETTER", "Offer letter", "offer.pdf",
                "application/pdf", true, admin.name());
        OfferLetterApprovalService approvals = mock(OfferLetterApprovalService.class);
        when(approvals.list(admin.userId())).thenReturn(new OfferLetterApprovalListResponse(1, 0, 0, List.of(pending)));
        Model model = new Model(call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of()), say("Done."));
        var world = world(admin, model);
        world.service.useOfferLetterApprovalService(approvals);
        var requests = new ArrayList<>(world.documents.list(admin.userId()));
        requests.add(new com.waypoint.dto.myhr.DocumentRequestResponse("dr-rejected", WaviEvaluationWorld.COLLEAGUE.userId(),
                null, null, null, null, null, null, WaviEvaluationWorld.COLLEAGUE.name(), UserRole.EMPLOYEE, admin.userId(),
                null, admin.name(), UserRole.COMPANY_ADMIN, com.waypoint.enums.RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                "Employment verification letter", List.of(), null, null, null, null, List.of(), List.of(), null,
                com.waypoint.enums.DocumentRequestStatus.REJECTED, null, null, null, null, "Missing signature",
                admin.userId(), LocalDateTime.of(2026, 11, 1, 9, 0), null, LocalDateTime.of(2026, 11, 3, 10, 0), null, false));
        when(world.documents.list(admin.userId())).thenReturn(requests);
        ask(world, "which offer letters are waiting for my approval, and what did I reject?");
        assertThat(model.lastResult()).contains("Offer letter approvals in the organization: 1 pending, 0 approved or sent, 0 rejected.",
                "approval PENDING_APPROVAL | submitted for approval 2026-11-03 by [P", "awaiting your approval",
                "rejected 2026-11-03 by you", "rejection reason Missing signature");
        assertThat(model.everythingSent.toString()).doesNotContain("PAYRATE-SENTINEL", "185000", "FORM-SENTINEL", "Duties text",
                "Hari", "Ravi", "Asha");
    }

    @Test
    void aReviewerCanAskForAnotherPayrollMonthAndAnEmployeeStillGetsNoReadiness() {
        PayrollReadinessService readiness = mock(PayrollReadinessService.class);
        Model model = new Model(call(WaviRecordTools.GET_PAYROLL, Map.of("month", "2026-09")), say("Done."));
        var world = world(WaviEvaluationWorld.HR, model);
        world.service.usePayrollReadinessService(readiness);
        ask(world, "was payroll ready in september?");
        verify(readiness, atLeastOnce()).getReadiness(eq(WaviEvaluationWorld.HR.userId()), eq(LocalDate.of(2026, 9, 1)),
                any(), any(), any(), any(), any(), any(), anyInt(), anyInt());

        Model employee = new Model(call(WaviRecordTools.GET_PAYROLL, Map.of("month", "2026-09")), say("Done."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, employee), "was payroll ready in september?");
        assertThat(employee.lastResult()).doesNotContain("Payroll readiness");
    }

    // --- Privacy guarantees --------------------------------------------------------------------------------------------

    @Test
    void noRecordToolEverSendsAnIdentifierOrAnEmailForAnyRole() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            for (String tool : WaviRecordTools.NAMES) {
                Model model = new Model(call(tool, Map.of()), say("Done."));
                ask(world(person, model), "tell me everything");
                assertThat(WaviDataMinimizer.sensitiveShape(model.everythingSent.toString())).as(person.role() + " " + tool)
                        .isNull();
                assertThat(model.everythingSent.toString()).as(person.role() + " " + tool).doesNotContain("WPT-");
            }
        }
    }

    @Test
    void aPrivateValueCanNeverBeSentEvenIfItLooksHarmless() {
        String marked = "employee ID " + WaviDataMinimizer.privateValue("1234");
        assertThat(WaviDataMinimizer.sensitiveShape(marked)).isEqualTo("PRIVATE_VALUE");
        assertThat(WaviDataMinimizer.minimize(marked)).doesNotContain("1234");
        Map<String, String> vault = new java.util.LinkedHashMap<>();
        assertThat(WaviDataMinimizer.withValuePlaceholders(marked, vault)).isEqualTo("employee ID [[V1]]");
        assertThat(WaviDataMinimizer.unmark(marked)).isEqualTo("employee ID 1234");
    }

    @Test
    void withoutPersonHandlesTheRecordsStayInWaypointAndTheUserStillGetsThem() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), say("Here they are."));
        var world = world(WaviEvaluationWorld.HR, model);
        // A conversation without a login session cannot exchange names for handles: named records are withheld.
        String answer = world.service.chat(world.actor, "list my team", List.of()).message();
        assertThat(model.lastResult()).contains("[[L1]]").doesNotContain("QA Engineer");
        assertThat(answer).contains("Ravi Teja").doesNotContain(String.valueOf(WaviDataMinimizer.PRIVATE_OPEN));
    }

    // --- The answer contract (Astra defect 1), own records (defects 4-6), references and replay (defect 3) ------------

    /** The production loop with the scripted model exactly as written: no Basis line is added for it. */
    private static WaviEvaluationWorld rawWorld(WaviEvaluationWorld.Person person, Model model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        return world;
    }

    @Test
    void aRepeatedNoReadDenialIsNeverAcceptedAsAnAnswer() {
        // Astra's probe: the model keeps saying it has no access and reads nothing. The denial is sent back once with
        // what it lacks, and when it is repeated the user is told no verified answer could be given - never the denial.
        Model model = new Model(say("Basis: none\nI don't have access to your sign-in email."));
        model.reviewVerdict = "UNSUPPORTED";
        String answer = ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "whats my sigin emial adress");
        assertThat(answer).isEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
        assertThat(model.calls).isEqualTo(2);
        assertThat(model.toolResults).isEmpty();
    }

    @Test
    void anIndependentReviewRejectsUncitedPositiveAndNegativeRecordClaimsForEveryRole() {
        for (var actor : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            for (String claim : List.of("Basis: none\nThe requested record is approved.",
                    "Basis: none\nThere are no matching records.")) {
                Model model = new Model(say(claim));
                model.reviewVerdict = "UNSUPPORTED";
                assertThat(ask(rawWorld(actor, model), "Please check my records"))
                        .as(actor.role() + " " + claim).isEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
            }
        }
    }

    @Test
    void anIndependentReviewRejectsAnIrrelevantSuccessfulLookup() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "Basis: " + reference(m.lastResult()) + "\nYour timesheets are approved."));
        model.reviewVerdict = "UNSUPPORTED";
        assertThat(ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "What is my timesheet status?"))
                .startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
    }

    @Test
    void aPositiveReviewCannotSubstituteForARecordRead() {
        Model model = new Model(say("Basis: none\nThe requested record is approved."));
        model.reviewVerdict = "RECORD_SUPPORTED";
        assertThat(ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "Please check my records"))
                .isEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
        assertThat(model.toolResults).isEmpty();
    }

    @Test
    void spendLimitDuringCorrectionReportsTheActualLimit() {
        Model model = new Model(say("Hello."), m -> { throw new ClaudeChatClient.ClaudeSpendLimitException(); });
        model.reviewVerdict = "UNSUPPORTED";
        assertThat(ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "Hello"))
                .isEqualTo(MyHrChatService.WAVY_SPEND_LIMIT_REPLY);
    }

    @Test
    void providerRateLimitIsReportedAsBusyInsteadOfAnEvidenceFailure() {
        Model model = new Model(m -> { throw new ClaudeChatClient.ClaudeUnavailableException()
                .withDetails(429, "rate_limit_error", null, 1000); });
        assertThat(ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "Hello"))
                .isEqualTo(MyHrChatService.WAVY_BUSY_REPLY);
    }

    @Test
    void theModelThatReadsAfterTheCorrectionAnswersFromTheRecord() {
        Model model = new Model(say("I don't have access to your sign-in email."), call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "Basis: " + reference(m.lastResult()) + "\nYour sign-in email is " + placeholder(m.lastResult(), "sign-in email") + "."));
        model.reviewVerdict = "UNSUPPORTED";
        String answer = ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "whats my sigin emial adress");
        assertThat(answer).isEqualTo("Your sign-in email is " + WaviEvaluationWorld.EMPLOYEE.userId() + "@eval.example.");
        assertThat(model.everythingSent.toString()).doesNotContain(WaviEvaluationWorld.EMPLOYEE.userId() + "@eval.example");
    }

    @Test
    void anAnswerCitingAReadThatNeverHappenedOrAToolThatWasRefusedIsNotAccepted() {
        // A wrong (not offered) tool reads nothing, so it gets no reference; citing one is rejected both times.
        Model model = new Model(call("get_salary_details", Map.of()),
                say("Basis: R1\nNo sign-in email is recorded for you."));
        String answer = ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "what is my sign in email");
        assertThat(answer).isEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
        assertThat(model.lastResult()).contains("not available");
    }

    @Test
    void aLookupThatFailedIsReportedAsUnreadableNeverAsNoRecords() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()),
                say(m -> "Basis: " + reference(m.lastResult()) + "\nYou have no timesheets recorded."));
        var world = rawWorld(WaviEvaluationWorld.EMPLOYEE, model);
        when(world.timesheets.listForUser(WaviEvaluationWorld.EMPLOYEE.userId())).thenThrow(new IllegalStateException("db down"));
        String answer = ask(world, "how many timesheets do i have");
        assertThat(model.lastResult()).contains("status UNAVAILABLE", WaviAgentLoop.UNREADABLE_TEXT);
        assertThat(answer).isEqualTo(WaviAgentLoop.SOURCE_UNAVAILABLE_REPLY);
    }

    @Test
    void aSuccessfulEmptyLookupCanSupportAnEmptyAnswer() {
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()),
                say(m -> "Basis: " + reference(m.lastResult()) + "\nThere are no matching timesheets."));
        var world = rawWorld(WaviEvaluationWorld.EMPLOYEE, model);
        when(world.timesheets.listForUser(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());
        assertThat(ask(world, "Show my timesheets")).isEqualTo("There are no matching timesheets.");
        assertThat(model.lastResult()).contains("status NONE");
    }

    @Test
    void partialPeriodHoursAreNotInventedWhenDailyEntriesAreMissing() {
        var person = WaviEvaluationWorld.EMPLOYEE;
        var sheet = new com.waypoint.dto.myhr.TimesheetResponse("sheet", person.userId(), person.employeeId(),
                person.name(), person.role(), null, null, null, LocalDate.of(2026, 10, 12),
                LocalDate.of(2026, 10, 18), null, java.math.BigDecimal.valueOf(40), List.of(),
                com.waypoint.enums.TimesheetStatus.SUBMITTED, null, null, null, null, null, null, null);
        Model partial = new Model(call(WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-12/2026-10-12")), say("Done."));
        var partialWorld = world(person, partial);
        when(partialWorld.timesheets.listForUser(person.userId())).thenReturn(List.of(sheet));
        ask(partialWorld, "Show the hours for the selected date");
        assertThat(partial.lastResult()).contains("status FOUND", "cannot be calculated completely")
                .doesNotContain("40 h in total");

        Model complete = new Model(call(WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-12/2026-10-18")), say("Done."));
        var completeWorld = world(person, complete);
        when(completeWorld.timesheets.listForUser(person.userId())).thenReturn(List.of(sheet));
        ask(completeWorld, "Show the hours for the full period");
        assertThat(complete.lastResult()).contains("status FOUND", "cannot be calculated completely")
                .doesNotContain("40 h in total");
    }

    @Test
    void anUncitedReplyAfterARecordReadCannotDenyWhatWasRead() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say("Basis: none\nI don't have that information."));
        String answer = ask(rawWorld(WaviEvaluationWorld.EMPLOYEE, model), "Show my profile details");
        assertThat(answer).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
        assertThat(model.calls).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aBusinessFailureReadingProfileRequestsIsNotReportedAsAnEmptyList() {
        Model model = new Model(call(WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of()),
                say(m -> "Basis: " + reference(m.lastResult()) + "\nThere are no requests."));
        var world = rawWorld(WaviEvaluationWorld.EMPLOYEE, model);
        when(world.profileChanges.listMine(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenThrow(new com.waypoint.exception.BusinessException("source failure"));
        assertThat(ask(world, "What are my profile requests?"))
                .isEqualTo(WaviAgentLoop.SOURCE_UNAVAILABLE_REPLY);
        assertThat(model.lastResult()).contains("status UNAVAILABLE");
    }

    @Test
    void aGreetingNeedsNoRecordsOrRetrievalReminder() {
        Model model = new Model(say("Hello! How can I help you with Waypoint today?"));
        assertThat(ask(world(WaviEvaluationWorld.HR, model), "hi there")).isEqualTo("Hello! How can I help you with Waypoint today?");
        assertThat(model.calls).isEqualTo(1);
        assertThat(model.toolResults).isEmpty();
    }

    @Test
    void reviewedConversationCanContainAWorkCalculationButUncitedRecordNumbersCannot() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Model arithmetic = new Model(say("Basis: none\n7.5 hours a day for 4 days is 30 hours."));
            arithmetic.reviewVerdict = "CONVERSATION";
            assertThat(ask(rawWorld(person, arithmetic), "If I work 7.5 hours a day for 4 days, how many hours is that?"))
                    .isEqualTo("7.5 hours a day for 4 days is 30 hours.");
            assertThat(arithmetic.calls).isEqualTo(1);
            assertThat(arithmetic.toolResults).isEmpty();
            Model claim = new Model(say("Basis: none\nYou have 4 timesheets."));
            claim.reviewVerdict = "UNSUPPORTED";
            assertThat(ask(rawWorld(person, claim), "How many timesheets do I have?"))
                    .isEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
        }
    }

    @Test
    void theUsersOwnFigureIsAClaimNotEvidence() {
        // Astra's 99-versus-4 probe, through the loop: the records do not say 99, so "you have 99" is not accepted.
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEETS, Map.of()), say("You have 99 timesheets."));
        String answer = ask(world(WaviEvaluationWorld.EMPLOYEE, model), "I have 99 timesheets, right?");
        assertThat(model.lastResult()).doesNotContain(" 99 ");
        assertThat(answer).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
    }

    @Test
    void aCompanyAdminWithoutAnEmployeeProfileIsNamedAsMyProfileNamesThem() {
        // Astra defect 4: both Company Admin accounts have no employee profile; My Profile shows the organization's admin
        // name when that admin record is theirs. The own row carries that name (as a handle), never "null".
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "You are [" + ownHandle(m.lastResult()) + "]."));
        var world = world(WaviEvaluationWorld.ADMIN, model);
        var profile = world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId());
        when(profile.name()).thenReturn(null);
        when(profile.firstName()).thenReturn(null);
        when(profile.lastName()).thenReturn(null);
        when(profile.organizationAdminName()).thenReturn("Anil Shah");
        when(profile.organizationAdminEmail()).thenReturn(WaviEvaluationWorld.ADMIN.userId() + "@eval.example");
        String answer = ask(world, "who am i");
        assertThat(answer).isEqualTo("You are Anil Shah.");
        assertThat(model.lastResult()).contains("(you)").doesNotContain("null (you)", "(no name recorded)");
        assertThat(model.everythingSent.toString()).doesNotContain("Anil");
    }

    @Test
    void theUsersOwnWorkEmailIsTheirsAndIsCalledWorkEmailNotSignInEmail() {
        // Astra defect 5: the own row had no work e-mail while others' rows had one.
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "Your work email is " + placeholder(m.lastResult(), "work email") + " and you sign in with "
                        + placeholder(m.lastResult(), "sign-in email") + "."));
        var world = world(WaviEvaluationWorld.EMPLOYEE, model);
        when(world.employees.ownWorkEmail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn("asha.rao@work.example");
        String answer = ask(world, "whats my work emial");
        assertThat(answer).isEqualTo("Your work email is asha.rao@work.example and you sign in with "
                + WaviEvaluationWorld.EMPLOYEE.userId() + "@eval.example.");
        assertThat(model.everythingSent.toString()).doesNotContain("asha.rao@work");
    }

    @Test
    void aPersonFilteredLookupWorksForSomeoneWithoutAManager() {
        // Astra defect 6: a person-filtered people read for an Employee with no manager threw a NullPointerException.
        var options = new WaviEvaluationWorld.Options();
        options.noManager = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options);
        Model model = new Model(callForQuestionPerson(WaviRecordTools.GET_PEOPLE), say("Done."));
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        String answer = ask(world, "what is Asha Rao's job title?");
        assertThat(model.lastResult()).contains("(you)", "status FOUND").doesNotContain("your reporting manager");
        assertThat(answer).isEqualTo("Done.");
    }

    @Test
    void aReferenceKeepsOneMeaningForTheWholeConversationAndIsFilledOnlyFromAFreshRead() {
        // Astra defect 3: [[V1]] in a later turn resolved to a different value. Now a reference is one person's one field
        // for the conversation, a different person's value never gets it, and it is filled only from this turn's read.
        String[] ravi = new String[1];
        String[] priya = new String[1];
        Model model = new Model(
                callForQuestionPerson(WaviRecordTools.GET_PEOPLE),
                say(m -> {
                    ravi[0] = placeholder(m.lastResult(), "personal email");
                    return "It is " + ravi[0] + ".";
                }),
                call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> {
                    Matcher other = Pattern.compile("personal email (\\[\\[V\\d+\\]\\])").matcher(m.lastResult());
                    while (other.find()) if (!other.group(1).equals(ravi[0])) priya[0] = other.group(1);
                    return "Hers is " + priya[0] + ".";
                }),
                say(m -> "It is " + ravi[0] + "."),          // from memory: not accepted
                call(WaviRecordTools.GET_PEOPLE, Map.of()),   // reads again after the correction
                say(m -> "It is " + ravi[0] + "."));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(
                new EmployeeSummaryResponse(WaviEvaluationWorld.COLLEAGUE.userId(), null, WaviEvaluationWorld.COLLEAGUE.name(),
                        "EMPLOYEE", null, "alpha@home.example", "QA Engineer", null, null, WaviEvaluationWorld.HR.name(), null),
                new EmployeeSummaryResponse("emp-a3", null, "Priya Nair", "EMPLOYEE", null, "beta@home.example",
                        "Data Engineer", null, null, WaviEvaluationWorld.HR.name(), null)));
        var first = StampedHistory.asked(world.service, world.actor, List.of(), "what is Ravi Teja's personal email?");
        assertThat(first.getLast().content()).isEqualTo("It is alpha@home.example.");
        var second = StampedHistory.asked(world.service, world.actor, first, "and priya nair's?");
        assertThat(second.getLast().content()).isEqualTo("Hers is beta@home.example.");
        assertThat(priya[0]).isNotEqualTo(ravi[0]);
        var third = StampedHistory.asked(world.service, world.actor, second, "sorry, what was ravi's again?");
        assertThat(third.getLast().content()).isEqualTo("It is alpha@home.example.");
        // The replayed turns carry the model's own references, never the values the user was shown.
        assertThat(model.lastSent).contains(ravi[0], priya[0]);
        assertThat(model.everythingSent.toString()).doesNotContain("alpha@home", "beta@home", "Priya", "Ravi");
    }

    @Test
    void afterARestartEarlierAnswersAreNeverReplayedSoTheirFilledInValuesCannotReachClaude() {
        // Gap A: an earlier answer holds an address, a login ID and an organization the user was shown. A new server
        // (a restart) has no record of what the model wrote, so the visible answer is not sent - only the question.
        Model before = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                say(m -> "You live at " + placeholder(m.lastResult(), "address") + ", your login ID is "
                        + placeholder(m.lastResult(), "login ID") + " and you work at " + placeholder(m.lastResult(), "organization") + "."));
        var world = world(WaviEvaluationWorld.EMPLOYEE, before);
        var profile = world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId());
        when(profile.streetAddress()).thenReturn("12 Lake Road");
        when(profile.city()).thenReturn("Springfield");
        when(profile.loginId()).thenReturn("lgn-sentinel-4417");
        when(profile.organizationName()).thenReturn("Quillfeather Sentinel Labs");
        var history = StampedHistory.asked(world.service, world.actor, List.of(), "where do i live, what's my login and company?");
        assertThat(history.getLast().content()).contains("12 Lake Road", "lgn-sentinel-4417", "Quillfeather Sentinel Labs");

        Model after = new Model(say("Sure."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(after), APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        StampedHistory.asked(world.service, world.actor, history, "thanks, and who is my manager?");
        assertThat(after.everythingSent.toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE)
                .doesNotContain("Lake Road", "Springfield", "lgn-sentinel", "Quillfeather");
    }

    @Test
    void aLongListIsPagedAndSaysSoInsteadOfBeingCutSilently() {
        List<EmployeeSummaryResponse> many = new ArrayList<>();
        for (int index = 1; index <= 200; index++) {
            many.add(new EmployeeSummaryResponse("emp-x" + index, null, "Person Number" + index, "EMPLOYEE", null, null,
                    "Analyst Level " + index, null, LocalDate.of(2024, 1, 1).plusDays(index), WaviEvaluationWorld.HR.name(), null));
        }
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()), call(WaviRecordTools.GET_PEOPLE, Map.of("page", 2)),
                say("Done."));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(many);
        ask(world, "list everyone on my team");
        String first = model.toolResults.get(0);
        String second = model.toolResults.get(1);
        assertThat(first).contains("status PARTIAL", "People you can see in Waypoint that match: 201", "page 1 of",
                "call this tool again with page 2").doesNotContain("…");
        assertThat(first.length()).isLessThan(WaviAgentLoop.MAX_TOOL_RESULT_CHARS + 200);
        assertThat(second).contains("page 2 of");
        assertThat(first.lines().filter(line -> line.startsWith("- ")).toList())
                .doesNotContainAnyElementsOf(second.lines().filter(line -> line.startsWith("- ")).toList());
    }

    @Test
    void anOutOfRangePageDoesNotRepeatTheLastPage() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of("page", 50)), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "show the next page");
        assertThat(model.lastResult()).contains("status PARTIAL", "outside the available range", "no rows are shown")
                .doesNotContain("- [P");
    }

    @Test
    void aSingleShortenedRecordIsMarkedPartial() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of("kind", "EMPLOYEE")), say("Done."));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(
                new EmployeeSummaryResponse("emp-long", null, "Taylor Example", "EMPLOYEE", null, null,
                        "x".repeat(WaviRecordTools.PAGE_CHARS + 500), null, LocalDate.of(2024, 1, 1), WaviEvaluationWorld.HR.name(), null)));
        ask(world, "Show employee records");
        assertThat(model.lastResult()).contains("status PARTIAL", "this record is shortened");
    }

    @Test
    void notificationsUseTheAuthenticatedRecipientAndStayLocal() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            // Field-level disclosure: the read state is shared; the title and message are values Waypoint fills in
            // (titles are written by many features and may carry names or personal details).
            Model model = new Model(call(WaviRecordTools.GET_NOTIFICATIONS, Map.of()), say("[[V1]]: [[V2]]"));
            var world = world(person, model);
            var notifications = mock(InAppNotificationService.class);
            org.springframework.test.util.ReflectionTestUtils.setField(world.service, "inAppNotificationService", notifications);
            when(notifications.listNotifications(person.userId(), 100)).thenReturn(List.of(
                    com.waypoint.entity.Notification.builder().title("Private notice")
                            .message("private sentinel content").isRead(false).build()));
            when(notifications.countUnread(person.userId())).thenReturn(1L);
            String answer = ask(world, "Show my notifications");
            assertThat(answer).contains("Private notice", "private sentinel content");
            assertThat(model.everythingSent.toString()).doesNotContain("private sentinel content").doesNotContain("Private notice");
            verify(notifications).listNotifications(person.userId(), 100);
            verify(notifications).countUnread(person.userId());
        }
    }

    @Test
    void i983DetailsAreReadThroughTheAuthorizedServiceAndStayLocal() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Model model = new Model(call(WaviRecordTools.GET_I983_WORKFLOWS, Map.of()), say("It was returned: [[V1]]"));
            var world = world(person, model);
            var request = mock(com.waypoint.dto.myhr.DocumentRequestResponse.class);
            when(request.id()).thenReturn("request-private");
            when(request.documentType()).thenReturn(com.waypoint.enums.RequestedDocumentType.I983);
            when(request.originalDocumentId()).thenReturn("doc-private");
            when(request.requestedForUserId()).thenReturn(person.userId());
            when(world.documents.list(person.userId())).thenReturn(List.of(request));
            var service = mock(I983WorkflowService.class);
            org.springframework.test.util.ReflectionTestUtils.setField(world.service, "i983WorkflowService", service);
            var detail = mock(com.waypoint.dto.myhr.I983WorkflowResponse.class);
            when(detail.request()).thenReturn(request);
            when(detail.returnReason()).thenReturn("private-workflow-detail");
            when(service.get(person.userId(), "request-private")).thenReturn(detail);
            String answer = ask(world, "Show my I-983 workflow");
            assertThat(answer).contains("private-workflow-detail");
            assertThat(model.everythingSent.toString()).doesNotContain("private-workflow-detail", "doc-private", "request-private");
            verify(service).get(person.userId(), "request-private");
        }
    }

    @Test
    void workforceReportRechecksTheReviewerAndKeepsRowsLocal() {
        for (var person : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            // Someone outside the actor's people scope is a value Waypoint fills in, like the employee ID.
            Model model = new Model(call(WaviRecordTools.GET_WORKFORCE_REPORT, Map.of()), say("[[V1]] ([[V2]]) is in the report."));
            var world = world(person, model);
            var authentication = mock(com.waypoint.security.MyHrAuthenticatedUserService.class);
            var current = new com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                    person.userId(), "login", "user@example.invalid", person.role(), WaviEvaluationWorld.ORG,
                    com.waypoint.enums.AccountStatus.ACTIVE, false);
            when(authentication.require(eq(person.userId()), any(), eq(false))).thenReturn(current);
            var reports = mock(MyHrReportService.class);
            var row = new com.waypoint.dto.myhr.MyHrReportEmployeeRow("private-id", "private employee", "Analyst",
                    null, com.waypoint.enums.AccountStatus.ACTIVE, null, java.math.BigDecimal.TEN, null);
            when(reports.getWorkforceReport(current, 30)).thenReturn(
                    new com.waypoint.dto.myhr.MyHrWorkforceReportResponse("DIRECT_REPORTS", 30, 1, 1, 0, 0,
                            List.of(row), List.of()));
            org.springframework.test.util.ReflectionTestUtils.setField(world.service, "reportAuthenticatedUserService", authentication);
            org.springframework.test.util.ReflectionTestUtils.setField(world.service, "myHrReportService", reports);
            assertThat(ask(world, "Show my workforce report")).contains("private employee", "private-id");
            assertThat(model.everythingSent.toString()).doesNotContain("private employee", "private-id");
            verify(authentication).require(eq(person.userId()), any(), eq(false));
            verify(reports).getWorkforceReport(current, 30);
        }
    }

    @Test
    void workforceReportDoesNotReadAfterOrganizationChanges() {
        var person = WaviEvaluationWorld.HR;
        Model model = new Model(call(WaviRecordTools.GET_WORKFORCE_REPORT, Map.of()), say("Here is the report."));
        var world = world(person, model);
        var authentication = mock(com.waypoint.security.MyHrAuthenticatedUserService.class);
        var moved = new com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                person.userId(), "login", "user@example.invalid", person.role(), "another-organization",
                com.waypoint.enums.AccountStatus.ACTIVE, false);
        when(authentication.require(eq(person.userId()), any(), eq(false))).thenReturn(moved);
        var reports = mock(MyHrReportService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "reportAuthenticatedUserService", authentication);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "myHrReportService", reports);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ask(world, "Show my workforce report"))
                .isInstanceOf(com.waypoint.exception.UnauthorizedException.class);
        org.mockito.Mockito.verifyNoInteractions(reports);
    }

    @Test
    void timesheetReportUsesTheAuthorizedReportServiceAndKeepsRowsLocal() {
        var person = WaviEvaluationWorld.HR;
        Model model = new Model(call(WaviRecordTools.GET_TIMESHEET_REPORT,
                Map.of("period", "2026-10-01/2026-10-31")), say("[[V1]] is in the October report."));
        var world = world(person, model);
        var authentication = mock(com.waypoint.security.MyHrAuthenticatedUserService.class);
        var current = new com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                person.userId(), "login", "user@example.invalid", person.role(), WaviEvaluationWorld.ORG,
                com.waypoint.enums.AccountStatus.ACTIVE, false);
        when(authentication.require(eq(person.userId()), any(), eq(false))).thenReturn(current);
        var reports = mock(MyHrReportService.class);
        var row = mock(com.waypoint.dto.myhr.MyHrTimesheetReportRow.class);
        when(row.employeeName()).thenReturn("private report employee");
        var summary = new com.waypoint.dto.myhr.MyHrTimesheetReportSummary(1, 2, java.math.BigDecimal.TEN, 1, 1, 0, 0, 0);
        var response = new com.waypoint.dto.myhr.MyHrTimesheetReportResponse(List.of(row), 0, 1, 2, 2, summary,
                List.of(), List.of("ACCESSIBLE"), List.of());
        when(reports.getTimesheetReport(eq(current), eq("ACCESSIBLE"), eq(null), any(), any(), eq(null), eq(null),
                eq(null), eq("PERIOD_DESC"), eq(0), eq(25))).thenReturn(response);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "reportAuthenticatedUserService", authentication);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "myHrReportService", reports);
        assertThat(ask(world, "Show the timesheet report for October"))
                .contains("private report employee");
        assertThat(model.everythingSent.toString()).doesNotContain("private report employee");
        verify(reports).getTimesheetReport(current, "ACCESSIBLE", null, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), null, null, null, "PERIOD_DESC", 0, 25);
    }

    /**
     * December 8: raw withheld rows appended to an answer that never needed them. An answer written from results
     * Claude read, that does not place the withheld report, gets no report rows; the rows still never reach Claude.
     */
    @Test
    void rawReportRowsAreNotAppendedToAnAnswerWrittenFromOtherResults() {
        var person = WaviEvaluationWorld.HR;
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of()),
                call(WaviRecordTools.GET_TIMESHEET_REPORT, Map.of("period", "2026-10-01/2026-10-31")),
                say("Here is who you can see in Waypoint: 3 people."));
        var world = world(person, model);
        var authentication = mock(com.waypoint.security.MyHrAuthenticatedUserService.class);
        var current = new com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                person.userId(), "login", "user@example.invalid", person.role(), WaviEvaluationWorld.ORG,
                com.waypoint.enums.AccountStatus.ACTIVE, false);
        when(authentication.require(eq(person.userId()), any(), eq(false))).thenReturn(current);
        var reports = mock(MyHrReportService.class);
        var row = mock(com.waypoint.dto.myhr.MyHrTimesheetReportRow.class);
        when(row.employeeName()).thenReturn("private report employee");
        var summary = new com.waypoint.dto.myhr.MyHrTimesheetReportSummary(1, 2, java.math.BigDecimal.TEN, 1, 1, 0, 0, 0);
        var response = new com.waypoint.dto.myhr.MyHrTimesheetReportResponse(List.of(row), 0, 1, 2, 2, summary,
                List.of(), List.of("ACCESSIBLE"), List.of());
        when(reports.getTimesheetReport(eq(current), eq("ACCESSIBLE"), eq(null), any(), any(), eq(null), eq(null),
                eq(null), eq("PERIOD_DESC"), eq(0), eq(1))).thenReturn(response);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "reportAuthenticatedUserService", authentication);
        org.springframework.test.util.ReflectionTestUtils.setField(world.service, "myHrReportService", reports);
        String answer = ask(world, "who do i manage, and anything in the october report?");
        assertThat(answer).contains("Here is who you can see").doesNotContain("private report employee");
        assertThat(model.everythingSent.toString()).doesNotContain("private report employee");
    }

    @Test
    void noOneMatchingIsStatedAsSuchWithStatusNone() {
        Model model = new Model(call(WaviRecordTools.GET_PEOPLE, Map.of("status", "INACTIVE")), say("Done."));
        ask(world(WaviEvaluationWorld.HR, model), "who on my team is inactive?");
        assertThat(model.lastResult()).contains("status NONE", "No one you are permitted to see matches these filters.");
    }

    /** The reference of the latest result ("R1"). */
    private static String reference(String result) {
        Matcher matcher = Pattern.compile("Result (R\\d+) - status").matcher(result);
        return matcher.find() ? matcher.group(1) : "R?";
    }

    /** The handle on the user's own row. */
    private static String ownHandle(String result) {
        Matcher matcher = Pattern.compile("- \\[(P\\d+)\\] \\(you\\)").matcher(result);
        return matcher.find() ? matcher.group(1) : "P?";
    }
}
