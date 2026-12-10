package com.waypoint.service;

import com.waypoint.entity.ExternalProcessingApproval;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.ChunkAccessLevel;
import com.waypoint.enums.ExternalAiProvider;
import com.waypoint.enums.ExternalProcessingApprovalScope;
import com.waypoint.enums.ExternalProcessingApprovalStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.exception.UnauthorizedException;
import com.waypoint.repository.ExternalProcessingApprovalRepository;
import com.waypoint.repository.KnowledgeDocumentRepository;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Wavy AI availability without any Company Admin activation step. External processing is authorized centrally in
 * {@code waypoint.myhr.agent.approved-organization-ids} (explicit ids, or {@code *} for every organization, existing and
 * new). Nothing configured means nothing is permitted - a missing record is never permission. An organization's
 * recorded opt-out still wins, unreadable decisions fail closed, and person names, policy approvals and timesheet
 * scanning stay separate decisions. An in-memory list stands in for MongoDB; no database is touched.
 */
class WavyAiEnablementTest {

    private static final String ORG_A = "org-wavy-a";
    private static final String ORG_B = "org-wavy-b";
    private static final String ORG_NEW = "org-created-after-deployment";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 9, 0);
    private static final String REFERENCE = "Board decision 2026-12";
    private static final List<UserRole> WAVY_ROLES = List.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);

    private final ExternalProcessingApprovalRepository repository = mock(ExternalProcessingApprovalRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final List<ExternalProcessingApproval> stored = new ArrayList<>();
    private final VerifiedMyHrActor adminA = TestActors.companyAdmin("admin-a", ORG_A);
    private final VerifiedMyHrActor adminB = TestActors.companyAdmin("admin-b", ORG_B);
    private final VerifiedMyHrActor hrA = TestActors.hr("hr-a", ORG_A);
    private final VerifiedMyHrActor employeeA = TestActors.actor("employee-a", ORG_A, UserRole.EMPLOYEE);
    private ExternalProcessingApprovalService service;
    /** Nothing configured centrally (the default). */
    private ExternalRecordProcessingAuthorization authorization;
    /** Centralized authorization for every organization ({@code *}). */
    private ExternalRecordProcessingAuthorization everyOrganization;

    @BeforeEach
    void setUp() {
        service = new ExternalProcessingApprovalService(repository, mock(KnowledgeDocumentRepository.class), audit,
                Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC), true, false);
        authorization = new ExternalRecordProcessingAuthorization.Configured("", "", repository);
        everyOrganization = new ExternalRecordProcessingAuthorization.Configured("*", "", repository);
        when(repository.save(any())).thenAnswer(invocation -> {
            ExternalProcessingApproval record = invocation.getArgument(0);
            if (record.getId() == null) {
                record.setId("approval-" + (stored.size() + 1));
                stored.add(record);
            }
            return record;
        });
        when(repository.findByOrganizationIdAndProviderAndStatus(anyString(), any(), any())).thenAnswer(invocation ->
                stored.stream().filter(record -> record.getOrganizationId().equals(invocation.getArgument(0))
                        && record.getProvider() == invocation.getArgument(1)
                        && record.getStatus() == invocation.getArgument(2)).toList());
        when(repository.findByOrganizationIdOrderByApprovedAtDesc(anyString())).thenAnswer(invocation ->
                stored.stream().filter(record -> record.getOrganizationId().equals(invocation.getArgument(0))).toList());
    }

    /** An ACTIVE decision recorded before activation was removed (an organization that had enabled Wavy AI). */
    private void recordEarlierEnablement(String organizationId) {
        repository.save(ExternalProcessingApproval.builder()
                .organizationId(organizationId)
                .provider(ExternalAiProvider.ANTHROPIC_CLAUDE)
                .scope(ExternalProcessingApprovalScope.EMPLOYEE_RECORDS)
                .status(ExternalProcessingApprovalStatus.ACTIVE)
                .approvalReference(REFERENCE)
                .approvedByUserId("admin-earlier")
                .approvedAt(NOW.minusDays(1))
                .build());
    }

    @Test
    void thereIsNoActivationStep() {
        assertThat(java.util.Arrays.stream(ExternalProcessingApprovalService.class.getMethods())
                .map(java.lang.reflect.Method::getName)).doesNotContain("enableWavyAi");
        assertThat(java.util.Arrays.stream(com.waypoint.controller.WavyAiSettingsController.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName)).doesNotContain("enable");
    }

    @Test
    void nothingIsPermittedWhenCentralAuthorizationIsNotEstablished() {
        assertThat(service.status(adminA).wavyAiEnabled()).isFalse();
        for (UserRole role : UserRole.values()) {
            assertThat(authorization.permits(ORG_A, role)).isFalse();
            assertThat(authorization.permits(ORG_NEW, role)).isFalse();
        }
        assertThat(new ExternalRecordProcessingAuthorization.Configured(null, null, repository)
                .permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(new ExternalRecordProcessingAuthorization.Configured(" , ", "", repository)
                .permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(ExternalRecordProcessingAuthorization.DENY_ALL.permits(ORG_A, UserRole.COMPANY_ADMIN)).isFalse();
    }

    @Test
    void centralAuthorizationCoversExistingAndNewOrganizationsForEveryWavyRoleWithoutAnyForm() {
        assertThat(stored).as("no approval record exists").isEmpty();
        for (String organization : List.of(ORG_A, ORG_B, ORG_NEW)) {
            for (UserRole role : WAVY_ROLES) {
                assertThat(everyOrganization.permits(organization, role)).as(organization + " " + role).isTrue();
            }
        }
        assertThat(everyOrganization.permits(null, UserRole.EMPLOYEE)).isFalse();
        assertThat(everyOrganization.permits(ORG_A, null)).isFalse();
        assertThat(stored).as("nothing is written to grant access").isEmpty();

        // An explicit list covers exactly the listed organizations.
        var listed = new ExternalRecordProcessingAuthorization.Configured(ORG_B, "", repository);
        assertThat(listed.permits(ORG_B, UserRole.EMPLOYEE)).isTrue();
        assertThat(listed.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(listed.permits(ORG_NEW, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void anEarlierRecordedEnablementBehavesLikeANewOrganization() {
        recordEarlierEnablement(ORG_A);
        for (UserRole role : WAVY_ROLES) {
            assertThat(everyOrganization.permits(ORG_A, role)).isTrue();
            assertThat(everyOrganization.permits(ORG_NEW, role)).isTrue();
        }
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).as("recorded decisions are still honoured").isTrue();
        assertThat(authorization.permits(ORG_NEW, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void anOrganizationCanStillOptOutAndItBeatsCentralAuthorization() {
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();

        service.disableWavyAi(adminA, "We do not want chat");

        assertThat(stored).hasSize(1);
        assertThat(stored.get(0).getStatus()).isEqualTo(ExternalProcessingApprovalStatus.REVOKED);
        assertThat(stored.get(0).getScope()).isEqualTo(ExternalProcessingApprovalScope.EMPLOYEE_RECORDS);
        assertThat(stored.get(0).getOrganizationId()).isEqualTo(ORG_A);
        assertThat(stored.get(0).getRevokedByUserId()).isEqualTo("admin-a");
        for (UserRole role : UserRole.values()) assertThat(everyOrganization.permits(ORG_A, role)).isFalse();
        assertThat(everyOrganization.permits(ORG_B, UserRole.EMPLOYEE)).as("only that organization").isTrue();
        assertThat(service.wavyAiStatus(adminA).enabled()).isFalse();
        org.mockito.Mockito.verify(audit).record(org.mockito.ArgumentMatchers.argThat(
                event -> event.getActionType() == AuditActionType.EXTERNAL_AI_PROCESSING_REVOKED));
        assertThatThrownBy(() -> service.disableWavyAi(adminA, "Again"))
                .hasMessage(ExternalProcessingApprovalService.WAVY_AI_NOT_ENABLED);
        assertThat(stored).hasSize(1);
    }

    @Test
    void disablingAnEarlierEnablementKeepsTheAuditedHistory() {
        recordEarlierEnablement(ORG_A);
        service.disableWavyAi(adminA, "Pausing the pilot");

        assertThat(stored).hasSize(1);
        assertThat(stored.get(0).getStatus()).isEqualTo(ExternalProcessingApprovalStatus.REVOKED);
        assertThat(stored.get(0).getRevokedByUserId()).isEqualTo("admin-a");
        assertThat(service.status(adminA).wavyAiEnabled()).isFalse();
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        org.mockito.Mockito.verify(audit).record(org.mockito.ArgumentMatchers.argThat(
                event -> event.getActionType() == AuditActionType.EXTERNAL_AI_PROCESSING_REVOKED));
    }

    @Test
    void employeeAndHrCannotChangeIt() {
        for (VerifiedMyHrActor notAdmin : List.of(hrA, employeeA)) {
            assertThatThrownBy(() -> service.disableWavyAi(notAdmin, "Turn it off")).isInstanceOf(ForbiddenException.class);
        }
        assertThatThrownBy(() -> service.disableWavyAi(null, "Turn it off")).isInstanceOf(UnauthorizedException.class);
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        assertThat(stored).isEmpty();
    }

    @Test
    void oneOrganizationsDecisionNeverAffectsAnother() {
        recordEarlierEnablement(ORG_A);

        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        for (UserRole role : UserRole.values()) assertThat(authorization.permits(ORG_B, role)).isFalse();
        assertThat(service.status(adminB).wavyAiEnabled()).isFalse();
        // Org B's admin only ever acts on their own organization: their opt-out never touches org A.
        service.disableWavyAi(adminB, "Not for us");
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        assertThat(everyOrganization.permits(ORG_B, UserRole.EMPLOYEE)).isFalse();

        // A record that is mislabelled with another organization is never trusted for this one.
        when(repository.findByOrganizationIdOrderByApprovedAtDesc(anyString())).thenReturn(List.copyOf(stored));
        assertThat(authorization.permits(ORG_NEW, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void revocationIsEnforcedOnTheVeryNextCheck() {
        recordEarlierEnablement(ORG_A);
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        service.disableWavyAi(adminA, "Stop now");
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void failsClosedWhenApprovalsCannotBeRead() {
        when(repository.findByOrganizationIdOrderByApprovedAtDesc(anyString()))
                .thenThrow(new IllegalStateException("database unavailable"));
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        // Even central authorization is refused while the organization's recorded opt-out cannot be checked.
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(new ExternalRecordProcessingAuthorization.Configured(ORG_A, "", repository)
                .permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void wavyAiIsSeparateFromPolicyApprovalsNamesAndScanning() {
        // A policy approval does not authorize Wavy AI ...
        service.approveOrganization(adminA, ExternalAiProvider.ANTHROPIC_CLAUDE, Set.of(ChunkAccessLevel.COMPANY_WIDE),
                REFERENCE, true);
        assertThat(authorization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(service.status(adminA).wavyAiEnabled()).isFalse();

        // ... and central Wavy authorization does not approve policies, names or timesheet scanning.
        service.revokeOrganization(adminA, ExternalAiProvider.ANTHROPIC_CLAUDE, "Policy pilot over");
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isTrue();
        assertThat(service.status(adminA).claudeApprovedForCompanyWide()).isFalse();
        assertThat(everyOrganization.permitsPersonNames(ORG_A, UserRole.HR)).isFalse();
        assertThat(new ExternalRecordProcessingAuthorization.Configured("*", "*", repository)
                .permitsPersonNames(ORG_A, UserRole.HR)).as("* never grants person names").isFalse();
        assertThat(new ExternalRecordProcessingAuthorization.Configured("").permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
        assertThat(new ExternalRecordProcessingAuthorization.Configured("*").permits(ORG_A, UserRole.EMPLOYEE))
                .as("timesheet scanning's list never honours *").isFalse();

        // Opting out of Wavy AI leaves policies alone.
        service.approveOrganization(adminA, ExternalAiProvider.ANTHROPIC_CLAUDE, Set.of(ChunkAccessLevel.COMPANY_WIDE),
                REFERENCE, true);
        service.disableWavyAi(adminA, "Pausing chat only");
        assertThat(service.status(adminA).claudeApprovedForCompanyWide()).isTrue();
        assertThat(everyOrganization.permits(ORG_A, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void aRecordedOptOutOverridesTheStaticAllowListImmediately() {
        var listed = new ExternalRecordProcessingAuthorization.Configured(ORG_A, ORG_A, repository);
        assertThat(listed.permits(ORG_A, UserRole.EMPLOYEE)).as("no decision recorded: the list applies").isTrue();
        assertThat(listed.permitsPersonNames(ORG_A, UserRole.HR)).isTrue();

        service.disableWavyAi(adminA, "Stop now");

        assertThat(listed.permits(ORG_A, UserRole.EMPLOYEE)).as("the opt-out beats the list").isFalse();
        assertThat(listed.permitsPersonNames(ORG_A, UserRole.HR)).as("names stop too").isFalse();
    }

    @Test
    void onlyTheCompanyAdminReadsTheWavyAiStatus() {
        recordEarlierEnablement(ORG_A);
        service.approveOrganization(adminA, ExternalAiProvider.ANTHROPIC_CLAUDE, Set.of(ChunkAccessLevel.COMPANY_WIDE),
                REFERENCE, true);
        var status = service.wavyAiStatus(adminA);
        assertThat(status.enabled()).isTrue();
        assertThat(status.history()).hasSize(1)
                .allMatch(record -> record.scope() == ExternalProcessingApprovalScope.EMPLOYEE_RECORDS);
        assertThat(service.wavyAiStatus(adminB).enabled()).isFalse();
        for (VerifiedMyHrActor notAdmin : List.of(hrA, employeeA)) {
            assertThatThrownBy(() -> service.wavyAiStatus(notAdmin)).isInstanceOf(ForbiddenException.class);
        }
    }

    // --- The Spring-configured agent: central authorization from properties, global switch -------------------------

    private org.springframework.boot.test.context.runner.ApplicationContextRunner agentContext(int[] modelCalls) {
        return new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withInitializer(context -> {
                    context.getBeanFactory().setConversionService(
                            org.springframework.boot.convert.ApplicationConversionService.getSharedInstance());
                    ClaudeChatClient model = mock(ClaudeChatClient.class);
                    String text = "Here is what I found.";
                    when(model.converse(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean(),
                            org.mockito.ArgumentMatchers.anyInt())).thenAnswer(invocation -> {
                        modelCalls[0]++;
                        return new ClaudeChatClient.ToolTurn(text, List.of(),
                                List.of(Map.of("type", "text", "text", text)), ClaudeChatClient.RouteUsage.NONE,
                                "scripted");
                    });
                    context.getBeanFactory().registerSingleton("claudeChatClient", model);
                    context.getBeanFactory().registerSingleton("externalProcessingApprovalRepository", repository);
                })
                .withUserConfiguration(WaviAgentLoop.class, ExternalRecordProcessingAuthorization.Configured.class);
    }

    private static String reason(WaviAgentLoop loop, WaviEvaluationWorld world) {
        return loop.run(world.actor, "who is waiting on me?", List.of(), null, java.time.LocalDate.of(2026, 12, 3),
                world.service.toolLayer()).reason();
    }

    @Test
    void withCentralAuthorizationTheAgentRunsWithoutAnyRecordAndAnOptOutStopsIt() {
        int[] calls = {0};
        agentContext(calls).withPropertyValues("waypoint.myhr.agent.enabled=true",
                "waypoint.myhr.agent.approved-organization-ids=*").run(context -> {
            WaviAgentLoop loop = context.getBean(WaviAgentLoop.class);
            var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, new WaviEvaluationWorld.Options());
            world.service.useAgentLoop(loop);
            VerifiedMyHrActor admin = TestActors.companyAdmin("admin-world", world.actor.organizationId());

            assertThat(reason(loop, world)).as("no form, no record: the agent proceeds").isNotEqualTo("not-authorized");
            assertThat(calls[0]).isPositive();
            assertThat(context.getBean(ExternalRecordProcessingAuthorization.class)
                    .permitsPersonNames(world.actor.organizationId(), UserRole.HR)).as("names stay separate").isFalse();
            service.disableWavyAi(admin, "Stop now");
            int beforeOptOutCheck = calls[0];
            assertThat(reason(loop, world)).as("opted out: refused on the next request").isEqualTo("not-authorized");
            assertThat(calls[0]).isEqualTo(beforeOptOutCheck);
        });
    }

    @Test
    void withoutCentralAuthorizationTheAgentNeverReachesClaude() {
        int[] calls = {0};
        agentContext(calls).withPropertyValues("waypoint.myhr.agent.enabled=true").run(context -> {
            WaviAgentLoop loop = context.getBean(WaviAgentLoop.class);
            var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
            world.service.useAgentLoop(loop);
            assertThat(reason(loop, world)).isEqualTo("not-authorized");
            assertThat(calls[0]).isZero();
        });
    }

    @Test
    void theGlobalSwitchStillTurnsWavyOffEvenWithCentralAuthorization() {
        int[] calls = {0};
        agentContext(calls).withPropertyValues("waypoint.myhr.agent.enabled=false",
                "waypoint.myhr.agent.approved-organization-ids=*").run(context -> {
            WaviAgentLoop loop = context.getBean(WaviAgentLoop.class);
            var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, new WaviEvaluationWorld.Options());
            world.service.useAgentLoop(loop);
            assertThat(reason(loop, world)).isEqualTo("disabled");
            assertThat(calls[0]).isZero();
        });
    }

    // --- Integrated: the chat service consults the decision on every request -----------------------------------------

    private static final class Recorder implements ClaudeChatClient.ToolConversation {
        int calls;

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            calls++;
            String text = "Here is what I found.";
            return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    private static final String QUESTION = "How many hours did I log last week?";

    @Test
    void everyWavyRoleChatsWithoutActivationAndAnOptOutStopsClaudeOnTheNextRequest() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.EMPLOYEE)) {
            stored.clear();
            var options = new WaviEvaluationWorld.Options();
            options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
            var world = new WaviEvaluationWorld(person, options);
            VerifiedMyHrActor admin = TestActors.companyAdmin("admin-world", world.actor.organizationId());
            Recorder model = new Recorder();
            world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), everyOrganization,
                    WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
            world.service.useWavyAiAuthorization(everyOrganization);

            String answer = world.service.chat(world.actor, QUESTION, List.of(), StampedHistory.SESSION).message();
            int afterFirst = model.calls;
            assertThat(afterFirst).as(person.role() + ": no activation, the agent runs").isPositive();
            assertThat(answer).as(person.role().toString()).isNotEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);

            service.disableWavyAi(admin, "Stop now");
            String refused = world.service.chat(world.actor, QUESTION, List.of(), StampedHistory.SESSION).message();
            assertThat(model.calls).as(person.role() + ": opted out, no further Claude call").isEqualTo(afterFirst);
            assertThat(refused).isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        }
    }

    @Test
    void withoutCentralAuthorizationChatNeverReachesClaude() {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options);
        Recorder model = new Recorder();
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), authorization,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        world.service.useWavyAiAuthorization(authorization);

        String answer = world.service.chat(world.actor, QUESTION, List.of(), StampedHistory.SESSION).message();
        assertThat(model.calls).isZero();
        assertThat(answer).isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
    }
}
