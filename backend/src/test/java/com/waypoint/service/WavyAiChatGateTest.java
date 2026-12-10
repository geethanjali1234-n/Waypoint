package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.enums.ChunkAccessLevel;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import com.waypoint.service.KnowledgeRetrievalService.RetrievalResult;
import com.waypoint.service.KnowledgeRetrievalService.RetrievalStatus;
import com.waypoint.service.KnowledgeRetrievalService.RetrievedChunk;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Company Admin's "Enable Wavy AI" decision governs EVERY Claude request a Wavy chat turn can make: the agent,
 * semantic routing, general answers, policy answers and follow-ups. Disabled: nothing is sent and Waypoint's own record
 * answers still work. Enabled: Claude is used for Employee, HR and Company Admin alike. Every model is a mock: no paid
 * call is made and no record leaves the test.
 */
class WavyAiChatGateTest {

    private static final String GENERAL = "Write a polite email reminding my team about the offsite";
    private static final String UNFAMILIAR = "Who is John?";
    private static final String RECORD = "What is my timesheet status?";
    private static final List<WaviEvaluationWorld.Person> ROLES =
            List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN);

    /** A scripted agent model that only counts how often it is asked. */
    private static final class CountingModel implements ClaudeChatClient.ToolConversation {
        int calls;

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            calls++;
            String text = "Here is what I found in Waypoint.";
            return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    /** One conversation world with the router configured and the given decision wired, as Spring wires it. */
    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ExternalRecordProcessingAuthorization decision,
                                             CountingModel agentModel) {
        return world(person, decision, agentModel, true);
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ExternalRecordProcessingAuthorization decision,
                                             CountingModel agentModel, boolean router) {
        var options = new WaviEvaluationWorld.Options();
        if (router) options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.ABSTAIN;
        var world = new WaviEvaluationWorld(person, options);
        world.service.useWavyAiAuthorization(decision);
        if (agentModel != null) {
            world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(agentModel), decision, WaviAgentLoop.Settings.defaults(true),
                    Clock.systemUTC()));
        }
        return world;
    }

    /** Every ClaudeChatClient method that sends a request: answers, cited answers, routing and the agent. */
    private static final java.util.regex.Pattern PAID = java.util.regex.Pattern.compile("chat|chatWithDocuments|route.*|converse");

    /** Counted from the recorded invocations, so no argument (not even a null) can slip past a matcher. */
    private static long paidRequests(ClaudeChatClient claude) {
        return org.mockito.Mockito.mockingDetails(claude).getInvocations().stream()
                .filter(invocation -> PAID.matcher(invocation.getMethod().getName()).matches()).count();
    }

    private static long paidRequests(ClaudeChatClient claude, String method) {
        return org.mockito.Mockito.mockingDetails(claude).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals(method)).count();
    }

    private static void assertNoClaudeRequest(WaviEvaluationWorld world) {
        assertThat(paidRequests(world.claude)).as("paid Claude requests").isZero();
    }

    // --- Disabled: nothing reaches Claude, for any role or kind of question -----------------------------------------

    @Test
    void disabledOrganizationSendsNothingToClaudeForEveryRoleAndQuestionKind() {
        for (var person : ROLES) {
            CountingModel agent = new CountingModel();
            var world = world(person, ExternalRecordProcessingAuthorization.DENY_ALL, agent);
            List<MyHrChatHistoryMessage> history = new ArrayList<>();
            for (String question : List.of(RECORD, UNFAMILIAR, GENERAL, "and last week?", "make it shorter")) {
                history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, question));
            }
            assertThat(agent.calls).as(person.role() + ": agent").isZero();
            assertNoClaudeRequest(world);
        }
    }

    @Test
    void aDisabledOrganizationGetsOneHonestReplyForEveryKindOfQuestion() {
        for (var person : ROLES) {
            var world = world(person, ExternalRecordProcessingAuthorization.DENY_ALL, new CountingModel());
            // One answering system: without Wavy AI no other system answers instead, records included.
            for (String question : List.of(GENERAL, RECORD, UNFAMILIAR, "hi")) {
                assertThat(world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message())
                        .as(person.role() + ": " + question).isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
            }
            assertNoClaudeRequest(world);
        }
    }

    @Test
    void anUnreadableDecisionIsARefusal() {
        ExternalRecordProcessingAuthorization broken = (organization, role) -> {
            throw new IllegalStateException("approvals unavailable");
        };
        var world = world(WaviEvaluationWorld.HR, broken, new CountingModel());
        assertThat(world.service.chat(world.actor, GENERAL, List.of(), StampedHistory.SESSION).message())
                .isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        assertNoClaudeRequest(world);
    }

    @Test
    void springWiringWithoutAnyDecisionSourceFailsClosed() {
        var options = new WaviEvaluationWorld.Options();
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options);
        world.service.configureWavyAiAuthorization(new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(ExternalRecordProcessingAuthorization.class));
        assertThat(world.service.chat(world.actor, GENERAL, List.of(), StampedHistory.SESSION).message())
                .isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        assertNoClaudeRequest(world);
    }

    // --- Enabled: the same Claude-powered chatbot for all three roles -----------------------------------------------

    @Test
    void enabledOrganizationReachesTheAgentForEveryRole() {
        for (var person : ROLES) {
            CountingModel agent = new CountingModel();
            var world = world(person, (organization, role) -> WaviEvaluationWorld.ORG.equals(organization), agent);
            String answer = world.service.chat(world.actor, UNFAMILIAR, List.of(), StampedHistory.SESSION).message();
            assertThat(agent.calls).as(person.role() + ": agent asked").isPositive();
            assertThat(answer).isNotEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        }
    }

    @Test
    void enabledOrganizationUsesClaudeForGeneralQuestionsForEveryRole() {
        for (var person : ROLES) {
            // No agent and no router: the general answer path itself.
            var world = world(person, (organization, role) -> WaviEvaluationWorld.ORG.equals(organization), null, false);
            assertThat(world.service.chat(world.actor, GENERAL, List.of(), StampedHistory.SESSION).message())
                    .as(person.role() + ": general").isNotEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
            assertThat(paidRequests(world.claude, "chat")).as(person.role() + ": Claude answered").isPositive();
        }
    }

    @Test
    void enabledOrganizationUsesSemanticRoutingForEveryRole() {
        for (var person : ROLES) {
            var world = world(person, (organization, role) -> WaviEvaluationWorld.ORG.equals(organization), null);
            world.service.chat(world.actor, UNFAMILIAR, List.of(), StampedHistory.SESSION);
            assertThat(paidRequests(world.claude, "routeJsonWithUsage")).as(person.role() + ": routed").isPositive();
        }
    }

    @Test
    void anotherOrganizationsApprovalNeverEnablesThisOne() {
        var world = world(WaviEvaluationWorld.ADMIN,
                (organization, role) -> WaviEvaluationWorld.OTHER_ORG.equals(organization), new CountingModel());
        assertThat(world.service.chat(world.actor, GENERAL, List.of(), StampedHistory.SESSION).message())
                .isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        assertNoClaudeRequest(world);
    }

    // --- Disabling mid-conversation stops the very next request, follow-ups included --------------------------------

    @Test
    void disablingStopsClaudeOnTheNextFollowUp() {
        for (boolean router : List.of(false, true)) {
            AtomicBoolean enabled = new AtomicBoolean(true);
            CountingModel agent = new CountingModel();
            var world = world(WaviEvaluationWorld.HR, (organization, role) -> enabled.get(), agent, router);
            List<MyHrChatHistoryMessage> history = new ArrayList<>(
                    StampedHistory.asked(world.service, world.actor, List.of(), UNFAMILIAR));
            history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, GENERAL));
            long whileEnabled = paidRequests(world.claude) + agent.calls;
            assertThat(whileEnabled).as("router=" + router + ": Claude used while enabled").isPositive();

            enabled.set(false);
            for (String followUp : List.of("make it shorter", "and what about last week?", UNFAMILIAR, GENERAL)) {
                history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, followUp));
            }
            assertThat(paidRequests(world.claude) + agent.calls).as("router=" + router + ": nothing after disabling")
                    .isEqualTo(whileEnabled);
            assertThat(history.getLast().content()).isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
        }
    }

    // --- Policy answers: Wavy AI AND the existing policy approvals are both required -------------------------------

    private static final String POLICY_QUESTION = "How many unused vacation days can employees carry forward?";
    private static final String POLICY_TEXT = "Synthetic test policy: up to 5 unused days carry forward.";

    private static MyHrChatService policyService(ClaudeChatClient claude, KnowledgeRetrievalService retrieval) {
        OllamaClient ollama = mock(OllamaClient.class);
        when(ollama.isLocalEndpoint()).thenReturn(true);
        // Grounding on, policy sharing switched on and every excerpt approved: only Wavy AI decides below.
        return new MyHrChatService(claude, ollama, mock(TimesheetService.class), mock(ProfileChangeRequestService.class),
                mock(EmployeeManagementService.class), mock(DocumentRequestService.class), "claude", retrieval, true, true,
                true, (organizationId, chunks) -> true);
    }

    private static KnowledgeRetrievalService approvedExcerpt(VerifiedMyHrActor actor) {
        KnowledgeRetrievalService retrieval = mock(KnowledgeRetrievalService.class);
        when(retrieval.retrieve(eq(actor), anyString())).thenReturn(new RetrievalResult(RetrievalStatus.RETRIEVED,
                List.of(new RetrievedChunk("leave-ingestion-00000", "leave", "Synthetic Leave Policy", "stored-leave",
                        "leave.pdf", "leave-ingestion", 0, ChunkAccessLevel.COMPANY_WIDE,
                        LocalDateTime.of(2026, 10, 1, 9, 0), 0.9, POLICY_TEXT)), 1));
        return retrieval;
    }

    @Test
    void approvedPolicyExcerptsStayInWaypointWhileWavyAiIsDisabled() {
        VerifiedMyHrActor employee = TestActors.actor("employee-9", "org-9", UserRole.EMPLOYEE);
        ClaudeChatClient claude = mock(ClaudeChatClient.class);
        MyHrChatService service = policyService(claude, approvedExcerpt(employee));
        service.useWavyAiAuthorization(ExternalRecordProcessingAuthorization.DENY_ALL);

        service.chat(employee, POLICY_QUESTION, List.of());

        assertThat(paidRequests(claude)).as("paid Claude requests").isZero();
    }

    @Test
    void approvedPolicyExcerptsReachClaudeOnceWavyAiIsEnabled() {
        VerifiedMyHrActor employee = TestActors.actor("employee-9", "org-9", UserRole.EMPLOYEE);
        ClaudeChatClient claude = mock(ClaudeChatClient.class);
        when(claude.chatWithDocuments(any(MyHrGroundedDocumentPrompt.class)))
                .thenThrow(new ClaudeChatClient.ClaudeIncompleteResponseException(ClaudeChatClient.IncompleteReason.TRUNCATED));
        MyHrChatService service = policyService(claude, approvedExcerpt(employee));
        service.useWavyAiAuthorization((organization, role) -> "org-9".equals(organization));

        assertThatThrownBy(() -> service.chat(employee, POLICY_QUESTION, List.of()))
                .isInstanceOf(ClaudeChatClient.ClaudeIncompleteResponseException.class);
        verify(claude).chatWithDocuments(any(MyHrGroundedDocumentPrompt.class));
    }
}
