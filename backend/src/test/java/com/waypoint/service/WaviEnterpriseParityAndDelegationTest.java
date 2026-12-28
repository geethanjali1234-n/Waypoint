package com.waypoint.service;

import com.waypoint.dto.myhr.AuditHistoryResponse;
import com.waypoint.dto.myhr.AuditLogEntryResponse;
import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalListResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalResponse;
import com.waypoint.dto.myhr.PayrollReadinessPeriodResponse;
import com.waypoint.dto.myhr.PayrollReadinessResponse;
import com.waypoint.dto.myhr.PayrollReadinessRowResponse;
import com.waypoint.dto.myhr.PayrollReadinessSummaryResponse;
import com.waypoint.dto.myhr.ProfileChangeRequestResponse;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.AuditEventCategory;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.EmploymentType;
import com.waypoint.enums.PayrollReadinessResponsibility;
import com.waypoint.enums.PayrollReadinessState;
import com.waypoint.enums.ProfileChangeField;
import com.waypoint.enums.ProfileChangeStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OFFLINE (zero paid API calls) active-path parity, authorization, delegation, pagination, verification, and
 * restart-continuity tests covering consolidated findings F01-F19.
 *
 * <p>Tests for F11 intentionally run an UNWRAPPED model (no {@link CompliantModel#cite}) so real natural answers
 * without a literal "Basis:" header are verified by server-managed evidence binding.
 */
class WaviEnterpriseParityAndDelegationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 5);
    private static final ExternalRecordProcessingAuthorization APPROVED = new ExternalRecordProcessingAuthorization() {
        @Override public boolean permits(String organization, UserRole role) { return true; }
        @Override public boolean permitsPersonNames(String organization, UserRole role) { return false; }
    };

    private static final class RawScript implements ClaudeChatClient.ToolConversation {
        final List<String> systems = new ArrayList<>();
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final List<String> toolResults = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        final StringBuilder sent = new StringBuilder();
        String reviewVerdict = "CONVERSATION";
        private final Function<Integer, ClaudeChatClient.ToolTurn> script;

        RawScript(Function<Integer, ClaudeChatClient.ToolTurn> script) {
            this.script = script;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return say(reviewVerdict);
            }
            systems.add(system);
            requests.add(List.copyOf(messages));
            sent.append(system).append(messages);
            for (Map<String, Object> msg : messages) {
                if (msg.get("content") instanceof List<?> parts) {
                    for (Object part : parts) {
                        if (part instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                            String content = String.valueOf(map.get("content"));
                            if (!toolResults.contains(content)) toolResults.add(content);
                        }
                    }
                }
            }
            return script.apply(calls.incrementAndGet());
        }
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "raw-script");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "raw-script");
    }

    private static WaviEvaluationWorld worldWithRawAgent(WaviEvaluationWorld.Person person, RawScript script) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(script, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        return world;
    }

    // --- F01: Delegated access (DIRECTORY_VIEW, TIMESHEET_VIEW, TIMESHEET_REVIEW, DOCUMENT_VIEW, DOCUMENT_DOWNLOAD) --

    @Test
    void employeeWithDelegatedDirectoryViewSeesDelegatedPeopleMinimizedAndHonorsRevocation() {
        var access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(OrganizationAccessService.Permission.DIRECTORY_VIEW));
        // The grant as OrganizationAccessService reports it (the per-request note reads the real grants, no fallback).
        when(accessReader.ownAccess(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(new WavyAccessReader.PolicySummary(
                WaviEvaluationWorld.EMPLOYEE.userId(), null, null, UserRole.EMPLOYEE,
                Map.of(OrganizationAccessService.Permission.DIRECTORY_VIEW, new OrganizationAccessService.Grant(
                        OrganizationAccessService.Scope.SELECTED, Set.of("emp-del-1"))),
                Map.of(), null, null, null));
        when(accessReader.delegatedDirectoryAll(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new WavyAccessReader.DelegatedDirectoryRecord(
                        "emp-del-1", "EMP-777", "Maya Lin", "Staff Engineer", "maya.lin@tardus.example")));
        when(accessReader.delegatedHandlePeople(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new OrganizationAccessService.EmployeeOption(
                        "emp-del-1", "Maya Lin", "ml001", UserRole.EMPLOYEE)));

        RawScript turn1 = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("You can see 3 people in Waypoint, including delegated directory view."));
        var world = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, turn1);
        world.service.useOrganizationAccessService(access);
        world.service.useWavyReaders(accessReader, null);

        var history = StampedHistory.asked(world.service, world.actor, List.of(), "Who is in the directory I can see?");
        assertThat(turn1.systems.getFirst()).contains("Additional Delegated Access currently granted",
                "DIRECTORY_VIEW [scope SELECTED, via get_people]");
        assertThat(turn1.toolResults.getFirst()).contains("access: delegated directory view", "Staff Engineer", "Delegated Access");
        // Privacy preserved: real name and work email never reach Claude verbatim!
        assertThat(turn1.sent.toString()).doesNotContain("Maya Lin", "maya.lin@tardus.example", "EMP-777");

        // Revoke delegated access before Turn 2: delegated employee disappears.
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(Set.of());
        when(accessReader.ownAccess(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(new WavyAccessReader.PolicySummary(
                WaviEvaluationWorld.EMPLOYEE.userId(), null, null, UserRole.EMPLOYEE, Map.of(), Map.of(), null, null, null));
        when(accessReader.delegatedDirectoryAll(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());
        when(accessReader.delegatedHandlePeople(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());

        RawScript turn2 = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("You can see yourself and your reporting manager."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(turn2, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        StampedHistory.asked(world.service, world.actor, history, "Who can I see now?");
        assertThat(turn2.systems.getFirst()).doesNotContain("Additional Delegated Access");
        assertThat(turn2.toolResults.getFirst()).doesNotContain("delegated directory view", "Staff Engineer");
    }

    @Test
    void delegatedTimesheetViewNeverClaimsReviewAuthorityWhileTimesheetReviewDoes() {
        var access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        TimesheetResponse delegatedSheet = new TimesheetResponse(
                "ts-del-1", "emp-del-2", "E-DEL-2", "Vikram Rao", UserRole.EMPLOYEE,
                "hr-other", "hr2", "Other Manager",
                LocalDate.of(2026, 10, 26), LocalDate.of(2026, 11, 1),
                List.of(new TimesheetEntryResponse(LocalDate.of(2026, 10, 26), "MONDAY", new BigDecimal("40"), TimesheetEntryType.WORK, null)),
                new BigDecimal("40"), List.of(), TimesheetStatus.SUBMITTED,
                LocalDateTime.of(2026, 11, 2, 9, 0), LocalDateTime.of(2026, 11, 1, 9, 0), LocalDateTime.of(2026, 11, 2, 9, 0),
                null, null, null, null);

        // Case A: TIMESHEET_VIEW only -> canReview = false -> waitingOn=ME excludes it!
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(OrganizationAccessService.Permission.TIMESHEET_VIEW));
        when(accessReader.delegatedHandlePeople(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new OrganizationAccessService.EmployeeOption("emp-del-2", "Vikram Rao", "vr001", UserRole.EMPLOYEE)));

        RawScript viewOnly = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("status", "SUBMITTED"))
                : say("There is 1 submitted timesheet you have view-only delegated access to."));
        var worldView = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, viewOnly);
        worldView.service.useOrganizationAccessService(access);
        worldView.service.useWavyReaders(accessReader, null);
        when(worldView.records.allDelegatedTimesheets(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(delegatedSheet, false)));

        StampedHistory.asked(worldView.service, worldView.actor, List.of(), "Show delegated submitted timesheets");
        assertThat(viewOnly.toolResults.getFirst())
                .contains("access: delegated view only", "view-only delegated access", "you 0 | someone else 3")
                .doesNotContain("awaiting your review");

        // Case B: TIMESHEET_REVIEW -> canReview = true -> waitingOn=ME includes it!
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(OrganizationAccessService.Permission.TIMESHEET_REVIEW));
        RawScript reviewer = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("status", "SUBMITTED", "waitingOn", "ME"))
                : say("There is 1 submitted timesheet awaiting your review."));
        var worldReview = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, reviewer);
        worldReview.service.useOrganizationAccessService(access);
        worldReview.service.useWavyReaders(accessReader, null);
        when(worldReview.records.allDelegatedTimesheets(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(delegatedSheet, true)));
        // TimesheetService's own approval rule: the delegated TIMESHEET_REVIEW grant makes this submission reviewable.
        when(worldReview.records.reviewableSubmittedIds(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(delegatedSheet.id()));

        StampedHistory.asked(worldReview.service, worldReview.actor, List.of(), "What delegated timesheets await my review?");
        assertThat(reviewer.toolResults.getFirst())
                .contains("awaiting your review (delegated access)", "you 1 | someone else 0", "1 of them through delegated access");
    }

    @Test
    void delegatedDocumentsDistinguishViewOnlyFromDownloadAndDeduplicate() {
        var access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(OrganizationAccessService.Permission.DOCUMENT_VIEW));
        when(accessReader.delegatedHandlePeople(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new OrganizationAccessService.EmployeeOption("emp-del-3", "Nora Chen", "nc001", UserRole.EMPLOYEE)));

        var viewOnlyDoc = new WavyRecordReader.DelegatedDocumentRecord(
                "doc-del-1", "Employment Verification", "emp-del-3", "Nora Chen",
                RequestedDocumentType.EMPLOYMENT_VERIFICATION, DocumentRequestStatus.FULFILLED, "TO_MANAGER",
                LocalDateTime.of(2026, 10, 10, 9, 0), LocalDateTime.of(2026, 10, 12, 10, 0), false);
        var downloadDoc = new WavyRecordReader.DelegatedDocumentRecord(
                "doc-del-2", "Approved I-983", "emp-del-3", "Nora Chen",
                RequestedDocumentType.I983, DocumentRequestStatus.APPROVED, "TO_MANAGER",
                LocalDateTime.of(2026, 10, 15, 9, 0), LocalDateTime.of(2026, 10, 16, 10, 0), true);

        RawScript script = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of())
                : say("There are 2 delegated released documents."));
        var world = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, script);
        world.service.useOrganizationAccessService(access);
        world.service.useWavyReaders(accessReader, null);
        when(world.records.allDelegatedDocuments(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(viewOnlyDoc, downloadDoc));

        StampedHistory.asked(world.service, world.actor, List.of(), "What delegated documents can I see?");
        assertThat(script.toolResults.getFirst())
                .contains("delegated released documents 2", "view only; download not granted", "view and download permitted");
    }

    // --- F03: Company Admin get_profile_change_requests never calls listMine -----------------------------------------

    @Test
    void companyAdminProfileChangeRequestsSucceedsWithoutCallingListMine() {
        ProfileChangeRequestResponse orgReq = new ProfileChangeRequestResponse(
                "pcr-1", WaviEvaluationWorld.EMPLOYEE.userId(), "prof-1", WaviEvaluationWorld.HR.userId(),
                ProfileChangeField.DESIGNATION, "Engineer", "Senior Engineer", "Promotion",
                ProfileChangeStatus.PENDING, null, null,
                LocalDateTime.of(2026, 11, 1, 9, 0), null,
                LocalDateTime.of(2026, 11, 1, 9, 0), LocalDateTime.of(2026, 11, 1, 9, 0),
                "EMP-1", WaviEvaluationWorld.EMPLOYEE.name(), null, "EMPLOYEE");

        RawScript script = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of())
                : say("There is 1 pending profile change request for DESIGNATION."));
        var world = worldWithRawAgent(WaviEvaluationWorld.ADMIN, script);
        // Real ProfileChangeRequestService.listMine contract: throws ForbiddenException for COMPANY_ADMIN!
        when(world.profileChanges.listMine(WaviEvaluationWorld.ADMIN.userId()))
                .thenThrow(new ForbiddenException("Company Admin does not have own profile change requests"));
        when(world.profileChanges.listForAdmin(WaviEvaluationWorld.ADMIN.userId()))
                .thenReturn(List.of(orgReq));

        var history = StampedHistory.asked(world.service, world.actor, List.of(), "Show all profile change requests");
        assertThat(history.getLast().content()).contains("1 pending profile change request");
        assertThat(script.toolResults.getFirst()).contains("status FOUND", "DESIGNATION 1");
        verify(world.profileChanges, never()).listMine(WaviEvaluationWorld.ADMIN.userId());

        // Explicit whose=MINE for Company Admin also never calls listMine and returns an honest empty explanation.
        RawScript mineScript = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of("whose", "MINE"))
                : say("Company Admin accounts do not have own profile change requests."));
        mineScript.reviewVerdict = "RECORD_SUPPORTED";
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(mineScript, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        StampedHistory.asked(world.service, world.actor, List.of(), "Show my own profile change requests");
        assertThat(mineScript.toolResults.getFirst()).contains("Company Admin accounts do not have an employee profile");
        verify(world.profileChanges, never()).listMine(WaviEvaluationWorld.ADMIN.userId());
    }

    // --- F05: get_payroll supports person filter and paging past 500 people ------------------------------------------

    @Test
    void payrollSupportsPersonLookupAndLargeOrgPagingPast500() {
        VerifiedMyHrActor admin = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        LocalDate start = LocalDate.of(2026, 11, 1);
        LocalDate end = LocalDate.of(2026, 11, 30);
        var period = new PayrollReadinessPeriodResponse(start, "November 2026", start, end, LocalDate.of(2026, 12, 3), 28);
        var summary = new PayrollReadinessSummaryResponse(650, 640, 640, 2, 3, 5, 0, 0, 10,
                new BigDecimal("102400"), new BigDecimal("102400"), BigDecimal.ZERO);

        PayrollReadinessRowResponse person625 = new PayrollReadinessRowResponse(
                "emp-625", "E625", "Zara Patel", UserRole.EMPLOYEE, "Engineer", "HR Lead",
                start, end, List.of(), 21, 0, 21, 0, 0, false, 0.0,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                PayrollReadinessState.MISSING_TIMESHEET, PayrollReadinessResponsibility.EMPLOYEE_ACTION_REQUIRED,
                "Missing timesheet", false, null);

        when(sources.payrollReadinessPage(eq(admin), eq(null), eq("Zara Patel"), eq(null), eq(null), eq(0), eq(100)))
                .thenReturn(new PayrollReadinessResponse(period, summary, List.of(person625), 0, 100, 1, 1, 0));
        when(sources.payrollReadinessPage(eq(admin), eq(null), eq(0), eq(100)))
                .thenReturn(new PayrollReadinessResponse(period, summary, List.of(), 0, 100, 650, 7, 0));
        when(sources.payrollReadinessPage(eq(admin), eq(null), eq(1), eq(25)))
                .thenReturn(new PayrollReadinessResponse(period, summary, List.of(person625), 1, 25, 650, 26, 0));

        WaviTool payrollTool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> WaviRecordTools.GET_PAYROLL.equals(t.name())).findFirst().orElseThrow();

        // 1. Specific person past employee #500 is found directly!
        WaviToolResult byPerson = payrollTool.execute(admin, payrollTool.schema().validate(Map.of(), TODAY).arguments(),
                new WaviTool.Context(TODAY, "is Zara Patel ready for payroll?",
                        new WaviPersonHandles.Person("emp-625", "Zara Patel")));
        assertThat(byPerson.text()).contains("Zara Patel", "MISSING_TIMESHEET", "employees 650");

        // 2. Page 2 of a 650-person organization fetches directly from the service instead of capping at 500!
        WaviToolResult page2 = payrollTool.execute(admin, payrollTool.schema().validate(Map.of("page", 2), TODAY).arguments(),
                new WaviTool.Context(TODAY, "show page 2 of payroll readiness", null));
        assertThat(page2.text()).contains("Page 2 of 26", "Zara Patel", "total matching people: 650");
    }

    // --- F06: get_audit_history reaches older MongoDB pages via page argument ----------------------------------------

    @Test
    void auditHistoryRequestsRequestedServicePageForOlderEvents() {
        VerifiedMyHrActor admin = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        AuditLogEntryResponse older = new AuditLogEntryResponse(
                "evt-55", LocalDateTime.of(2026, 9, 1, 10, 0),
                AuditActionType.ACCOUNT_UPDATED, "Account updated", AuditEventCategory.ACCOUNT_MANAGEMENT,
                "admin-a1", "Admin", "COMPANY_ADMIN", "USER", "emp-1", "Ravi",
                "Updated", "SUCCESS", null, null, null, null);
        when(sources.auditHistory(eq(admin), any()))
                .thenReturn(new AuditHistoryResponse(List.of(older), 1, 40, 120L, 3, List.of(), List.of()));

        WaviTool auditTool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> WaviRecordTools.GET_AUDIT_HISTORY.equals(t.name())).findFirst().orElseThrow();
        WaviToolResult page2 = auditTool.execute(admin, auditTool.schema().validate(Map.of("page", 2), TODAY).arguments(),
                new WaviTool.Context(TODAY, "show older audit events", null));

        ArgumentCaptor<AuditQueryService.AuditHistoryQuery> captor = ArgumentCaptor.forClass(AuditQueryService.AuditHistoryQuery.class);
        verify(sources).auditHistory(eq(admin), captor.capture());
        assertThat(captor.getValue().page()).isEqualTo(1);
        assertThat(captor.getValue().size()).isEqualTo(WaviRecordTools.AUDIT_DISPLAY_PAGE);
        assertThat(page2.text()).contains("showing page 2 of 3", "2026-09-01", "call get_audit_history with page 3");
    }

    // --- F07: Generic server-side groupBy computes complete totals over large datasets -------------------------------

    @Test
    void peopleGroupByComputesCompleteCountsAcrossAll120MatchingPeopleEvenWhenRowsPaginate() {
        VerifiedMyHrActor admin = TestActors.actor("admin-a1", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        List<EmployeeSummaryResponse> people = new ArrayList<>();
        for (int i = 1; i <= 120; i++) {
            String title = i <= 70 ? "Software Engineer" : i <= 105 ? "QA Analyst" : "Product Manager";
            people.add(new EmployeeSummaryResponse("emp-" + i, "E" + i, "Worker " + i, "EMPLOYEE",
                    "w" + i + "@co.test", null, title, EmploymentType.FULL_TIME,
                    LocalDate.of(2024, 1, 1), "Admin", AccountStatus.ACTIVE));
        }
        when(sources.people(admin)).thenReturn(people);
        when(sources.ownProfile(admin)).thenReturn(null);

        WaviTool peopleTool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> WaviRecordTools.GET_PEOPLE.equals(t.name())).findFirst().orElseThrow();
        WaviToolResult result = peopleTool.execute(admin, peopleTool.schema().validate(Map.of("groupBy", "DESIGNATION"), TODAY).arguments(),
                new WaviTool.Context(TODAY, "count employees by designation", null));

        assertThat(result.evidence().completeness()).isEqualTo(WaviToolResult.Completeness.INCOMPLETE);
        assertThat(result.text()).contains(
                "Grouped by designation (all 120 matching records):",
                "- Software Engineer: 70",
                "- QA Analyst: 35",
                "- Product Manager: 15");
    }

    // --- F09: Signatory-only Company Admin approval ownership --------------------------------------------------------

    @Test
    void nonSignatoryCompanyAdminDoesNotCountSignatoryOnlyApprovalAsWaitingOnThem() {
        VerifiedMyHrActor nonSignatoryAdmin = TestActors.actor("admin-2", WaviEvaluationWorld.ORG, UserRole.COMPANY_ADMIN);
        DocumentRequestResponse offerReq = new DocumentRequestResponse(
                "req-sig-1",
                WaviEvaluationWorld.EMPLOYEE.userId(), "emp1", "e@co.test", null, null, null, null,
                WaviEvaluationWorld.EMPLOYEE.name(), UserRole.EMPLOYEE,
                WaviEvaluationWorld.HR.userId(), "hr1", WaviEvaluationWorld.HR.name(), UserRole.HR,
                RequestedDocumentType.OFFER_LETTER, "Offer Letter", List.of(), null,
                "Employment", "HIGH", "TO_MANAGER", List.of(), List.of(),
                LocalDate.of(2026, 11, 10), DocumentRequestStatus.SUBMITTED,
                null, null, null, null, null, null,
                LocalDateTime.of(2026, 11, 1, 9, 0), null, null, null, false);
        OfferLetterApprovalResponse nonApprovable = new OfferLetterApprovalResponse(
                "req-sig-1", "PENDING_APPROVAL", WaviEvaluationWorld.EMPLOYEE.name(), "Engineer",
                "FULL_TIME", "W2", "2026-12-01", "2026-11-01", null, null, null,
                WaviEvaluationWorld.HR.userId(), WaviEvaluationWorld.HR.name(),
                LocalDateTime.of(2026, 11, 2, 10, 0), null, null, null, null, null,
                false, false, false,
                "OFFER_LETTER", "Offer Letter", null, null, true, "Primary Signatory");

        Map<String, OfferLetterApprovalResponse> approvals = Map.of("req-sig-1", nonApprovable);
        assertThat(WaviRecordTools.documentWaiter(nonSignatoryAdmin, offerReq, approvals))
                .isEqualTo(WaviRecordTools.Waiter.OTHER);

        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.documentRequests(nonSignatoryAdmin)).thenReturn(List.of(offerReq));
        when(sources.offerLetterApprovals(nonSignatoryAdmin))
                .thenReturn(new OfferLetterApprovalListResponse(1L, 0L, 0L, List.of(nonApprovable)));

        WaviTool docTool = WaviRecordTools.catalog(sources).stream()
                .filter(t -> WaviRecordTools.GET_DOCUMENT_REQUESTS.equals(t.name())).findFirst().orElseThrow();
        WaviToolResult waitingOnMe = docTool.execute(nonSignatoryAdmin, docTool.schema().validate(Map.of("waitingOn", "ME"), TODAY).arguments(),
                new WaviTool.Context(TODAY, "what approvals are waiting on me?", null));
        assertThat(waitingOnMe.text()).contains("Document requests you can see that match: 0");

        WaviToolResult all = docTool.execute(nonSignatoryAdmin, docTool.schema().validate(Map.of(), TODAY).arguments(),
                new WaviTool.Context(TODAY, "show all document requests", null));
        assertThat(all.text()).contains("Approvable by you: 0", "the signatory Company Admin");
    }

    // --- F11: Natural answers WITHOUT "Basis:" header are verified via server-managed read binding -------------------

    @Test
    void groundedAnswerWithoutBasisLineIsAcceptedWhileHallucinatedFigureWithoutBasisIsRejected() {
        // 1. A natural answer without "Basis: R1" that states no value of the read: bound by the server to the turn's
        // reads, its meaning is reviewed (a read alone is never support), and it stands when the review supports it.
        RawScript grounded = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Your latest timesheet is recorded in Waypoint."));
        grounded.reviewVerdict = "RECORD_SUPPORTED";
        var worldOk = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, grounded);
        var okHistory = StampedHistory.asked(worldOk.service, worldOk.actor, List.of(), "What is my timesheet status?");
        assertThat(okHistory.getLast().content()).isEqualTo("Your latest timesheet is recorded in Waypoint.");
        assertThat(grounded.calls.get()).isEqualTo(2);

        // ...and the same unreferenced claim is not accepted when the review does not find it supported.
        RawScript unsupported = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Your latest timesheet is recorded in Waypoint."));
        unsupported.reviewVerdict = "UNSUPPORTED";
        var worldNo = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, unsupported);
        var noHistory = StampedHistory.asked(worldNo.service, worldNo.actor, List.of(), "What is my timesheet status?");
        assertThat(noHistory.getLast().content()).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);

        // 2. Hallucinated figure without "Basis: R1" -> STILL REJECTED!
        RawScript hallucinated = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("You have 999 timesheets approved."));
        var worldBad = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, hallucinated);
        var badHistory = StampedHistory.asked(worldBad.service, worldBad.actor, List.of(), "How many timesheets do I have?");
        assertThat(badHistory.getLast().content()).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO).doesNotContain("999");
    }

    @Test
    void partialListPresentedAsUnqualifiedListTriggersSemanticCompletenessReview() {
        List<EmployeeSummaryResponse> many = new ArrayList<>();
        for (int i = 1; i <= 150; i++) {
            many.add(new EmployeeSummaryResponse("emp-p" + i, null, "Member Number" + i, "EMPLOYEE",
                    null, null, "Engineer", EmploymentType.FULL_TIME,
                    LocalDate.of(2024, 1, 1), WaviEvaluationWorld.HR.name(), AccountStatus.ACTIVE));
        }
        RawScript unqualified = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("Here are the people on your team:\n- [P2]\n- [P3]"));
        unqualified.reviewVerdict = "UNSUPPORTED";
        var world = worldWithRawAgent(WaviEvaluationWorld.HR, unqualified);
        when(world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(many);

        var history = StampedHistory.asked(world.service, world.actor, List.of(), "List everyone on my team");
        assertThat(history.getLast().content()).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
    }

    // --- F12: Full 2,000-char accepted question reaches Claude without silent 1,000-char truncation ------------------

    @Test
    void longAcceptedQuestionOver1000CharsIsNotSilentlyTruncated() {
        String sentinel = "SENTINEL_CONTEXT_AT_END_OF_LONG_QUESTION";
        String longQuestion = "Please check my timesheets. " + "Additional work context detail. ".repeat(45) + sentinel;
        assertThat(longQuestion.length()).isGreaterThan(1_200).isLessThan(2_000);

        RawScript script = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Checked your timesheets."));
        var world = worldWithRawAgent(WaviEvaluationWorld.EMPLOYEE, script);
        StampedHistory.asked(world.service, world.actor, List.of(), longQuestion);
        assertThat(script.sent.toString()).contains(sentinel);
    }

    // --- F13: Encrypted shared dialogue store preserves continuity across restarts and invalidates on scope change ---

    @Test
    void sharedMongoDialogueStorePreservesMinimizedContinuityAcrossRestartAndDropsOnScopeChange() {
        Map<String, Document> store = new ConcurrentHashMap<>();
        MongoOperations mongo = mock(MongoOperations.class);
        when(mongo.findById(anyString(), eq(Document.class), eq(WaviMongoDialogueStore.COLLECTION)))
                .thenAnswer(inv -> store.get(inv.getArgument(0, String.class)));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class),
                eq(Document.class), eq(WaviMongoDialogueStore.COLLECTION)))
                .thenAnswer(inv -> {
                    Query q = inv.getArgument(0);
                    String id = String.valueOf(q.getQueryObject().get("_id"));
                    Document existing = store.get(id);
                    if (existing == null) return null;
                    Document set = (Document) inv.getArgument(1, UpdateDefinition.class).getUpdateObject().get("$set");
                    Document updated = new Document(existing);
                    updated.putAll(set);
                    store.put(id, updated);
                    return updated;
                });
        when(mongo.insert(any(Document.class), eq(WaviMongoDialogueStore.COLLECTION)))
                .thenAnswer(inv -> {
                    Document doc = inv.getArgument(0);
                    store.put(doc.getString("_id"), doc);
                    return doc;
                });

        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 7);
        var sharedProvenance = new MyHrChatHistoryProvenance(Duration.ofHours(3),
                Clock.fixed(WaviEvaluationWorld.NOW, ZoneOffset.UTC), key);
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        var sharedStore = new WaviMongoDialogueStore(mongo, sharedProvenance, Duration.ofHours(3));
        world.service.configureSharedDialogueStore(sharedStore);
        world.service.useWavyAiAuthorization(APPROVED);

        RawScript turn1 = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("Your manager is [P2]."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(turn1, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.fixed(Instant.parse("2026-11-05T12:00:00Z"), ZoneOffset.UTC)));
        var history = StampedHistory.asked(world.service, world.actor, List.of(), "Who is my manager?");
        assertThat(store).hasSize(1);

        // Simulate a backend restart: brand new WaviAgentLoop with an empty in-memory handleRegistry!
        RawScript turn2 = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of())
                : say("Your timesheets are up to date."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(turn2, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.fixed(Instant.parse("2026-11-05T12:05:00Z"), ZoneOffset.UTC)));
        StampedHistory.asked(world.service, world.actor, history, "And my timesheets?");

        // Continuity survived restart without EARLIER_ANSWER_NOT_AVAILABLE!
        assertThat(turn2.sent.toString())
                .contains("Your manager is [P2].")
                .doesNotContain(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);

        // Now simulate a permission/scope change (granting delegated access) before Turn 3 on a fresh instance:
        // stale exchange with old scope is NOT replayed!
        var access = mock(OrganizationAccessService.class);
        WavyAccessReader accessReader = mock(WavyAccessReader.class);
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(Set.of(OrganizationAccessService.Permission.DIRECTORY_VIEW));
        when(accessReader.delegatedHandlePeople(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new OrganizationAccessService.EmployeeOption("emp-new-9", "Elena Gomez", "eg001", UserRole.EMPLOYEE)));
        world.service.useOrganizationAccessService(access);
        world.service.useWavyReaders(accessReader, null);

        RawScript turn3 = new RawScript(call -> call == 1
                ? use(WaviRecordTools.GET_PEOPLE, Map.of())
                : say("Updated people view."));
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(turn3, APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.fixed(Instant.parse("2026-11-05T12:10:00Z"), ZoneOffset.UTC)));
        StampedHistory.asked(world.service, world.actor, history, "Check again after grant change");
        assertThat(turn3.sent.toString()).contains(WaviAgentLoop.EARLIER_ANSWER_NOT_AVAILABLE);
    }

    // --- F14: Workflow guide parity for new fields, promote-to-HR, HR-to-HR reporting, and delegated access ----------

    @Test
    void workflowGuideMatchesCurrentWaypointRulesForProfileFieldsPromoteHrReportingAndDelegatedAccess() {
        String profileEmp = WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.PROFILE_CHANGE, UserRole.EMPLOYEE);
        assertThat(profileEmp)
                .contains("designation", "employment type", "start date")
                .doesNotContain("Designation can't be requested");

        String empAccountAdmin = WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.EMPLOYEE_ACCOUNT, UserRole.COMPANY_ADMIN);
        assertThat(empAccountAdmin)
                .contains("Promote to HR", "an employee or HR user can report to an HR user or a Company Admin")
                .doesNotContain("an HR user only to a Company Admin");

        String delegatedAdmin = WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.DELEGATED_ACCESS, UserRole.COMPANY_ADMIN);
        assertThat(delegatedAdmin).contains("Organization access", "Assigned employees", "Selected employees", "Entire organization");

        String delegatedEmp = WaviWorkflowGuide.guidance(WaviWorkflowGuide.Topic.DELEGATED_ACCESS, UserRole.EMPLOYEE);
        assertThat(delegatedEmp).contains("Delegated Access", "Employee directory", "Employee documents", "Timesheets");
    }
}
