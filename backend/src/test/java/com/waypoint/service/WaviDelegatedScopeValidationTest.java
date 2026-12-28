package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.service.OrganizationAccessService.Grant;
import com.waypoint.service.OrganizationAccessService.Permission;
import com.waypoint.service.OrganizationAccessService.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Delegated Access scopes (ASSIGNED, SELECTED, ORGANIZATION) for the chatbot, OFFLINE.
 *
 * <p>Part A runs the real OrganizationAccessService (the one authority every page and Wavy use): what population each
 * scope resolves to, and that every grant change - added, re-scoped, re-selected, reassigned or revoked - changes the
 * access fingerprint Wavy uses to drop a conversation's remembered conclusions.
 *
 * <p>Part B runs the active chat path: each scope's grant is read afresh on every request, its data appears only while
 * granted, it never adds a capability Delegated Access does not confer, and every tool the delegated-access note names
 * is one the user is actually offered.
 */
class WaviDelegatedScopeValidationTest {

    // ===== Part A: the authority ======================================================================================

    private static final String ORG = "org";
    private static final String STAFF_ID = "staff";

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final MyHrAuthenticatedUserService authentication = mock(MyHrAuthenticatedUserService.class);
    private final ReportingAssignmentRepository assignments = mock(ReportingAssignmentRepository.class);
    private final OrganizationAccessService access = newService();
    private final WavyAccessReader reader = new WavyAccessReader(mongo, authentication, assignments, access);
    private final MyHrAuthenticatedUserService.AuthenticatedMyHrUser staff = actor(UserRole.EMPLOYEE);

    private OrganizationAccessService newService() {
        OrganizationAccessService service = mock(OrganizationAccessService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "mongo", mongo);
        ReflectionTestUtils.setField(service, "authentication", authentication);
        ReflectionTestUtils.setField(service, "assignments", assignments);
        return service;
    }

    private MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor(UserRole role) {
        var actor = mock(MyHrAuthenticatedUserService.AuthenticatedMyHrUser.class);
        when(actor.userId()).thenReturn(STAFF_ID);
        when(actor.organizationId()).thenReturn(ORG);
        when(actor.role()).thenReturn(role);
        return actor;
    }

    private void grants(Map<Permission, Grant> grants) {
        var key = new OrganizationAccessService.Key(ORG, STAFF_ID);
        when(mongo.findById(key, OrganizationAccessService.Policy.class))
                .thenReturn(grants == null ? null : new OrganizationAccessService.Policy(key, 1L, grants, Instant.now(), "admin"));
    }

