package com.waypoint.service;

import com.waypoint.dto.myhr.EmployeeDetailResponse;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.dto.myhr.MyHrOwnProfileResponse;
import com.waypoint.dto.myhr.ReportingManagerRef;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.entity.Notification;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.NotificationType;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The remaining findings of the independent review (D1-D7), checked against the real tools and the real agent loop.
 * Expected results come from the fixtures given to the services here, never from a Wavy answer. The scripted-model
 * tests prove the server side (what is read, what is sent, what is accepted or rejected), not live Sonnet behaviour.
 */
class WaviFinalGapsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final String RAVI_PHONE = "555-0142-889";
    private static final String RAVI_STREET = "12 Lake Shore Road";

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person who) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        return new WaviEvaluationWorld(who, options);
    }

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static String run(WaviTool tool, VerifiedMyHrActor actor, Map<String, Object> arguments, WaviTool.Context context) {
        var validation = tool.schema().validate(arguments, TODAY);
        assertThat(validation.problem()).as("arguments accepted").isNull();
        return WaviDataMinimizer.named(tool.execute(actor, validation.arguments(), context).text());
    }

    /** The text the model may see: every private value (filled in locally) removed. */
    private static String outbound(String text) {
        return text.replaceAll(WaviDataMinimizer.PRIVATE_OPEN + "[^" + WaviDataMinimizer.PRIVATE_CLOSE + "]*"
                + WaviDataMinimizer.PRIVATE_CLOSE, "[private]");
    }

    private static EmployeeSummaryResponse summary(String userId, String employeeId, String name, String manager) {
        return new EmployeeSummaryResponse(userId, employeeId, name, "EMPLOYEE", null, null, "QA Engineer", null, null,
                manager, null);
    }

    private static EmployeeDetailResponse raviDetail() {
        var ravi = WaviEvaluationWorld.COLLEAGUE;
        return new EmployeeDetailResponse(ravi.userId(), ravi.employeeId(), ravi.name(), "Ravi", "Teja", "EMPLOYEE",
                null, null, RAVI_PHONE, ravi.jobTitle(), null, LocalDate.of(2025, 3, 3), RAVI_STREET, "Austin", "TX",
                "78701", AccountStatus.ACTIVE, LocalDateTime.of(2025, 2, 20, 9, 30), null, List.of(), List.of(),
                null);
    }

    // --- D1: a named, authorized person's full profile -------------------------------------------------------------

    private static WaviRecordTools.Sources hrPeople(WaviEvaluationWorld world, List<EmployeeSummaryResponse> listed) {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.people(world.actor)).thenReturn(listed);
        when(sources.employeeDetail(world.actor, WaviEvaluationWorld.COLLEAGUE.userId())).thenReturn(raviDetail());
        return sources;
    }

    /** "Show me Alex Morgan's full profile" with no person argument: full, lowercase, first name and misspelled. */
    @Test
    void aNamedAuthorizedPersonGetsTheEmployeesPageDetailWithoutAPersonArgument() {
        var world = world(WaviEvaluationWorld.HR);
        var listed = List.of(summary(WaviEvaluationWorld.EMPLOYEE.userId(), "WPT-1001", "Asha Rao", "Hari Kumar"),
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Hari Kumar"));
        for (String question : List.of("Show me Ravi Teja's full profile", "show me ravi teja's full profile",
                "What is Ravi's phone number and address?", "full profile for Ravi Teha please")) {
            var sources = hrPeople(world, listed);
            String text = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                    new WaviTool.Context(TODAY, question));
            verify(sources).employeeDetail(world.actor, WaviEvaluationWorld.COLLEAGUE.userId());
            assertThat(text).as(question).contains("possible name match", "their direct reports: 0",
                    "account created 2025-02-20", "phone", "address");
            // Phone and address are values Waypoint fills in: never in what the model reads.
            assertThat(outbound(text)).as(question).doesNotContain(RAVI_PHONE, RAVI_STREET);
            assertThat(text).as("the raw values exist locally").contains(RAVI_PHONE);
        }
    }

    /**
     * Ordinary words are not names (manual testing, 24 Dec 2026: "employees" was taken for "Employee Test" and that
     * person's detail record was read): lowercase "grace" or "test" stays a word, a name written as one is a name, and a
     * word only one slip from a name is marked as a possible match without reading anything more about the person.
     */
    @Test
    void ordinaryWordsAreNotNamesAndAPossibleMatchReadsNoDetailRecord() {
        var world = world(WaviEvaluationWorld.HR);
        var listed = List.of(summary(WaviEvaluationWorld.EMPLOYEE.userId(), "WPT-1001", "Employee Test", "Hari Kumar"),
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Grace Liu", "Hari Kumar"));
        for (String question : List.of("Which employees joined within the last three months?",
                "Is there a grace period for late timesheets?", "Who will review this test?")) {
            var sources = hrPeople(world, listed);
            String text = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                    new WaviTool.Context(TODAY, question));
            verify(sources, never()).employeeDetail(any(), anyString());
            assertThat(text).as(question).doesNotContain("possible name match");
        }
        var named = hrPeople(world, listed);
        assertThat(run(tool(named, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "What is Grace's phone number?"))).contains("Grace Liu | possible name match");
        verify(named).employeeDetail(world.actor, WaviEvaluationWorld.COLLEAGUE.userId());

        var slip = hrPeople(world, List.of(summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Hari Kumar")));
        assertThat(run(tool(slip, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "phone number for tejaa?"))).contains("Ravi Teja | possible name match")
                .doesNotContain("account created");
        verify(slip, never()).employeeDetail(any(), anyString());
    }

    /**
     * The reporting manager reads as My Profile shows them, "Name (Role)" (manual testing, 24 Dec 2026: an Employee whose
     * manager is an HR user was told their timesheet is "reviewed by your reporting manager, not HR", and another was told
     * they can see their manager's records). The Employee sees the name and role only, and the result says so.
     */
    @Test
    void anEmployeesReportingManagerReadsAsMyProfileShowsThemByNameAndRoleOnly() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        MyHrOwnProfileResponse own = mock(MyHrOwnProfileResponse.class);
        when(own.designation()).thenReturn("Senior Data Analyst");
        when(own.reportingManager()).thenReturn(new ReportingManagerRef("hr-5", "WRAGT001", "TEST HR", "HR", null, null));
        when(sources.ownProfile(world.actor)).thenReturn(own);
        String text = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "Who reviews my timesheets?"));
        assertThat(text).contains("reporting manager TEST HR (HR)",
                "- TEST HR (HR) | your reporting manager (an Employee sees only the name and role, not their records)");

        when(own.reportingManager()).thenReturn(new ReportingManagerRef("hr-5", "WRAGT001", "TEST HR", null, null, null));
        assertThat(run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "Who reviews my timesheets?"))).contains("- TEST HR | your reporting manager")
                .doesNotContain("TEST HR (");
    }

    /** Two people match "Ravi": nothing is attributed to either, and no detail record is read. */
    @Test
    void anAmbiguousFirstNameReadsNoDetailRecord() {
        var world = world(WaviEvaluationWorld.HR);
        var sources = hrPeople(world, List.of(
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Hari Kumar"),
                summary("emp-a7", "WPT-1007", "Ravi Menon", "Hari Kumar")));
        String text = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "Show me Ravi's full profile"));
        verify(sources, never()).employeeDetail(any(), anyString());
        assertThat(text).contains("Ravi Teja | possible name match", "Ravi Menon | possible name match")
                .doesNotContain("account created");
    }

    /** A follow-up pronoun ("his address") resolved by Sonnet to the earlier person handle reads the same detail. */
    @Test
    void aFollowUpAboutTheSamePersonReadsTheirDetailThroughTheHandle() {
        var world = world(WaviEvaluationWorld.HR);
        var sources = hrPeople(world, List.of(
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Hari Kumar")));
        String text = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(), new WaviTool.Context(TODAY,
                "and his address?", new WaviPersonHandles.Person(WaviEvaluationWorld.COLLEAGUE.userId(), "Ravi Teja")));
        verify(sources).employeeDetail(world.actor, WaviEvaluationWorld.COLLEAGUE.userId());
        assertThat(text).contains("account created 2025-02-20");
        assertThat(outbound(text)).doesNotContain(RAVI_STREET);
    }

    /** Out of scope (not on the user's Employees list), an Employee, and a delegated directory entry: no detail. */
    @Test
    void noDetailBeyondTheUsersPermissions() {
        var hr = world(WaviEvaluationWorld.HR);
        var hrSources = hrPeople(hr, List.of(
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Hari Kumar")));
        String outsider = run(tool(hrSources, WaviRecordTools.GET_PEOPLE), hr.actor, Map.of(),
                new WaviTool.Context(TODAY, "Show me Anil Shah's full profile"));
        verify(hrSources, never()).employeeDetail(any(), anyString());
        assertThat(outsider).doesNotContain("account created");

        var employee = world(WaviEvaluationWorld.EMPLOYEE);
        WaviRecordTools.Sources delegated = mock(WaviRecordTools.Sources.class);
        when(delegated.delegatedDirectory(employee.actor)).thenReturn(List.of(new WavyAccessReader.DelegatedDirectoryRecord(
                WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "QA Engineer", "ravi@eval.example")));
        when(delegated.employeeDetail(any(), anyString())).thenReturn(raviDetail());
        String directory = run(tool(delegated, WaviRecordTools.GET_PEOPLE), employee.actor, Map.of(),
                new WaviTool.Context(TODAY, "Show me Ravi Teja's full profile"));
        verify(delegated, never()).employeeDetail(any(), anyString());
        assertThat(directory).contains("Ravi Teja").doesNotContain(RAVI_PHONE, RAVI_STREET, "account created");
    }

    // --- D2 / D3: the population, period and status a figure covers --------------------------------------------------

    @Test
    void aTimesheetResultStatesThePopulationPeriodAndStatusItCovers() {
        var world = world(WaviEvaluationWorld.ADMIN);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        List<TimesheetResponse> sheets = List.of(
                WaviEvaluationWorld.timesheet(WaviEvaluationWorld.EMPLOYEE, null, WaviEvaluationWorld.TIMESHEETS.getFirst()),
                WaviEvaluationWorld.timesheet(WaviEvaluationWorld.COLLEAGUE, null, WaviEvaluationWorld.TIMESHEETS.getLast()));
        when(sources.timesheets(world.actor)).thenReturn(sheets);
        // Expected independently from the fixture: people with an APPROVED timesheet.
        long approvedPeople = sheets.stream().filter(s -> s.status() == TimesheetStatus.APPROVED)
                .map(TimesheetResponse::employeeUserId).distinct().count();
        String text = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), world.actor, Map.of("status", "APPROVED"),
                new WaviTool.Context(TODAY, "Compare approved hours this month with last month"));
        assertThat(text).contains("Population searched: the whole organization", "status: APPROVED",
                "People with matching records: " + approvedPeople, "all periods");

        String team = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), world.actor, Map.of("reportsTo", "ME"),
                new WaviTool.Context(TODAY, "my team's timesheets"));
        // This Company Admin manages no one directly (managerUserIds is empty): the team population is empty.
        assertThat(team).contains("Population searched: your current direct reports only (0 people)", "match: 0");

        String one = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "Ravi's timesheets",
                        new WaviPersonHandles.Person(WaviEvaluationWorld.COLLEAGUE.userId(), "Ravi Teja")));
        assertThat(one).contains("Population searched: one person");
    }

    /** reportsTo ME keeps exactly the people whose current reporting manager is the user (managerUserIds). */
    @Test
    void myTeamIsTheUsersCurrentDirectReports() {
        var world = world(WaviEvaluationWorld.HR);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.people(world.actor)).thenReturn(List.of(
                summary(WaviEvaluationWorld.EMPLOYEE.userId(), "WPT-1001", "Asha Rao", "Hari Kumar"),
                summary(WaviEvaluationWorld.COLLEAGUE.userId(), "WPT-1002", "Ravi Teja", "Someone Else")));
        when(sources.managerUserIds(world.actor)).thenReturn(Map.of(
                WaviEvaluationWorld.EMPLOYEE.userId(), WaviEvaluationWorld.HR.userId(),
                WaviEvaluationWorld.COLLEAGUE.userId(), "hr-other"));
        String team = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of("reportsTo", "ME"),
                new WaviTool.Context(TODAY, "who is on my team?"));
        assertThat(team).contains("match: 1", "Asha Rao").doesNotContain("Ravi Teja");
        String everyone = run(tool(sources, WaviRecordTools.GET_PEOPLE), world.actor, Map.of(),
                new WaviTool.Context(TODAY, "who can I see?"));
        assertThat(everyone).contains("Asha Rao", "Ravi Teja");
    }

    /** The answering and reviewing instructions both require the requested population, period, status and definition. */
    @Test
    void relevanceIsPartOfSupport() {
        String review = WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.replaceAll("\\s+", " ");
        assertThat(review).contains("different population (one person, a team, the organization), period, status or "
                + "report definition", "Population searched", "leaves out part of what the question asks for without "
                + "saying so is UNSUPPORTED", "EARLIER result");
    }

    // --- D5: notification search without sending notification text ----------------------------------------------------

    private static Notification notification(String title, NotificationType type, boolean read, LocalDateTime at) {
        return Notification.builder().id(title).title(title).message(title + " (details)").notificationType(type)
                .relatedEntityType("TIMESHEET").isRead(read).createdAt(at).build();
    }

    @Test
    void notificationsAreSearchedLocallyByPersonCategoryReadStateAndPeriod() {
        var world = world(WaviEvaluationWorld.HR);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.notifications(world.actor)).thenReturn(List.of(
                notification("Ravi Teja submitted a timesheet", NotificationType.TIMESHEET_SUBMITTED, false,
                        LocalDateTime.of(2026, 12, 10, 9, 0)),
                notification("Asha Rao requested a document", NotificationType.DOCUMENT_REQUEST_CREATED, false,
                        LocalDateTime.of(2026, 12, 11, 9, 0)),
                notification("Your timesheet was approved", NotificationType.TIMESHEET_APPROVED, true,
                        LocalDateTime.of(2026, 11, 2, 9, 0))));
        when(sources.unreadNotificationCount(world.actor)).thenReturn(2L);
        WaviTool notifications = tool(sources, WaviRecordTools.GET_NOTIFICATIONS);
        var ravi = new WaviPersonHandles.Person(WaviEvaluationWorld.COLLEAGUE.userId(), "Ravi Teja");

        String aboutRavi = run(notifications, world.actor, Map.of("category", "TIMESHEET"),
                new WaviTool.Context(TODAY, "What notifications mention this?", ravi));
        assertThat(aboutRavi).contains("matching the search (the person's name appears in the title or message): 1",
                "type TIMESHEET_SUBMITTED");
        assertThat(outbound(aboutRavi)).doesNotContain("Ravi Teja submitted", "Asha Rao", "Your timesheet was approved");

        assertThat(run(notifications, world.actor, Map.of("category", "DOCUMENT"), new WaviTool.Context(TODAY, "q")))
                .contains("matching the search: 1", "DOCUMENT_REQUEST_CREATED").doesNotContain("TIMESHEET_SUBMITTED");
        assertThat(run(notifications, world.actor, Map.of("read", "UNREAD"), new WaviTool.Context(TODAY, "q")))
                .contains("matching the search: 2").doesNotContain("TIMESHEET_APPROVED");
        assertThat(run(notifications, world.actor, Map.of("period", "2026-11-01/2026-11-30"), new WaviTool.Context(TODAY, "q")))
                .contains("matching the search: 1", "TIMESHEET_APPROVED");
        // A person no notification names: an empty search, not a list of everything.
        assertThat(run(notifications, world.actor, Map.of(), new WaviTool.Context(TODAY, "q",
                new WaviPersonHandles.Person("emp-a7", "Meera Iyer")))).contains("matching the search (the person's name "
                + "appears in the title or message): 0").doesNotContain("TIMESHEET_SUBMITTED");
        // Only the signed-in user's own notifications are ever read.
        verify(sources, never()).notifications(org.mockito.ArgumentMatchers.argThat(actor -> actor != world.actor));
        assertThat(WaviRecordTools.PERSON_FILTERED).contains(WaviRecordTools.GET_NOTIFICATIONS);
    }

    // --- D6: the delegated access scopes, from OrganizationAccessService's rules -------------------------------------

    @Test
    void theDelegatedAccessGuideDefinesEveryScope() {
        for (UserRole role : List.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE)) {
            String guide = WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.DELEGATED_ACCESS, role);
            assertThat(guide).as(role.name()).contains("Assigned employees means the people whose current primary "
                            + "reporting manager is that account", "Selected employees means only the specific",
                    "Entire organization means every HR and Employee account", "Each permission has its own scope",
                    "needs both View released employee documents and Use document download action",
                    "viewing never allows approving", "no one can approve their own timesheet");
        }
    }

    // --- Document queues: approval vs preparation vs revision vs sending ---------------------------------------------

    @Test
    void eachOpenDocumentStepStatesItsActionType() throws Exception {
        var method = WaviRecordTools.class.getDeclaredMethod("documentNextStep", VerifiedMyHrActor.class, Map.class,
                com.waypoint.dto.myhr.DocumentRequestResponse.class, com.waypoint.dto.myhr.OfferLetterApprovalResponse.class);
        method.setAccessible(true);
        var admin = world(WaviEvaluationWorld.ADMIN).actor;
        // An I-983 to the manager: PENDING is preparation, SUBMITTED a review decision, RETURNED a correction
        // (DocumentRequestWorkflow.step), each stated per row so a decision is never listed as preparation.
        for (var entry : Map.of(com.waypoint.enums.DocumentRequestStatus.PENDING, "preparation (provide or prepare",
                com.waypoint.enums.DocumentRequestStatus.SUBMITTED, "approval decision on submitted work",
                com.waypoint.enums.DocumentRequestStatus.RETURNED_FOR_CORRECTION, "revision of returned work").entrySet()) {
            var request = mock(com.waypoint.dto.myhr.DocumentRequestResponse.class);
            when(request.requestDirection()).thenReturn(DocumentRequestReminderRules.TO_MANAGER);
            when(request.documentType()).thenReturn(com.waypoint.enums.RequestedDocumentType.I983);
            when(request.status()).thenReturn(entry.getKey());
            String line = String.valueOf(method.invoke(null, admin, Map.of(), request, null));
            assertThat(line).as(entry.getKey().name()).contains("action type " + entry.getValue());
        }
    }

    // --- D7: complete summaries from earlier verified answers, under current access ---------------------------------

    /** Answers turn 1 from a tool; answers turn 2 (a recap) citing the EARLIER reference with the given text. */
    private static final class Recapper implements ClaudeChatClient.ToolConversation {
        final List<String> everything = new ArrayList<>();
        private final String recap;

        Recapper(String recap) {
            this.recap = recap;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            everything.add(system + "\n" + messages);
            String all = messages.toString();
            java.util.regex.Matcher earlier = java.util.regex.Pattern.compile("Reference (R\\d+) - status EARLIER").matcher(all);
            if (earlier.find()) {
                String text = "Basis: " + earlier.group(1) + "\n" + recap;
                return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            if (!all.contains("tool_result")) {
                Map<String, Object> input = Map.of("queue", "TIMESHEETS", "detail", "LIST");
                return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("t1", WaviTools.GET_REVIEW_QUEUE, input)),
                        List.of(Map.of("type", "tool_use", "id", "t1", "name", WaviTools.GET_REVIEW_QUEUE, "input", input)),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            String answer = "[P1] and [P2] have timesheets waiting for your review.";
            return new ClaudeChatClient.ToolTurn(answer, List.of(), List.of(Map.of("type", "text", "text", answer)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    private static List<MyHrChatHistoryMessage> converse(Recapper model, List<String> questions) {
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        var world = world(WaviEvaluationWorld.HR);
        world.service.useAgentLoop(loop);
        List<MyHrChatHistoryMessage> history = new ArrayList<>();
        for (String question : questions) history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, question));
        return history;
    }

    @Test
    void aRecapOfEarlierVerifiedAnswersIsAcceptedAndShowsTheRealNames() {
        Recapper model = new Recapper("So far: [P1] and [P2] have timesheets waiting for your review.");
        List<MyHrChatHistoryMessage> history = converse(model, List.of("who is waiting for my review?",
                "Summarize everything you just told me about them."));
        assertThat(model.everything).anyMatch(sent -> sent.contains("status EARLIER"));
        assertThat(history.getLast().content()).startsWith("So far:").contains("Asha Rao", "Ravi Teja", "waiting for your review");
        // Names travel as handles only.
        for (String sent : model.everything) assertThat(sent).doesNotContain("Asha", "Ravi");
    }

    @Test
    void aRecapThatAddsAFactTheEarlierAnswerNeverStatedIsRejected() {
        Recapper model = new Recapper("So far: [P1] and [P2] have 7 timesheets waiting for your review.");
        List<MyHrChatHistoryMessage> history = converse(model, List.of("who is waiting for my review?",
                "Summarize everything you just told me about them."));
        assertThat(model.everything).anyMatch(sent -> sent.contains("status EARLIER"));
        assertThat(history.getLast().content()).doesNotContain("7 timesheets").doesNotContain("So far:");
    }

    // --- Compensation: local rankings and statistics, never a raw rate to the model ----------------------------------

    private static WaviRecordTools.Sources pay(WaviEvaluationWorld world) {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.recordedCompensation(world.actor)).thenReturn(List.of(
                new WavyRecordReader.RecordedCompensation("u1", "WPT-1001", "Asha Rao", new BigDecimal("41.25")),
                new WavyRecordReader.RecordedCompensation("u2", "WPT-1002", "Ravi Teja", new BigDecimal("55.75")),
                new WavyRecordReader.RecordedCompensation("u3", "WPT-1003", "Meera Iyer", new BigDecimal("55.75")),
                new WavyRecordReader.RecordedCompensation("u4", "WPT-1004", "Priya Nair", new BigDecimal("33.10")),
                new WavyRecordReader.RecordedCompensation("u5", "WPT-1005", "Former Report", null)));
        return sources;
    }

    @Test
    void compensationRankingsAndStatisticsAreComputedLocally() {
        var world = world(WaviEvaluationWorld.ADMIN);
        String highest = run(tool(pay(world), WaviRecordTools.GET_COMPENSATION), world.actor, Map.of("order", "HIGHEST"),
                new WaviTool.Context(TODAY, "who has the highest rate?"));
        // Expected from the fixture: rates 33.10, 41.25, 55.75, 55.75 -> average 46.46, median 48.50.
        assertThat(highest).contains("5 profiles, 4 with a recorded hourly rate",
                "average recorded hourly rate " + WaviDataMinimizer.PRIVATE_OPEN + "46.46",
                "highest " + WaviDataMinimizer.PRIVATE_OPEN + "55.75", "lowest " + WaviDataMinimizer.PRIVATE_OPEN + "33.1",
                "median " + WaviDataMinimizer.PRIVATE_OPEN + "48.5", "profiles above the average 2, at it 0, below it 2");
        List<String> ranked = highest.lines().filter(line -> line.startsWith("- ")).toList();
        assertThat(ranked.get(0)).contains("rank 1").contains("above the average");
        assertThat(ranked.get(1)).contains("rank 1");  // a tie shares the rank
        assertThat(ranked.get(2)).contains("rank 3", "Asha Rao", "below the average");
        assertThat(ranked.get(3)).contains("rank 4", "Priya Nair");
        assertThat(ranked.get(4)).contains("unranked", "Former Report", "hourly rate not recorded");
        String lowest = run(tool(pay(world), WaviRecordTools.GET_COMPENSATION), world.actor, Map.of("order", "LOWEST"),
                new WaviTool.Context(TODAY, "lowest rate?"));
        assertThat(lowest.lines().filter(line -> line.startsWith("- ")).findFirst().orElseThrow()).contains("rank 1", "Priya Nair");
        // No rate, and nothing computed from rates, outside a locally filled value.
        for (String text : List.of(highest, lowest)) {
            assertThat(outbound(text)).doesNotContain("41.25", "55.75", "33.1", "46.46", "48.5")
                    .contains("No payroll payments or estimated earnings are recorded");
        }
    }

    @Test
    void compensationIsReadOnlyForACompanyAdmin() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE)) {
            var world = world(person);
            WaviTool compensation = tool(pay(world), WaviRecordTools.GET_COMPENSATION);
            assertThat(compensation.allowedRoles()).as(person.name()).doesNotContain(person.role());
        }
        assertThat(tool(pay(world(WaviEvaluationWorld.ADMIN)), WaviRecordTools.GET_COMPENSATION).allowedRoles())
                .containsExactly(UserRole.COMPANY_ADMIN);
    }

    @SuppressWarnings("unused")
    private static final Set<String> UNUSED = Set.of();
}
