package com.waypoint.service;

import com.waypoint.config.PayrollReadinessProperties;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.entity.Timesheet;
import com.waypoint.entity.TimesheetEntry;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.PayrollReadinessReminderRepository;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.repository.TimesheetRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.waypoint.service.OrganizationAccessService.Permission.DIRECTORY_VIEW;
import static com.waypoint.service.OrganizationAccessService.Permission.PAYROLL_READINESS_SEND_REMINDERS;
import static com.waypoint.service.OrganizationAccessService.Permission.PAYROLL_READINESS_VIEW;
import static com.waypoint.service.OrganizationAccessService.Permission.TIMESHEET_REVIEW;
import static com.waypoint.service.OrganizationAccessService.Permission.TIMESHEET_VIEW;
import static com.waypoint.service.OrganizationAccessService.Scope.ORGANIZATION;
import static com.waypoint.service.OrganizationAccessService.Scope.SELECTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real-contract offline verification (zero paid API calls).
 *
 * <p>Every assertion below runs the production code paths rather than mocked return values: the timesheet tools
 * compute through {@link TimesheetEffectiveHours}, timesheet coverage runs the real
 * {@link PayrollReadinessService#rangeCoverage}, and the authorization lifecycle runs the real
 * {@link OrganizationAccessService} plus the live agent loop's tool offering and conversation replay.
 */
class WaviTimesheetAndDynamicAuthContractTest {

    private static final String ORG = "org-1";
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 10);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-11-10T15:00:00Z"), java.time.ZoneOffset.UTC);

    private static final ExternalRecordProcessingAuthorization APPROVED = new ExternalRecordProcessingAuthorization() {
        @Override public boolean permits(String organization, UserRole role) { return true; }
        @Override public boolean permitsPersonNames(String organization, UserRole role) { return false; }
    };

    /** A scripted model that records the system prompt, messages and tool names offered on every turn. */
    private static final class RecordingModel implements ClaudeChatClient.ToolConversation {
        final List<String> systems = new ArrayList<>();
        final List<List<Map<String, Object>>> sentMessages = new ArrayList<>();
        final List<List<String>> offeredTools = new ArrayList<>();
        private final Function<Integer, ClaudeChatClient.ToolTurn> script;
        private final AtomicInteger calls = new AtomicInteger();

        RecordingModel(Function<Integer, ClaudeChatClient.ToolTurn> script) {
            this.script = script;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return say("CONVERSATION");
            }
            systems.add(system);
            sentMessages.add(List.copyOf(messages));
            offeredTools.add(tools.stream().map(ClaudeChatClient.ToolDefinition::name).toList());
            return script.apply(calls.incrementAndGet());
        }
    }

    private static ClaudeChatClient.ToolTurn use(String tool, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null,
                List.of(new ClaudeChatClient.ToolCall("toolu_" + tool, tool, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + tool, "name", tool, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "contract-script");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "contract-script");
    }

    /** Runs a record tool with validated arguments, exactly as the tool layer does. */
    private static String run(WaviTool tool, VerifiedMyHrActor actor, Map<String, Object> raw, WaviTool.Context context) {
        WaviToolArguments.Validation validation = tool.schema().validate(raw, context.today());
        assertThat(validation.problem()).as("arguments %s", raw).isNull();
        return WaviDataMinimizer.named(tool.execute(actor, validation.arguments(), context).text());
    }

    // -------------------------------------------------------------------------
    // 1. TIMESHEET WORKFLOW — THE AUTHORITATIVE BUSINESS RULES
    // -------------------------------------------------------------------------

    @Test
    void hoursOverviewMatchesTimesheetEffectiveHoursAcrossOverlapsCorrectionsRejectedFallbackAndCrossMonthSlicing() {
        // Cross-month sheet: Oct 26-30 = 40 h in October, November 1 = 0 h.
        TimesheetResponse crossMonth = sheet("ts-oct", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 10, 26), LocalDate.of(2026, 11, 1), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 10, 31, 17, 0), null, true, List.of(
                        day(LocalDate.of(2026, 10, 26), 8), day(LocalDate.of(2026, 10, 27), 8),
                        day(LocalDate.of(2026, 10, 28), 8), day(LocalDate.of(2026, 10, 29), 8),
                        day(LocalDate.of(2026, 10, 30), 8)));
        // Approved Nov 2-3, 8 h each.
        TimesheetResponse novApproved = sheet("ts-nov-1", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 6, 17, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 2), 8), day(LocalDate.of(2026, 11, 3), 8)));
        // Later correction: Nov 2 becomes 10 h SUBMITTED, plus Nov 4 = 8 h SUBMITTED.
        TimesheetResponse novCorrection = sheet("ts-nov-2", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 4), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 7, 10, 0), "Client release overtime", false, List.of(
                        day(LocalDate.of(2026, 11, 2), 10), day(LocalDate.of(2026, 11, 4), 8)));
        // A still later REJECTED submission of 12 h on Nov 3 must revert to the earlier APPROVED 8 h.
        TimesheetResponse novRejected = sheet("ts-nov-3", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 3), LocalDate.of(2026, 11, 3), TimesheetStatus.REJECTED,
                LocalDateTime.of(2026, 11, 8, 9, 0), null, false, List.of(day(LocalDate.of(2026, 11, 3), 12)));
        // A DRAFT of 40 h must be excluded entirely.
        TimesheetResponse novDraft = sheet("ts-nov-draft", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 5), LocalDate.of(2026, 11, 6), TimesheetStatus.DRAFT,
                LocalDateTime.of(2026, 11, 8, 9, 0), null, false, List.of(
                        day(LocalDate.of(2026, 11, 5), 20), day(LocalDate.of(2026, 11, 6), 20)));
        // A second employee with more November hours, so the ranking is observable.
        TimesheetResponse blake = sheet("ts-blake", "emp-b", "Blake Patel", "WRAGT-002",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 5), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 6, 17, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 2), 8), day(LocalDate.of(2026, 11, 3), 8),
                        day(LocalDate.of(2026, 11, 4), 8), day(LocalDate.of(2026, 11, 5), 8)));

        List<TimesheetResponse> averySheets = List.of(crossMonth, novApproved, novCorrection, novRejected, novDraft);
        // The expectations come from the same calculator the Timesheets page uses, not from hand-written numbers.
        assertThat(TimesheetEffectiveHours.computeViewHours(averySheets,
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)).total()).isEqualByComparingTo("40");
        assertThat(TimesheetEffectiveHours.computeViewHours(averySheets,
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30)).total()).isEqualByComparingTo("26");

        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheets(admin)).thenReturn(List.of(crossMonth, novApproved, novCorrection, novRejected, novDraft, blake));
        when(sources.people(admin)).thenReturn(List.of(person("emp-a"), person("emp-b")));
        WaviTool tool = tool(sources, WaviRecordTools.GET_TIMESHEETS);
        WaviTool.Context context = new WaviTool.Context(TODAY);

        String november = run(tool, admin, Map.of("period", "2026-11-01/2026-11-30", "detail", "DAILY"), context);
        // Ranked by effective Hours Overview descending: Blake 32 h before Avery 26 h.
        assertThat(november.indexOf("Blake Patel: 32 h")).isBetween(0, november.indexOf("Avery Cole: 26 h"));
        assertThat(november)
                .contains("Mon 2026-11-02: 10 h (SUBMITTED) [consolidated from 2 submissions]")
                .contains("Tue 2026-11-03: 8 h (APPROVED) [reverted to prior APPROVED after rejection]")
                .contains("Wed 2026-11-04: 8 h (SUBMITTED)")
                .contains("no supporting document attached (required before approval)");

        String byMonth = run(tool, admin, Map.of("period", "2026-10-01/2026-11-30", "groupBy", "MONTH"), context);
        assertThat(byMonth)
                .contains("2026-10: 40 h")
                .contains("2026-11: 58 h");

        String byPerson = run(tool, admin, Map.of("period", "2026-11-01/2026-11-30", "groupBy", "PERSON"), context);
        assertThat(byPerson.indexOf("Blake Patel: 32 h")).isBetween(0, byPerson.indexOf("Avery Cole: 26 h"));

        String byStatus = run(tool, admin, Map.of("period", "2026-11-01/2026-11-30", "groupBy", "STATUS"), context);
        assertThat(byStatus)
                // The cross-month sheet starts in October: the Timesheets page lists it there, not in November.
                .contains("APPROVED: 2 timesheets, effective Hours Overview 40 h")
                .contains("SUBMITTED: 1 timesheet, effective Hours Overview 18 h")
                .contains("REJECTED: 1 timesheet, effective Hours Overview 0 h (not counted in Hours Overview)")
                .contains("DRAFT: 1 timesheet, effective Hours Overview 0 h (not counted in Hours Overview)");
    }

    @Test
    void oneIncompleteLegacyRecordDoesNotEraseHoursOverviewForEveryoneElse() {
        TimesheetResponse complete = sheet("ts-good", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 5, 17, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 2), 8), day(LocalDate.of(2026, 11, 3), 8)));
        // A legacy approved record: 40 h recorded, but no daily entries at all.
        TimesheetResponse legacy = sheet("ts-legacy", "emp-z", "Zoe Legacy", "WRAGT-009",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 5, 17, 0), null, true, List.of());

        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheets(admin)).thenReturn(List.of(complete, legacy));
        when(sources.people(admin)).thenReturn(List.of(person("emp-a"), person("emp-z")));

        String summary = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), admin,
                Map.of("period", "2026-11-01/2026-11-30"), new WaviTool.Context(TODAY));
        assertThat(summary)
                .contains("Avery Cole: 16 h")
                .contains("Zoe Legacy")
                .contains("daily entries were missing");
    }

    @Test
    void reviewAuthorityFollowsTheActiveReportingAssignmentNotTheStaleManagerOnTheTimesheet() {
        // The sheet still names hr-a as its manager, but emp-e was reassigned away from hr-a.
        TimesheetResponse reassigned = sheet("ts-reassigned", "emp-e", "Elena Reassigned", "WRAGT-004",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 6, 16, 0), null, true, List.of(day(LocalDate.of(2026, 11, 2), 8)));

        VerifiedMyHrActor hrA = TestActors.hr("hr-a", ORG);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheets(hrA)).thenReturn(List.of());
        when(sources.delegatedTimesheets(hrA))
                .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(reassigned, false)));
        // emp-e is no longer one of hr-a's active direct reports, and the delegation is view-only.
        when(sources.people(hrA)).thenReturn(List.of());

        WaviTool tool = tool(sources, WaviRecordTools.GET_TIMESHEETS);
        WaviTool.Context context = new WaviTool.Context(TODAY);

        String waitingOnMe = run(tool, hrA, Map.of("waitingOn", "ME"), context);
        assertThat(waitingOnMe).contains("No timesheet you are permitted to see matches these filters.");

        String visible = run(tool, hrA, Map.of(), context);
        assertThat(visible)
                .contains("access: delegated view only")
                .contains("you may approve or reject 0");
    }

    @Test
    void timesheetCoverageFollowsProductionPayrollReadinessPermissionsForEveryRole() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        MyHrAuthenticatedUserService authentication = mock(MyHrAuthenticatedUserService.class);
        EmployeeProfileRepository profiles = mock(EmployeeProfileRepository.class);
        UserRepository users = mock(UserRepository.class);
        ReportingAssignmentRepository assignments = mock(ReportingAssignmentRepository.class);
        TimesheetRepository timesheets = mock(TimesheetRepository.class);
        // Production's own access rules (capabilities, hasPermission, scope) over one stored policy per user.
        OrganizationAccessService access = new OrganizationAccessService(
                mongo, authentication, assignments, mock(AuditService.class));
        WavyAccessReader accessReader = new WavyAccessReader(mongo, authentication, assignments, access);
        PayrollReadinessService payroll = new PayrollReadinessService(
                authentication, profiles, users, assignments, timesheets,
                mock(PayrollReadinessReminderRepository.class), mock(InAppNotificationService.class),
                mock(AuditService.class), new PayrollReadinessPeriodResolver(new PayrollReadinessProperties()),
                new PayrollReadinessProperties(), access);

        Set<UserRole> myHr = Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);
        when(authentication.require("admin-1", myHr, false)).thenReturn(actor("admin-1", UserRole.COMPANY_ADMIN));
        when(authentication.require("hr-1", myHr, false)).thenReturn(actor("hr-1", UserRole.HR));
        when(authentication.require("emp-a", myHr, false)).thenReturn(actor("emp-a", UserRole.EMPLOYEE));

        EmployeeProfile jordan = profile("hr-1", "WRAGT-010", "Jordan Reid");
        EmployeeProfile avery = profile("emp-a", "WRAGT-001", "Avery Cole");
        EmployeeProfile blake = profile("emp-b", "WRAGT-002", "Blake Patel");
        EmployeeProfile casey = profile("emp-c", "WRAGT-003", "Casey Lin");
        List<EmployeeProfile> everyone = List.of(jordan, avery, blake, casey);
        List<User> accounts = List.of(activeUser("hr-1", UserRole.HR), activeUser("emp-a", UserRole.EMPLOYEE),
                activeUser("emp-b", UserRole.EMPLOYEE), activeUser("emp-c", UserRole.EMPLOYEE));
        when(profiles.findByOrganizationId(ORG)).thenReturn(everyone);
        when(profiles.findByUserId(any())).thenAnswer(invocation -> everyone.stream()
                .filter(row -> row.getUserId().equals(invocation.getArgument(0))).findFirst());
        when(profiles.findByUserIdIn(any())).thenAnswer(invocation -> {
            java.util.Collection<?> ids = invocation.getArgument(0);
            return everyone.stream().filter(row -> ids.contains(row.getUserId())).toList();
        });
        when(users.findByIdIn(any())).thenAnswer(invocation -> {
            java.util.Collection<?> ids = invocation.getArgument(0);
            return accounts.stream().filter(row -> ids.contains(row.getId())).toList();
        });
        // The access service's own queries, answered as Mongo would for the ids they ask for.
        when(mongo.find(any(Query.class), eq(User.class))).thenAnswer(invocation -> {
            java.util.Collection<?> ids = inValues(invocation.getArgument(0), "id");
            return accounts.stream().filter(row -> ids == null || ids.contains(row.getId())).toList();
        });
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenAnswer(invocation -> {
            java.util.Collection<?> ids = inValues(invocation.getArgument(0), "userId");
            return everyone.stream().filter(row -> ids == null || ids.contains(row.getUserId())).toList();
        });
        Map<String, OrganizationAccessService.Policy> stored = new LinkedHashMap<>();
        when(mongo.findById(any(OrganizationAccessService.Key.class), eq(OrganizationAccessService.Policy.class)))
                .thenAnswer(invocation -> stored.get(((OrganizationAccessService.Key) invocation.getArgument(0)).userId()));
        when(assignments.findByOrganizationIdAndRelationshipTypeAndIsActiveTrue(eq(ORG), any())).thenReturn(List.of());
        // Jordan (HR) is Avery's primary reporting manager; no one else has direct reports.
        when(assignments.findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                eq(ORG), any(), any())).thenAnswer(invocation -> "hr-1".equals(invocation.getArgument(1))
                ? List.of(ReportingAssignment.builder().organizationId(ORG).employeeUserId("emp-a")
                        .reportingManagerUserId("hr-1").relationshipType(RelationshipType.PRIMARY_REPORTING_MANAGER)
                        .isActive(true).build())
                : List.of());

        // Only Blake submitted October, and it covers every required weekday.
        Timesheet blakeOctober = Timesheet.builder()
                .id("ts-blake-oct").organizationId(ORG).userId("emp-b")
                .periodStartDate(LocalDate.of(2026, 10, 1)).periodEndDate(LocalDate.of(2026, 10, 31))
                .status(TimesheetStatus.SUBMITTED).updatedAt(LocalDateTime.of(2026, 11, 1, 12, 0))
                .entries(weekdays(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)))
                .totalHours(new BigDecimal("176"))
                .build();
        when(timesheets.findByOrganizationIdAndUserIdInAndPeriodStartDateLessThanEqualAndPeriodEndDateGreaterThanEqual(
                eq(ORG), anySet(), any(LocalDate.class), any(LocalDate.class)))
                .thenAnswer(invocation -> {
                    Set<?> ids = invocation.getArgument(1);
                    return ids.contains("emp-b") ? List.of(blakeOctober) : List.of();
                });

        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        VerifiedMyHrActor hr = TestActors.hr("hr-1", ORG);
        VerifiedMyHrActor employee = TestActors.actor("emp-a", ORG, UserRole.EMPLOYEE);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheetCoverage(any(), any(), any())).thenAnswer(invocation ->
                payroll.rangeCoverage(((VerifiedMyHrActor) invocation.getArgument(0)).userId(),
                        invocation.getArgument(1), invocation.getArgument(2), TODAY));
        when(sources.delegatedCapabilities(any())).thenAnswer(invocation ->
                access.capabilities(((VerifiedMyHrActor) invocation.getArgument(0)).userId()));
        WaviTool coverage = tool(sources, WaviRecordTools.GET_TIMESHEET_COVERAGE);
        // Payroll readiness through the same production service, as MyHrChatService's sources call it.
        when(sources.payrollReadinessPage(any(), any(), anyInt(), anyInt())).thenAnswer(invocation -> payroll.getReadiness(
                ((VerifiedMyHrActor) invocation.getArgument(0)).userId(), monthStart(invocation.getArgument(1)), null, null,
                "ALL", null, null, "EMPLOYEE_ASC", invocation.getArgument(2), invocation.getArgument(3)));
        when(sources.payrollReadinessPage(any(), any(), any(), any(), any(), anyInt(), anyInt())).thenAnswer(invocation ->
                payroll.getReadiness(((VerifiedMyHrActor) invocation.getArgument(0)).userId(),
                        monthStart(invocation.getArgument(1)), invocation.getArgument(2), invocation.getArgument(3),
                        invocation.getArgument(4) == null ? "ALL" : (String) invocation.getArgument(4), null, null, "EMPLOYEE_ASC",
                        invocation.getArgument(5), invocation.getArgument(6)));
        WaviTool payrollTool = tool(sources, WaviRecordTools.GET_PAYROLL);
        WaviTool readinessTool = WaviTools.catalog(mock(WaviRecordAnswers.class)).stream()
                .filter(candidate -> candidate.name().equals(WaviTools.GET_PAYROLL_READINESS)).findFirst().orElseThrow();
        Map<String, Object> october = Map.of("period", "2026-10-01/2026-10-31");
        WaviTool.Context context = new WaviTool.Context(TODAY);

        // Company Admin: the whole organization.
        assertThat(coverage.availableFor(UserRole.COMPANY_ADMIN, Set.of())).isTrue();
        assertReadiness(payrollTool, admin, context, List.of("Avery Cole", "Blake Patel", "Casey Lin", "Jordan Reid"),
                List.of(), true);
        assertThat(run(coverage, admin, october, context)).contains("Blake Patel | COVERED",
                "Avery Cole | MISSING_TIMESHEET", "Casey Lin | MISSING_TIMESHEET", "Jordan Reid | MISSING_TIMESHEET");

        // HR: themselves and their active direct reports only.
        assertThat(coverage.availableFor(UserRole.HR, Set.of())).isTrue();
        assertReadiness(payrollTool, hr, context, List.of("Jordan Reid", "Avery Cole"), List.of("Blake Patel", "Casey Lin"), true);
        assertThat(run(coverage, hr, october, context))
                .contains("Jordan Reid | MISSING_TIMESHEET", "Avery Cole | MISSING_TIMESHEET")
                .doesNotContain("Blake Patel", "Casey Lin");

        // An employee with no additional access: not offered, and the service refuses.
        assertThat(coverage.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertThat(readinessTool.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertReadiness(payrollTool, employee, context, List.of(), EVERYONE, false);
        assertThatThrownBy(() -> payroll.rangeCoverage("emp-a",
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), TODAY))
                .isInstanceOf(ForbiddenException.class);

        // Delegated timesheet access, even organization-wide view and review, does not include coverage in production:
        // not offered, and a call that reached the tool anyway returns nothing.
        stored.put("emp-a", policy("emp-a", 1L, Map.of(
                TIMESHEET_VIEW, new OrganizationAccessService.Grant(ORGANIZATION, Set.of()),
                TIMESHEET_REVIEW, new OrganizationAccessService.Grant(ORGANIZATION, Set.of()))));
        assertThat(access.capabilities("emp-a")).containsExactlyInAnyOrder(TIMESHEET_VIEW, TIMESHEET_REVIEW);
        assertThat(coverage.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertThatThrownBy(() -> run(coverage, employee, october, context)).isInstanceOf(ForbiddenException.class);
        assertThat(readinessTool.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertReadiness(payrollTool, employee, context, List.of(), EVERYONE, false);

        // Delegated "View payroll readiness" for Blake and Casey: offered, and only those two people are returned.
        stored.put("emp-a", policy("emp-a", 2L, Map.of(PAYROLL_READINESS_VIEW,
                new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b", "emp-c")))));
        assertThat(coverage.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isTrue();
        assertThat(readinessTool.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isTrue();
        assertReadiness(payrollTool, employee, context, List.of("Blake Patel", "Casey Lin"),
                List.of("Avery Cole", "Jordan Reid"), true);
        assertThat(run(coverage, employee, october, context))
                .contains("Blake Patel | COVERED", "Casey Lin | MISSING_TIMESHEET")
                .doesNotContain("Avery Cole", "Jordan Reid");
        String caseyOnly = run(coverage, employee, october,
                new WaviTool.Context(TODAY, "coverage", new WaviPersonHandles.Person("emp-c", "Casey Lin", "WRAGT-003")));
        assertThat(caseyOnly).contains("Casey Lin | MISSING_TIMESHEET").doesNotContain("Blake Patel");
        // Someone outside the grant stays out even when named.
        String outside = run(coverage, employee, october,
                new WaviTool.Context(TODAY, "coverage", new WaviPersonHandles.Person("hr-1", "Jordan Reid", "WRAGT-010")));
        assertThat(outside).contains("No one in your scope").doesNotContain("Jordan Reid", "Blake Patel", "Casey Lin");
        // Wavy recognizes exactly the granted people by name (so their names go out as handles), and no one else.
        assertThat(accessReader.delegatedHandlePeople("emp-a"))
                .extracting(OrganizationAccessService.EmployeeOption::id)
                .containsExactlyInAnyOrder("emp-b", "emp-c");

        when(sources.ownOrganizationAccess(employee)).thenAnswer(invocation -> accessReader.ownAccess("emp-a"));
        assertThat(run(tool(sources, WaviRecordTools.GET_ORGANIZATION_ACCESS), employee, Map.of(), context))
                .contains("View payroll readiness - PAYROLL_READINESS_VIEW (SELECTED: Blake Patel, Casey Lin)");

        // "Send payroll readiness reminders" alone does not include viewing: not offered, and nothing is returned.
        stored.put("emp-a", policy("emp-a", 3L, Map.of(PAYROLL_READINESS_SEND_REMINDERS,
                new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b")))));
        assertThat(coverage.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertThatThrownBy(() -> run(coverage, employee, october, context)).isInstanceOf(ForbiddenException.class);
        assertThat(accessReader.delegatedHandlePeople("emp-a")).isEmpty();
        // Production's menu still shows the page (reminders are sent there), but no readiness data is read.
        assertThat(readinessTool.availableFor(UserRole.EMPLOYEE, access.capabilities("emp-a"))).isFalse();
        assertReadiness(payrollTool, employee, context, List.of(), EVERYONE, true);

        // Revoking the grant takes effect on the next request.
        stored.clear();
        assertThat(access.capabilities("emp-a")).isEmpty();
        assertThatThrownBy(() -> run(coverage, employee, october, context)).isInstanceOf(ForbiddenException.class);
        assertReadiness(payrollTool, employee, context, List.of(), EVERYONE, false);
    }

    private static final List<String> EVERYONE = List.of("Avery Cole", "Blake Patel", "Casey Lin", "Jordan Reid");

    /** get_payroll as the user would get it: who appears in readiness, and whether the Payroll Readiness button shows. */
    private static void assertReadiness(WaviTool payrollTool, VerifiedMyHrActor actor, WaviTool.Context context,
                                        List<String> shown, List<String> hidden, boolean page) {
        WaviToolArguments.Validation validation = payrollTool.schema().validate(Map.of(), context.today());
        assertThat(validation.problem()).isNull();
        WaviToolResult result = payrollTool.execute(actor, validation.arguments(), context);
        String text = WaviDataMinimizer.named(result.text());
        for (String person : shown) assertThat(text).as(actor.userId()).contains(person);
        for (String person : hidden) assertThat(text).as(actor.userId()).doesNotContain(person);
        if (shown.isEmpty()) assertThat(text).as(actor.userId()).doesNotContain("Payroll readiness");
        assertThat(result.pageKeys() == null ? List.<String>of() : result.pageKeys()).as(actor.userId() + " pages")
                .isEqualTo(page ? List.of("PAYROLL_READINESS") : List.of());
    }

    private static LocalDate monthStart(Object month) {
        return month == null ? null : ((java.time.YearMonth) month).atDay(1);
    }

    @Test
    void timesheetReportCarriesAggregateAttentionCountsWithoutAnyPersonDetail() {
        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        var attention = List.of(
                new com.waypoint.dto.myhr.MyHrTimesheetReportAttentionItem("PENDING_OVER_3_DAYS", "Pending approval > 3 days", 1),
                new com.waypoint.dto.myhr.MyHrTimesheetReportAttentionItem("SUBMITTED_CORRECTIONS", "Submitted corrections", 1),
                new com.waypoint.dto.myhr.MyHrTimesheetReportAttentionItem("REJECTED", "Rejected", 1),
                new com.waypoint.dto.myhr.MyHrTimesheetReportAttentionItem("ZERO_HOURS", "Zero recorded hours", 1));
        var summary = mock(com.waypoint.dto.myhr.MyHrTimesheetReportSummary.class);
        when(summary.employees()).thenReturn(2L);
        when(summary.totalWorkedHours()).thenReturn(new BigDecimal("48"));
        when(summary.awaitingApproval()).thenReturn(1L);
        when(summary.approved()).thenReturn(0L);
        when(summary.rejected()).thenReturn(1L);
        when(summary.draft()).thenReturn(0L);
        when(summary.exceptions()).thenReturn(2L);
        var report = mock(com.waypoint.dto.myhr.MyHrTimesheetReportResponse.class);
        when(report.summary()).thenReturn(summary);
        when(report.totalElements()).thenReturn(2L);
        when(report.totalPages()).thenReturn(1);
        when(report.supportedScopes()).thenReturn(List.of());
        when(report.unsupportedScopes()).thenReturn(List.of());
        when(report.content()).thenReturn(List.of());
        when(report.attentionRequired()).thenReturn(attention);

        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheetReport(eq(admin), any(), any(), eq(0))).thenReturn(report);
        WaviTool reportTool = tool(sources, WaviRecordTools.GET_TIMESHEET_REPORT);

        WaviToolArguments.Validation validation = reportTool.schema()
                .validate(Map.of("period", "2026-11-01/2026-11-30"), TODAY);
        assertThat(validation.problem()).isNull();
        WaviToolResult result = reportTool.execute(admin, validation.arguments(), new WaviTool.Context(TODAY));

        assertThat(WaviExternalDisclosure.classify(WaviRecordTools.GET_TIMESHEET_REPORT, Map.of(), UserRole.COMPANY_ADMIN))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
        assertThat(result.evidence().shareableSummary())
                .contains("attention counts: Pending approval > 3 days 1, Submitted corrections 1, Rejected 1, "
                        + "Zero recorded hours 1")
                .doesNotContain("Avery", "Blake");
    }

    // -------------------------------------------------------------------------
    // 2. DYNAMIC AUTHORIZATION — THE REAL SERVICE AND THE LIVE AGENT LOOP
    // -------------------------------------------------------------------------

    @Test
    void organizationAccessListingOwnAccessAndFingerprintChangeTheMomentGrantsChange() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        MyHrAuthenticatedUserService authentication = mock(MyHrAuthenticatedUserService.class);
        OrganizationAccessService access = new OrganizationAccessService(
                mongo, authentication, mock(ReportingAssignmentRepository.class), mock(AuditService.class));
        WavyAccessReader accessReader = new WavyAccessReader(mongo, authentication,
                mock(ReportingAssignmentRepository.class), access);

        when(authentication.require("admin-1", Set.of(UserRole.COMPANY_ADMIN), false))
                .thenReturn(actor("admin-1", UserRole.COMPANY_ADMIN));
        when(authentication.require("emp-a",
                Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE), false))
                .thenReturn(actor("emp-a", UserRole.EMPLOYEE));

        Map<String, OrganizationAccessService.Policy> stored = new LinkedHashMap<>();
        when(mongo.find(any(Query.class), eq(OrganizationAccessService.Policy.class)))
                .thenAnswer(invocation -> new ArrayList<>(stored.values()));
        when(mongo.findById(any(OrganizationAccessService.Key.class), eq(OrganizationAccessService.Policy.class)))
                .thenAnswer(invocation -> stored.get(((OrganizationAccessService.Key) invocation.getArgument(0)).userId()));
        when(mongo.find(any(Query.class), eq(User.class))).thenReturn(List.of(
                activeUser("admin-1", UserRole.COMPANY_ADMIN), activeUser("emp-a", UserRole.EMPLOYEE),
                activeUser("emp-b", UserRole.EMPLOYEE)));
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenReturn(List.of(
                profile("emp-a", "WRAGT-001", "Avery Cole"), profile("emp-b", "WRAGT-002", "Blake Patel"),
                profile("admin-1", "WRAGT-000", "Dana Admin")));

        assertThat(accessReader.listPoliciesForAdmin("admin-1")).isEmpty();
        assertThat(accessReader.accessFingerprint("emp-a")).containsExactly("grant:NONE");

        stored.put("emp-a", policy("emp-a", 1L, Map.of(TIMESHEET_VIEW,
                new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b")))));
        assertThat(accessReader.listPoliciesForAdmin("admin-1")).singleElement()
                .satisfies(row -> assertThat(row.selectedEmployees()).containsKey("emp-b"));
        Set<String> viewFingerprint = accessReader.accessFingerprint("emp-a");

        // Upgrading the permission over the exact same employee must still change the fingerprint.
        stored.put("emp-a", policy("emp-a", 2L, Map.of(TIMESHEET_REVIEW,
                new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b")))));
        Set<String> reviewFingerprint = accessReader.accessFingerprint("emp-a");
        assertThat(reviewFingerprint).isNotEqualTo(viewFingerprint);

        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        VerifiedMyHrActor employee = TestActors.actor("emp-a", ORG, UserRole.EMPLOYEE);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.organizationAccessPolicies(admin)).thenAnswer(invocation -> accessReader.listPoliciesForAdmin("admin-1"));
        when(sources.ownOrganizationAccess(employee)).thenAnswer(invocation -> accessReader.ownAccess("emp-a"));
        WaviTool accessTool = tool(sources, WaviRecordTools.GET_ORGANIZATION_ACCESS);

        String adminView = run(accessTool, admin, Map.of("permission", "TIMESHEET_REVIEW"), new WaviTool.Context(TODAY));
        assertThat(adminView).contains("Avery Cole", "TIMESHEET_REVIEW (SELECTED: Blake Patel)");

        String ownView = run(accessTool, employee, Map.of(), new WaviTool.Context(TODAY));
        assertThat(ownView).contains("Your current additional organization access grants:",
                "TIMESHEET_REVIEW (SELECTED: Blake Patel)");
        // The Organization Access settings' own wording, so an answer need not translate the code.
        assertThat(ownView).contains("Approve and reject submitted timesheets - TIMESHEET_REVIEW (SELECTED: Blake Patel)");
        assertThat(WaviRecordTools.ACCESS_PAGE_LABELS.keySet())
                .containsExactlyInAnyOrder(OrganizationAccessService.Permission.values());

        // An evening change keeps its date in Waypoint's business time zone (fixed UTC-6), not the UTC date.
        java.util.TimeZone zone = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Etc/GMT+6"));
            stored.put("emp-a", new OrganizationAccessService.Policy(new OrganizationAccessService.Key(ORG, "emp-a"), 3L,
                    Map.of(TIMESHEET_REVIEW, new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b"))),
                    Instant.parse("2026-11-11T03:30:00Z"), "admin-1"));
            assertThat(run(accessTool, employee, Map.of(), new WaviTool.Context(TODAY)))
                    .contains("updated 2026-11-10").doesNotContain("updated 2026-11-11");
        } finally {
            java.util.TimeZone.setDefault(zone);
        }

        stored.clear();
        assertThat(accessReader.listPoliciesForAdmin("admin-1")).isEmpty();
        assertThat(accessReader.accessFingerprint("emp-a")).containsExactly("grant:NONE");
        assertThat(run(accessTool, employee, Map.of(), new WaviTool.Context(TODAY)))
                .contains("You do not currently have any additional organization access grants.");
    }

    @Test
    void grantingUpgradingAndRevokingAccessChangesOfferedToolsQueuesNavigationAndDropsStaleReplay() {
        WaviEvaluationWorld world = new WaviEvaluationWorld(
                WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        VerifiedMyHrActor employee = world.actor;

        AtomicReference<Set<OrganizationAccessService.Permission>> capabilities = new AtomicReference<>(Set.of());
        AtomicReference<Set<String>> fingerprint = new AtomicReference<>(Set.of("grant:NONE"));
        AtomicReference<List<OrganizationAccessService.EmployeeOption>> people = new AtomicReference<>(List.of());
        AtomicReference<List<TimesheetService.DelegatedTimesheet>> delegated = new AtomicReference<>(List.of());

        TimesheetResponse submitted = sheet("ts-del-1", "emp-b", "Blake Patel", "WRAGT-002",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 6, 15, 0), null, true, List.of(day(LocalDate.of(2026, 11, 2), 8)));

        OrganizationAccessService access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        when(access.capabilities(employee.userId())).thenAnswer(invocation -> capabilities.get());
        when(accessReader.accessFingerprint(employee.userId())).thenAnswer(invocation -> fingerprint.get());
        when(accessReader.delegatedHandlePeople(employee.userId())).thenAnswer(invocation -> people.get());
        when(accessReader.ownAccess(employee.userId())).thenAnswer(invocation -> {
            Map<OrganizationAccessService.Permission, OrganizationAccessService.Grant> grants = new HashMap<>();
            capabilities.get().forEach(permission ->
                    grants.put(permission, new OrganizationAccessService.Grant(SELECTED, Set.of("emp-b"))));
            return new WavyAccessReader.PolicySummary(employee.userId(), "Avery Cole", "ac001",
                    UserRole.EMPLOYEE, grants, Map.of(), Instant.now(), "admin-1", "Dana Admin");
        });
        world.service.useOrganizationAccessService(access);
        world.service.useWavyReaders(accessReader, null);
        when(world.records.allDelegatedTimesheets(employee.userId())).thenAnswer(invocation -> delegated.get());

        List<com.waypoint.dto.myhr.MyHrChatHistoryMessage> history = new ArrayList<>();

        // No grants yet. A verified answer about the user's own timesheets is stored, so the next turn has a real
        // earlier answer to drop when access is granted.
        RecordingModel own = new RecordingModel(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Basis: R1\nYou have 7 timesheets."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(own, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        history = new ArrayList<>(StampedHistory.asked(world.service, employee, history, "How many timesheets do I have?"));
        // Every role has its own pending work (get_work_totals); the review queue needs review access.
        assertThat(own.offeredTools.getFirst()).contains(WaviAgentTools.GET_WORK_TOTALS)
                .doesNotContain(WaviTools.GET_REVIEW_QUEUE, WaviRecordTools.GET_TIMESHEET_COVERAGE);

        // Opening Delegated Access is refused while nothing is granted.
        RecordingModel none = new RecordingModel(call -> call == 1
                ? use(WaviTools.OPEN_PAGE, Map.of("page", "DELEGATED_ACCESS"))
                : say("Basis: R1\nDelegated Access is not available for your account."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(none, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        history = new ArrayList<>(StampedHistory.asked(world.service, employee, history, "Open Delegated Access"));
        assertThat(none.offeredTools.getFirst())
                .doesNotContain(WaviTools.GET_REVIEW_QUEUE, WaviRecordTools.GET_TIMESHEET_COVERAGE);
        assertThat(none.sentMessages.get(1).toString())
                .contains("status UNAVAILABLE")
                .contains("Delegated Access is only available when a Company Admin has granted you additional organization access");

        // TIMESHEET_VIEW: neither review tools nor coverage (production gives coverage to View payroll readiness).
        capabilities.set(Set.of(TIMESHEET_VIEW));
        fingerprint.set(Set.of("grant:TIMESHEET_VIEW:SELECTED", "grant:TIMESHEET_VIEW:emp:emp-b"));
        people.set(List.of(new OrganizationAccessService.EmployeeOption(
                "emp-b", "Blake Patel", "bp001", UserRole.EMPLOYEE)));
        delegated.set(List.of(new TimesheetService.DelegatedTimesheet(submitted, false)));

        RecordingModel view = new RecordingModel(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Basis: R1\nYou can view 1 submitted timesheet."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(view, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        history = new ArrayList<>(StampedHistory.asked(world.service, employee, history, "Show the timesheets I can see"));
        assertThat(view.offeredTools.getFirst())
                .doesNotContain(WaviTools.GET_REVIEW_QUEUE, WaviRecordTools.GET_TIMESHEET_COVERAGE);
        assertThat(view.systems.getFirst()).contains("TIMESHEET_VIEW [scope SELECTED");
        assertThat(view.sentMessages.getFirst().toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);

        // Upgrading to TIMESHEET_REVIEW over the same person drops the stale replay and offers review tools.
        capabilities.set(Set.of(TIMESHEET_REVIEW));
        fingerprint.set(Set.of("grant:TIMESHEET_REVIEW:SELECTED", "grant:TIMESHEET_REVIEW:emp:emp-b"));
        delegated.set(List.of(new TimesheetService.DelegatedTimesheet(submitted, true)));

        RecordingModel review = new RecordingModel(call -> call == 1
                ? use(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS"))
                : say("Basis: R1\n1 timesheet is awaiting your review."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(review, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        history = new ArrayList<>(StampedHistory.asked(world.service, employee, history, "What timesheets can I review now?"));
        assertThat(review.offeredTools.getFirst()).contains(WaviTools.GET_REVIEW_QUEUE, WaviAgentTools.GET_WORK_TOTALS)
                .doesNotContain(WaviRecordTools.GET_TIMESHEET_COVERAGE);
        assertThat(review.sentMessages.getFirst().toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);
        assertThat(review.sentMessages.get(1).toString()).contains("awaiting your review");

        // Replacing it with View payroll readiness offers coverage, no review tools, and drops the replay again.
        capabilities.set(Set.of(PAYROLL_READINESS_VIEW));
        fingerprint.set(Set.of("grant:PAYROLL_READINESS_VIEW:SELECTED", "grant:PAYROLL_READINESS_VIEW:emp:emp-b"));
        delegated.set(List.of());

        RecordingModel readiness = new RecordingModel(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Basis: R1\nYou have 7 timesheets."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(readiness, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        history = new ArrayList<>(StampedHistory.asked(world.service, employee, history, "How many timesheets do I have now?"));
        assertThat(readiness.offeredTools.getFirst()).contains(WaviRecordTools.GET_TIMESHEET_COVERAGE)
                .doesNotContain(WaviTools.GET_REVIEW_QUEUE);
        assertThat(readiness.systems.getFirst())
                .contains("PAYROLL_READINESS_VIEW [scope SELECTED, via get_payroll, get_timesheet_coverage]");
        assertThat(readiness.sentMessages.getFirst().toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);

        // Revoking everything removes the tools again and drops the replay a second time.
        capabilities.set(Set.of());
        fingerprint.set(Set.of("grant:NONE"));
        people.set(List.of());
        delegated.set(List.of());

        RecordingModel revoked = new RecordingModel(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Basis: R1\nYou only have your own timesheets now."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(revoked, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        StampedHistory.asked(world.service, employee, history, "Show the timesheets again");
        assertThat(revoked.offeredTools.getFirst()).doesNotContain(WaviTools.GET_REVIEW_QUEUE,
                WaviRecordTools.GET_TIMESHEET_COVERAGE);
        assertThat(revoked.sentMessages.getFirst().toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);
    }

    @Test
    void anAuthorizedEmployeeIdentifierResolvesLocallyAndNeverLeavesWaypoint() {
        WaviPersonHandles.Table table = new WaviPersonHandles.Table();
        WaviPersonHandles handles = new WaviPersonHandles(table, List.of(
                new WaviPersonHandles.Person("emp-a", "Avery Cole", "WRAGT-005"),
                new WaviPersonHandles.Person("emp-b", "Blake Patel", null)));
        String avery = table.handleFor(new WaviPersonHandles.Person("emp-a", "Avery Cole", "WRAGT-005"));

        String hidden = handles.hideMessage("Show timesheets for WRAGT-005 and WRAGT-999 please");
        String minimized = WaviDataMinimizer.minimize(hidden);
        assertThat(hidden).contains("[" + avery + "]").doesNotContain("WRAGT-005");
        assertThat(minimized)
                .contains("[" + avery + "]", "[id removed]")
                .doesNotContain("WRAGT-005", "WRAGT-999");

        WaviEvaluationWorld world = new WaviEvaluationWorld(
                WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        OrganizationAccessService access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        when(access.capabilities(world.actor.userId())).thenReturn(Set.of(DIRECTORY_VIEW, TIMESHEET_VIEW));
        when(accessReader.accessFingerprint(world.actor.userId()))
                .thenReturn(Set.of("grant:DIRECTORY_VIEW:SELECTED", "grant:TIMESHEET_VIEW:SELECTED"));
        when(accessReader.delegatedHandlePeople(world.actor.userId())).thenReturn(List.of(
                new OrganizationAccessService.EmployeeOption("emp-b", "Blake Patel", "bp001", UserRole.EMPLOYEE)));
        when(accessReader.delegatedDirectoryAll(world.actor.userId())).thenReturn(List.of(
                new WavyAccessReader.DelegatedDirectoryRecord(
                        "emp-b", "WRAGT-005", "Blake Patel", "Engineer", "blake@example.test")));
        world.service.useOrganizationAccessService(access);
        world.service.useWavyReaders(accessReader, null);

        RecordingModel model = new RecordingModel(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Basis: R1\nThat employee has approved hours."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED,
                WaviAgentLoop.Settings.defaults(true), FIXED_CLOCK));
        world.service.chat(world.actor, "Show timesheets for WRAGT-005", List.of());

        assertThat(model.sentMessages.toString()).doesNotContain("WRAGT-005", "[id removed]");
    }

    @Test
    void restrictedDelegatedFieldsAreReportedAsRestrictedInsteadOfAsNegativeResults() {
        VerifiedMyHrActor employee = TestActors.actor("emp-a", ORG, UserRole.EMPLOYEE);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.ownProfile(employee)).thenReturn(null);
        when(sources.people(employee)).thenReturn(List.of());
        when(sources.delegatedDirectory(employee)).thenReturn(List.of(
                new WavyAccessReader.DelegatedDirectoryRecord(
                        "emp-b", "WRAGT-002", "Blake Patel", "Analyst", "blake@example.test")));
        when(sources.documentRequests(employee)).thenReturn(List.of());
        when(sources.delegatedDocuments(employee)).thenReturn(List.of(
                new WavyRecordReader.DelegatedDocumentRecord("doc-1", "Employment letter", "emp-b", "Blake Patel",
                        RequestedDocumentType.EXPERIENCE_LETTER, DocumentRequestStatus.FULFILLED, "TO_EMPLOYEE",
                        LocalDateTime.of(2026, 11, 1, 10, 0), LocalDateTime.of(2026, 11, 2, 10, 0), true)));
        WaviTool.Context context = new WaviTool.Context(TODAY);

        String filtered = run(tool(sources, WaviRecordTools.GET_PEOPLE), employee, Map.of("status", "ACTIVE"), context);
        assertThat(filtered).contains("Restricted fields note:", "delegated directory access", "not a negative result");

        String byManager = run(tool(sources, WaviRecordTools.GET_PEOPLE), employee, Map.of("groupBy", "MANAGER"), context);
        assertThat(byManager).contains("NOT_INCLUDED_IN_DELEGATED_DIRECTORY").doesNotContain("NOT_RECORDED");

        WaviTool documents = tool(sources, WaviRecordTools.GET_DOCUMENT_REQUESTS);
        // An OPEN filter must not count a released document as an open request, and must say why it was left out.
        String openOnly = run(documents, employee, Map.of("status", "OPEN"), context);
        assertThat(openOnly)
                .contains("Document requests you can see that match: 0")
                .contains("released (APPROVED/FULFILLED) documents only");
        // With no status filter the same released document is counted under the person it belongs to.
        String grouped = run(documents, employee, Map.of("groupBy", "PERSON"), context);
        assertThat(grouped)
                .contains("delegated released documents 1")
                .containsPattern("Blake Patel.?: 1");
    }

    /**
     * Hours Overview adds the hours of every entry type, as the Timesheets page's Total hours does; the result states the
     * split by entry type (Work alone, leave, holiday) and the page's worked days, so "hours worked" and "days off" are
     * answered from the records, never with a paid holiday counted as work unnoticed.
     */
    @Test
    void hoursOverviewStatesEntryTypesAndWorkedDaysBesideTheTotal() {
        TimesheetResponse avery = sheet("ts-leave", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 27), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 28, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 23), 8), day(LocalDate.of(2026, 11, 24), 8),
                        typedDay(LocalDate.of(2026, 11, 25), 0, TimesheetEntryType.SICK_LEAVE),
                        typedDay(LocalDate.of(2026, 11, 26), 8, TimesheetEntryType.HOLIDAY),
                        day(LocalDate.of(2026, 11, 27), 6)));
        TimesheetResponse blake = sheet("ts-work", "emp-b", "Blake Patel", "WRAGT-002",
                LocalDate.of(2026, 11, 23), LocalDate.of(2026, 11, 24), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 28, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 23), 8), day(LocalDate.of(2026, 11, 24), 8)));
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        // The page's own rule: every entry's hours count, worked days are the days with hours.
        TimesheetEffectiveHours.Result view = TimesheetEffectiveHours.computeViewHours(List.of(avery), from, to);
        assertThat(view.total()).isEqualByComparingTo("30");
        assertThat(view.workedDays()).isEqualTo(4);
        assertThat(view.daysWithHours(null)).isEqualTo(4);
        assertThat(view.byType(null).keySet()).containsExactly(TimesheetEntryType.WORK, TimesheetEntryType.SICK_LEAVE,
                TimesheetEntryType.HOLIDAY);
        assertThat(view.byType(null).get(TimesheetEntryType.WORK).hours()).isEqualByComparingTo("22");

        VerifiedMyHrActor employee = TestActors.actor("emp-a", ORG, UserRole.EMPLOYEE);
        WaviRecordTools.Sources own = mock(WaviRecordTools.Sources.class);
        when(own.timesheets(employee)).thenReturn(List.of(avery));
        WaviTool.Context context = new WaviTool.Context(LocalDate.of(2026, 12, 2));
        String mine = run(tool(own, WaviRecordTools.GET_TIMESHEETS), employee,
                Map.of("period", "2026-11-01/2026-11-30", "detail", "DAILY"), context);
        assertThat(mine)
                .contains("Hours Overview within 2026-11-01 to 2026-11-30: 30 h in total")
                .contains("By entry type (the type of the entry that decides each day): Work 22 h on 3 days; "
                        + "Sick leave 0 h on 1 day (2026-11-25); Holiday 8 h on 1 day (2026-11-26).")
                .contains("hours of Work entries alone: 22 h")
                .contains("Days with hours (the page's \"worked days\", any entry type): 4 of the 30 days from 2026-11-01 "
                        + "to 2026-11-30.")
                .contains("Thu 2026-11-26: 8 h (APPROVED, Holiday)")
                .contains("Wed 2026-11-25: 0 h (APPROVED, Sick leave)")
                .contains("Mon 2026-11-02: 0 h (no hours recorded)")
                .contains("2026-11-26 8 h (Holiday)");

        // Approved hours only: the split follows the measure.
        String approved = run(tool(own, WaviRecordTools.GET_TIMESHEETS), employee,
                Map.of("period", "2026-11-01/2026-11-30", "status", "APPROVED", "output", "AGGREGATE"), context);
        assertThat(approved).contains("By entry type (the type of the entry that decides each day, APPROVED hours only): "
                + "Work 22 h on 3 days;");

        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        WaviRecordTools.Sources org = mock(WaviRecordTools.Sources.class);
        when(org.timesheets(admin)).thenReturn(List.of(avery, blake));
        when(org.people(admin)).thenReturn(List.of(person("emp-a"), person("emp-b")));
        String everyone = run(tool(org, WaviRecordTools.GET_TIMESHEETS), admin,
                Map.of("period", "2026-11-01/2026-11-30"), context);
        assertThat(everyone)
                // Each person with days of a type other than Work is named, over all of their records.
                .contains("Work 38 h on 5 days; Sick leave 0 h on 1 day across 1 person: Avery Cole 0 h (2026-11-25); "
                        + "Holiday 8 h on 1 day across 1 person: Avery Cole 8 h (2026-11-26).")
                .contains("hours of Work entries alone: 38 h")
                .contains("Avery Cole: 30 h (approved 30 h, submitted awaiting review 0 h), 4 days with hours, by entry type: "
                        + "Work 22 h on 3 days, Sick leave 0 h on 1 day, Holiday 8 h on 1 day, matching rows: 1 timesheet")
                .contains("Everyone else here has only Work entries: Blake Patel.")
                .contains("Blake Patel: 16 h (approved 16 h, submitted awaiting review 0 h), 2 days with hours, all Work "
                        + "entries, matching rows")
                .doesNotContain("Days with hours (the page's");

        // Only Work days: said in so many words. Saying nothing was read as "the entry type is unknown".
        String work = run(tool(org, WaviRecordTools.GET_TIMESHEETS), admin,
                Map.of("period", "2026-11-23/2026-11-24", "output", "AGGREGATE"), context);
        assertThat(work).contains("By entry type: every counted day is a Work entry")
                .contains("no leave, comp off, holiday or non-working day hours for anyone here.");
    }

    /**
     * A person whose hours in a range all come from a timesheet that started before it (a week running into a new
     * month) is in the total, so the per-person and per-manager groups list them too: a ranking never leaves them out.
     */
    @Test
    void groupsCoverPeopleCountedOnlyThroughATimesheetThatStartedBefore() {
        TimesheetResponse avery = sheet("ts-a", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 4, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 2), 8), day(LocalDate.of(2026, 11, 3), 8)));
        TimesheetResponse casey = sheet("ts-c", "emp-c", "Casey Lin", "WRAGT-003",
                LocalDate.of(2026, 10, 26), LocalDate.of(2026, 11, 1), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 2, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 10, 30), 8), day(LocalDate.of(2026, 11, 1), 5)));
        VerifiedMyHrActor admin = TestActors.companyAdmin("admin-1", ORG);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheets(admin)).thenReturn(List.of(avery, casey));
        when(sources.people(admin)).thenReturn(List.of(person("emp-a"), person("emp-c")));
        WaviTool.Context context = new WaviTool.Context(LocalDate.of(2026, 12, 2));
        String byPerson = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), admin,
                Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE", "groupBy", "PERSON"), context);
        assertThat(byPerson)
                .contains("Hours Overview within 2026-11-01 to 2026-11-30: 21 h in total")
                .contains("- Avery Cole: 16 h (approved 16 h, submitted awaiting review 0 h), 2 days with hours, all Work "
                        + "entries, 1 timesheet")
                .contains("- Casey Lin: 5 h (approved 0 h, submitted awaiting review 5 h), 1 day with hours, all Work entries, "
                        + "0 timesheets "
                        + "(hours from a timesheet that started before the period)");
        String byManager = run(tool(sources, WaviRecordTools.GET_TIMESHEETS), admin,
                Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE", "groupBy", "MANAGER"), context);
        assertThat(byManager).contains("- Jordan Reid: 21 h");
    }

    /**
     * A month broken into the Monday-Sunday weeks timesheets are entered in: each week is clipped to the period and measured
     * by the Hours Overview rule, a week running in from the previous month counts only its days inside the period, and the
     * weeks add up to the month's Hours Overview.
     */
    @Test
    void weeklyGroupsSliceTheMonthByTheHoursOverviewRule() {
        TimesheetResponse lateOctober = sheet("ts-1", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 10, 26), LocalDate.of(2026, 11, 1), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 2, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 10, 30), 8), day(LocalDate.of(2026, 11, 1), 5)));
        TimesheetResponse firstWeek = sheet("ts-2", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 11, 9, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 2), 8), typedDay(LocalDate.of(2026, 11, 3), 8, TimesheetEntryType.SICK_LEAVE)));
        TimesheetResponse secondWeek = sheet("ts-3", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 15), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 16, 9, 0), null, true, List.of(day(LocalDate.of(2026, 11, 10), 6)));
        TimesheetResponse rejected = sheet("ts-4", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 22), TimesheetStatus.REJECTED,
                LocalDateTime.of(2026, 11, 23, 9, 0), null, true, List.of(day(LocalDate.of(2026, 11, 17), 9)));
        TimesheetResponse intoDecember = sheet("ts-5", "emp-a", "Avery Cole", "WRAGT-001",
                LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6), TimesheetStatus.APPROVED,
                LocalDateTime.of(2026, 12, 7, 9, 0), null, true, List.of(
                        day(LocalDate.of(2026, 11, 30), 4), day(LocalDate.of(2026, 12, 1), 8)));
        List<TimesheetResponse> all = List.of(lateOctober, firstWeek, secondWeek, rejected, intoDecember);
        VerifiedMyHrActor employee = TestActors.actor("emp-a", ORG, UserRole.EMPLOYEE);
        WaviRecordTools.Sources own = mock(WaviRecordTools.Sources.class);
        when(own.timesheets(employee)).thenReturn(all);
        WaviTool.Context context = new WaviTool.Context(LocalDate.of(2026, 12, 9));
        String weeks = run(tool(own, WaviRecordTools.GET_TIMESHEETS), employee,
                Map.of("period", "2026-11-01/2026-11-30", "groupBy", "WEEK", "output", "AGGREGATE"), context);
        // The page's own calculator decides the expected month total, not a hand-written figure.
        assertThat(TimesheetEffectiveHours.computeViewHours(all, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30))
                .total()).isEqualByComparingTo("31");
        assertThat(weeks)
                .contains("Hours Overview within 2026-11-01 to 2026-11-30: 31 h")
                .contains("- 2026-11-01 to 2026-11-01 (the part inside the period of the week 2026-10-26 to 2026-11-01): 5 h "
                        + "(approved 5 h, submitted awaiting review 0 h), 1 day with hours, 0 timesheets "
                        + "(hours from a timesheet that started before the period)")
                .contains("- 2026-11-02 to 2026-11-08: 16 h (approved 16 h, submitted awaiting review 0 h), 2 days with hours, "
                        + "1 timesheet")
                .contains("- 2026-11-09 to 2026-11-15: 6 h (approved 0 h, submitted awaiting review 6 h), 1 day with hours, "
                        + "1 timesheet")
                .contains("- 2026-11-16 to 2026-11-22: 0 h, 0 days with hours, 1 timesheet")
                .contains("- 2026-11-30 to 2026-11-30 (the part inside the period of the week 2026-11-30 to 2026-12-06): 4 h "
                        + "(approved 4 h, submitted awaiting review 0 h), 1 day with hours, 1 timesheet")
                // A week with no timesheet is listed, not left out.
                .contains("- 2026-11-23 to 2026-11-29: 0 h, 0 days with hours, 0 timesheets\n")
                .doesNotContain("Not listed");

        // A range longer than a year lists its first 53 weeks and says which weeks are left out.
        String long_ = run(tool(own, WaviRecordTools.GET_TIMESHEETS), employee,
                Map.of("period", "2025-01-01/2026-11-30", "groupBy", "WEEK", "output", "AGGREGATE"), context);
        assertThat(long_)
                .contains("- 2025-01-01 to 2025-01-05 (the part inside the period of the week 2024-12-30 to 2025-01-05): 0 h")
                .contains("(Not listed: the weeks from 2026-01-05 to 2026-11-30; ask again with a period starting 2026-01-05.)");

        // The same rule by month, over a range that starts and ends inside a month.
        String months = run(tool(own, WaviRecordTools.GET_TIMESHEETS), employee,
                Map.of("period", "2026-10-28/2026-12-03", "groupBy", "MONTH", "output", "AGGREGATE"), context);
        assertThat(months)
                .contains("- 2026-10: 8 h (approved 8 h, submitted awaiting review 0 h), 1 day with hours, 0 timesheets "
                        + "(hours from a timesheet that started before the period)")
                .contains("- 2026-11: 31 h (approved 25 h, submitted awaiting review 6 h), 5 days with hours, 4 timesheets")
                .contains("- 2026-12: 8 h (approved 8 h, submitted awaiting review 0 h), 1 day with hours, 1 timesheet");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static com.waypoint.dto.myhr.EmployeeSummaryResponse person(String userId) {
        return new com.waypoint.dto.myhr.EmployeeSummaryResponse(
                userId, null, null, null, null, null, null, null, null, null, null);
    }

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream()
                .filter(candidate -> candidate.name().equals(name)).findFirst().orElseThrow();
    }

    private static TimesheetEntryResponse day(LocalDate date, int hours) {
        return new TimesheetEntryResponse(date, date.getDayOfWeek().name(), new BigDecimal(hours),
                TimesheetEntryType.WORK, null);
    }

    private static TimesheetEntryResponse typedDay(LocalDate date, int hours, TimesheetEntryType type) {
        return new TimesheetEntryResponse(date, date.getDayOfWeek().name(), new BigDecimal(hours), type, null);
    }

    private static TimesheetResponse sheet(String id, String userId, String name, String employeeId,
                                           LocalDate start, LocalDate end, TimesheetStatus status,
                                           LocalDateTime updatedAt, String changeReason, boolean supportingDocument,
                                           List<TimesheetEntryResponse> entries) {
        BigDecimal total = entries.stream().map(TimesheetEntryResponse::hoursWorked)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new TimesheetResponse(id, userId, employeeId, name, UserRole.EMPLOYEE, "hr-1", "hr1", "Jordan Reid",
                start, end, entries, total,
                supportingDocument ? List.of(new com.waypoint.dto.myhr.TimesheetSupportingDocumentResponse(
                        "doc-" + id, "proof.pdf")) : List.of(),
                status, updatedAt, updatedAt, updatedAt, null, null, null, changeReason);
    }

    private static OrganizationAccessService.Policy policy(String userId, long version,
                                                           Map<OrganizationAccessService.Permission,
                                                                   OrganizationAccessService.Grant> grants) {
        return new OrganizationAccessService.Policy(new OrganizationAccessService.Key(ORG, userId), version, grants,
                Instant.parse("2026-11-10T10:00:00Z"), "admin-1");
    }

    private static MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor(String userId, UserRole role) {
        return new MyHrAuthenticatedUserService.AuthenticatedMyHrUser(
                userId, userId, userId + "@example.test", role, ORG, AccountStatus.ACTIVE, false);
    }

    private static User activeUser(String userId, UserRole role) {
        return User.builder().id(userId).organizationId(ORG).role(role).accountStatus(AccountStatus.ACTIVE)
                .loginId(userId).email(userId + "@example.test").build();
    }

    private static EmployeeProfile profile(String userId, String employeeId, String name) {
        String[] parts = name.split(" ", 2);
        return EmployeeProfile.builder().id(userId + "-profile").organizationId(ORG).userId(userId)
                .employeeId(employeeId).name(name).firstName(parts[0]).lastName(parts.length > 1 ? parts[1] : "")
                .designation("Consultant").build();
    }

    /** The values a Mongo query restricts {@code field} to with $in, or null when it does not restrict it. */
    private static java.util.Collection<?> inValues(Query query, String field) {
        Object condition = query.getQueryObject().get(field);
        return condition instanceof org.bson.Document document
                && document.get("$in") instanceof java.util.Collection<?> values ? values : null;
    }

    private static List<TimesheetEntry> weekdays(LocalDate start, LocalDate end) {
        List<TimesheetEntry> entries = new ArrayList<>();
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            if (date.getDayOfWeek().getValue() <= 5) {
                entries.add(TimesheetEntry.builder().workDate(date).hoursWorked(new BigDecimal("8"))
                        .entryType(TimesheetEntryType.WORK).build());
            }
        }
        return entries;
    }
}