    private void directReports(String... userIds) {
        List<ReportingAssignment> list = new ArrayList<>();
        for (String id : userIds) {
            list.add(ReportingAssignment.builder().organizationId(ORG).reportingManagerUserId(STAFF_ID).employeeUserId(id)
                    .relationshipType(RelationshipType.PRIMARY_REPORTING_MANAGER).isActive(true).build());
        }
        when(assignments.findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                ORG, STAFF_ID, RelationshipType.PRIMARY_REPORTING_MANAGER)).thenReturn(list);
    }

    @Test
    void eachScopeResolvesToItsOwnPopulationAndNeverToTheGranteeThemself() {
        directReports("emp-a1", "emp-a2", STAFF_ID);
        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.ASSIGNED, Set.of())));
        assertThat(access.scope(staff, Permission.DIRECTORY_VIEW))
                .isEqualTo(new OrganizationAccessService.AccessScope(false, Set.of("emp-a1", "emp-a2")));

        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.SELECTED, Set.of("emp-s1", STAFF_ID))));
        assertThat(access.scope(staff, Permission.DIRECTORY_VIEW))
                .isEqualTo(new OrganizationAccessService.AccessScope(false, Set.of("emp-s1")));

        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.ORGANIZATION, Set.of())));
        var organization = access.scope(staff, Permission.DIRECTORY_VIEW);
        assertThat(organization.organizationWide()).isTrue();
        assertThat(organization.includes("anyone-in-the-organization")).isTrue();

        // A grant for one permission never widens another.
        assertThat(access.scope(staff, Permission.TIMESHEET_VIEW).empty()).isTrue();
        // Revoked (no policy): nothing.
        grants(null);
        assertThat(access.scope(staff, Permission.DIRECTORY_VIEW).empty()).isTrue();
        // Company Admins are not grantees: no delegated scope, whatever is stored.
        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.ORGANIZATION, Set.of())));
        assertThat(access.scope(actor(UserRole.COMPANY_ADMIN), Permission.DIRECTORY_VIEW).empty()).isTrue();
    }

    @Test
    void theDelegatedDirectoryQueryIsLimitedToTheScopeAndOrganizationWideOnlyForOrganization() {
        when(authentication.require(eq(STAFF_ID), anySet(), anyBoolean())).thenReturn(staff);
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenReturn(List.of());
        ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);

        directReports("emp-a1");
        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.ASSIGNED, Set.of())));
        reader.delegatedDirectoryAll(STAFF_ID);
        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.SELECTED, Set.of("emp-s1"))));
        reader.delegatedDirectoryAll(STAFF_ID);
        grants(Map.of(Permission.DIRECTORY_VIEW, new Grant(Scope.ORGANIZATION, Set.of())));
        reader.delegatedDirectoryAll(STAFF_ID);
        verify(mongo, org.mockito.Mockito.times(3)).find(queries.capture(), eq(EmployeeProfile.class));

        List<String> issued = queries.getAllValues().stream().map(query -> query.getQueryObject().toJson()).toList();
        assertThat(issued.get(0)).contains("\"organizationId\": \"org\"").contains("emp-a1").doesNotContain("emp-s1");
        assertThat(issued.get(1)).contains("\"organizationId\": \"org\"").contains("emp-s1").doesNotContain("emp-a1");
        assertThat(issued.get(2)).contains("\"organizationId\": \"org\"").doesNotContain("userId");

        // Revoked: no query at all, nothing returned.
        grants(null);
        assertThat(reader.delegatedDirectoryAll(STAFF_ID)).isEmpty();
    }

    @Test
    void everyGrantChangeAndRevocationChangesTheFingerprintWavyUsesToForgetConclusions() {
        when(authentication.require(eq(STAFF_ID), anySet(), anyBoolean())).thenReturn(staff);
        directReports("emp-a1");
        grants(null);
        Set<String> none = reader.accessFingerprint(STAFF_ID);
        grants(Map.of(Permission.TIMESHEET_VIEW, new Grant(Scope.SELECTED, Set.of("emp-s1"))));
        Set<String> selected = reader.accessFingerprint(STAFF_ID);
        grants(Map.of(Permission.TIMESHEET_VIEW, new Grant(Scope.SELECTED, Set.of("emp-s2"))));
        Set<String> reselected = reader.accessFingerprint(STAFF_ID);
        grants(Map.of(Permission.TIMESHEET_VIEW, new Grant(Scope.ASSIGNED, Set.of())));
        Set<String> assigned = reader.accessFingerprint(STAFF_ID);
        directReports("emp-a1", "emp-a2");
        Set<String> reassigned = reader.accessFingerprint(STAFF_ID);
        grants(Map.of(Permission.TIMESHEET_VIEW, new Grant(Scope.ORGANIZATION, Set.of())));
        Set<String> organization = reader.accessFingerprint(STAFF_ID);
        grants(Map.of(Permission.TIMESHEET_REVIEW, new Grant(Scope.ORGANIZATION, Set.of())));
        Set<String> upgraded = reader.accessFingerprint(STAFF_ID);
        grants(Map.of());
        Set<String> revoked = reader.accessFingerprint(STAFF_ID);

        List<Set<String>> states = List.of(none, selected, reselected, assigned, reassigned, organization, upgraded);
        assertThat(Set.copyOf(states)).as("every grant state is distinguishable").hasSize(states.size());
        assertThat(revoked).isEqualTo(none).containsExactly("grant:NONE");
    }

    // ===== Part B: the active chat path ===============================================================================

    private static final ExternalRecordProcessingAuthorization APPROVED = new ExternalRecordProcessingAuthorization() {
        @Override public boolean permits(String organization, UserRole role) { return true; }
        @Override public boolean permitsPersonNames(String organization, UserRole role) { return false; }
    };

    /** A scripted model that records the system prompt, the tools offered and the tool results it received. */
    private static final class Model implements ClaudeChatClient.ToolConversation {
        final List<String> systems = new ArrayList<>();
        final List<List<String>> offered = new ArrayList<>();
        final StringBuilder sent = new StringBuilder();
        final AtomicInteger calls = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> script;

        Model(Function<Integer, ClaudeChatClient.ToolTurn> script) {
            this.script = script;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) return say("CONVERSATION");
            systems.add(system);
            offered.add(tools.stream().map(ClaudeChatClient.ToolDefinition::name).toList());
            sent.append(messages);
            return script.apply(calls.incrementAndGet());
        }
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_1", name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_1", "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static final TimesheetResponse DELEGATED_SHEET = new TimesheetResponse("ts-del", "emp-del", "E-DEL",
            "Vikram Rao", UserRole.EMPLOYEE, "hr-other", "hr2", "Other Manager", LocalDate.of(2026, 10, 26),
            LocalDate.of(2026, 11, 1), List.of(new TimesheetEntryResponse(LocalDate.of(2026, 10, 26), "MONDAY",
            new BigDecimal("37"), TimesheetEntryType.WORK, null)), new BigDecimal("37"), List.of(),
            TimesheetStatus.SUBMITTED, LocalDateTime.of(2026, 11, 2, 9, 0), LocalDateTime.of(2026, 11, 1, 9, 0),
            LocalDateTime.of(2026, 11, 2, 9, 0), null, null, null, null);

    private static WavyAccessReader.PolicySummary summary(String userId, UserRole role, Map<Permission, Grant> grants) {
        return new WavyAccessReader.PolicySummary(userId, null, null, role, grants, Map.of(), null, null, null);
    }

    private static Model ask(WaviEvaluationWorld world, String question, Function<Integer, ClaudeChatClient.ToolTurn> script) {
        Model model = new Model(script);
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION);
        return model;
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    void eachScopesGrantIsReadAfreshAndItsDataDisappearsWhenRevoked(Scope scope) {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
            var service = mock(OrganizationAccessService.class);
            WavyAccessReader serviceReader = mock(WavyAccessReader.class);
            world.service.useOrganizationAccessService(service);
            world.service.useWavyReaders(serviceReader, null);
            Grant grant = new Grant(scope, scope == Scope.SELECTED ? Set.of("emp-del") : Set.of());
            when(service.capabilities(person.userId())).thenReturn(Set.of(Permission.TIMESHEET_VIEW));
            when(serviceReader.ownAccess(person.userId())).thenReturn(summary(person.userId(), person.role(),
                    Map.of(Permission.TIMESHEET_VIEW, grant)));
            when(serviceReader.delegatedHandlePeople(person.userId())).thenReturn(List.of(
                    new OrganizationAccessService.EmployeeOption("emp-del", "Vikram Rao", "vr001", UserRole.EMPLOYEE)));
            // The scope's population is the authority's answer (Part A); Wavy shows exactly what it returns.
            when(world.records.allDelegatedTimesheets(person.userId()))
                    .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(DELEGATED_SHEET, false)));

            Model granted = ask(world, "Show delegated timesheets",
                    call -> call == 1 ? use(WaviRecordTools.GET_TIMESHEETS, Map.of()) : say("Done."));
            assertThat(granted.systems.getFirst()).as(person.role() + " " + scope)
                    .contains("TIMESHEET_VIEW [scope " + scope.name());
            assertThat(granted.sent.toString()).as(person.role() + " " + scope).contains("delegated view only")
                    .doesNotContain("Vikram Rao");

            // Revoked between requests: the next request reads the grants again and shows nothing delegated.
            when(service.capabilities(person.userId())).thenReturn(Set.of());
            when(serviceReader.ownAccess(person.userId())).thenReturn(summary(person.userId(), person.role(), Map.of()));
            when(serviceReader.delegatedHandlePeople(person.userId())).thenReturn(List.of());
            when(world.records.allDelegatedTimesheets(person.userId())).thenReturn(List.of());
            Model revoked = ask(world, "Show delegated timesheets",
                    call -> call == 1 ? use(WaviRecordTools.GET_TIMESHEETS, Map.of()) : say("Done."));
            assertThat(revoked.systems.getFirst()).as(person.role() + " " + scope).doesNotContain("Additional Delegated Access");
            assertThat(revoked.sent.toString()).as(person.role() + " " + scope).doesNotContain("delegated view only");
        }
    }

    @Test
    void organizationWideGrantsOfEveryPermissionAddNoCapabilityDelegatedAccessDoesNotConfer() {
        Map<Permission, Grant> everything = new EnumMap<>(Permission.class);
        for (Permission permission : Permission.values()) everything.put(permission, new Grant(Scope.ORGANIZATION, Set.of()));
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
            var service = mock(OrganizationAccessService.class);
            WavyAccessReader serviceReader = mock(WavyAccessReader.class);
            world.service.useOrganizationAccessService(service);
            world.service.useWavyReaders(serviceReader, null);
            when(service.capabilities(person.userId())).thenReturn(Set.of(Permission.values()));
            when(serviceReader.ownAccess(person.userId())).thenReturn(summary(person.userId(), person.role(), everything));

            Model model = ask(world, "hi", call -> say("Hello."));
            List<String> offered = model.offered.getFirst();
            // Company Admin capabilities stay Company Admin capabilities.
            assertThat(offered).as(person.role().name()).doesNotContain(WaviRecordTools.GET_COMPENSATION,
                    WaviRecordTools.GET_AUDIT_HISTORY, WaviRecordTools.GET_ORGANIZATION_SETTINGS);
            if (person.role() == UserRole.EMPLOYEE) {
                assertThat(offered).doesNotContain(WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT,
                        WaviRecordTools.GET_WORKFORCE_REPORT, WaviRecordTools.GET_TIMESHEET_REPORT);
            }
            // Every tool the delegated-access note points to is one this user is actually offered.
            String system = model.systems.getFirst();
            String note = system.substring(system.indexOf("Additional Delegated Access currently granted"));
            note = note.substring(0, note.indexOf("Use get_organization_access"));
            java.util.regex.Matcher via = java.util.regex.Pattern.compile("via ([a-z_, ]+)\\]").matcher(note);
            int hints = 0;
            while (via.find()) {
                for (String tool : via.group(1).split(",\\s*")) {
                    assertThat(offered).as(person.role() + " note names " + tool).contains(tool.strip());
                    hints++;
                }
            }
            assertThat(hints).isGreaterThanOrEqualTo(Permission.values().length);
        }
    }
}
