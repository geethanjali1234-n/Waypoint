package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatResponse;
import com.waypoint.enums.ChunkAccessLevel;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import com.waypoint.service.KnowledgeRetrievalService.RetrievalResult;
import com.waypoint.service.KnowledgeRetrievalService.RetrievalStatus;
import com.waypoint.service.KnowledgeRetrievalService.RetrievedChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R1: the general and grounded Claude paths are governed by the shared per-user, per-organization and concurrency
 * limits, a refused request never reaches a paid provider, and an admitted request is answered exactly as before.
 * R2: only minimized text leaves Waypoint on the general path. Providers are mocks; actors and text are synthetic.
 */
class MyHrChatServiceUsageLimitsTest {

    private static final String GENERAL = "Write a polite email to my team";
    private static final String POLICY_QUESTION = "How many unused vacation days can employees carry forward?";
    private static final String LEAVE_TEXT = "2. Carry forward\nEmployees may carry forward up to 5 unused days.";

    private final ClaudeChatClient claude = mock(ClaudeChatClient.class);
    private final OllamaClient ollama = mock(OllamaClient.class);
    private final KnowledgeRetrievalService retrieval = mock(KnowledgeRetrievalService.class);
    private final VerifiedMyHrActor employee = TestActors.actor("employee-1", "org-1", UserRole.EMPLOYEE);
    private final VerifiedMyHrActor colleague = TestActors.actor("employee-2", "org-1", UserRole.EMPLOYEE);
    private final VerifiedMyHrActor otherOrganization = TestActors.actor("employee-3", "org-2", UserRole.EMPLOYEE);

    @BeforeEach
    void setUp() {
        lenient().when(ollama.isLocalEndpoint()).thenReturn(true);
        lenient().when(ollama.verifiedLocalModel()).thenReturn(true);
        lenient().when(claude.chat(anyString(), anyList())).thenReturn("Hi team!");
    }

    // --- General path ------------------------------------------------------------------------------------------------

    @Test
    void anAdmittedGeneralQuestionIsAnsweredExactlyAsBefore() {
        MyHrChatResponse response = service(false, false, guard(5, 50, 4)).chat(employee, GENERAL, List.of());

        assertThat(response.message()).isEqualTo("Hi team!");
        verify(claude).chat(eq(GENERAL), anyList());
    }

    @Test
    void aUserOverTheHourlyLimitIsRefusedBeforeClaudeIsCalled() {
        MyHrChatService service = service(false, false, guard(2, 50, 4));
        service.chat(employee, GENERAL, List.of());
        service.chat(employee, GENERAL, List.of());

        assertThatThrownBy(() -> service.chat(employee, GENERAL, List.of()))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.USER));
        verify(claude, times(2)).chat(anyString(), anyList());
        verify(ollama, never()).chat(anyString(), anyList()); // a refusal never falls back to another provider
        assertThat(service.chat(colleague, GENERAL, List.of()).message()).isEqualTo("Hi team!");
    }

    @Test
    void anOrganizationOverItsHourlyLimitIsRefusedForEveryUserButOthersAreNot() {
        MyHrChatService service = service(false, false, guard(10, 2, 4));
        service.chat(employee, GENERAL, List.of());
        service.chat(colleague, GENERAL, List.of());

        assertThatThrownBy(() -> service.chat(employee, GENERAL, List.of()))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.ORGANIZATION));
        verify(claude, times(2)).chat(anyString(), anyList());
        assertThat(service.chat(otherOrganization, GENERAL, List.of()).message()).isEqualTo("Hi team!");
    }

    @Test
    void concurrentRequestsBeyondTheCapAreRefusedWhileOneIsInFlight() throws Exception {
        ClaudeUsageGuard guard = guard(10, 50, 1);
        MyHrChatService service = service(false, false, guard);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(claude.chat(anyString(), anyList())).thenAnswer(invocation -> {
            inFlight.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return "Hi team!";
        });

        CompletableFuture<MyHrChatResponse> first = CompletableFuture.supplyAsync(
                () -> service.chat(employee, GENERAL, List.of()));
        assertThat(inFlight.await(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> service.chat(colleague, GENERAL, List.of()))
                .isInstanceOfSatisfying(ClaudeUsageGuard.UsageLimitException.class,
                        refused -> assertThat(refused.limit()).isEqualTo(ClaudeUsageGuard.Limit.CONCURRENCY));
        release.countDown();

        assertThat(first.get(10, TimeUnit.SECONDS).message()).isEqualTo("Hi team!");
        assertThat(guard.availableConcurrency()).isEqualTo(1);
        verify(claude, times(1)).chat(anyString(), anyList());
        // The refused colleague was not charged: their next request is admitted.
        assertThat(service.chat(colleague, GENERAL, List.of()).message()).isEqualTo("Hi team!");
    }

    @Test
    void aProviderFailureStillFallsBackLocallyAndFreesTheSlot() {
        ClaudeUsageGuard guard = guard(10, 50, 1);
        MyHrChatService service = service(false, false, guard);
        when(claude.chat(anyString(), anyList())).thenThrow(new ClaudeChatClient.ClaudeUnavailableException());
        when(ollama.chat(eq(GENERAL), anyList())).thenReturn("Local answer");

        assertThat(service.chat(employee, GENERAL, List.of()).message()).isEqualTo("Local answer");
        assertThat(guard.availableConcurrency()).isEqualTo(1);

        org.mockito.Mockito.reset(claude);
        when(claude.chat(anyString(), anyList())).thenThrow(new ClaudeChatClient.ClaudeConfigurationException());
        assertThatThrownBy(() -> service.chat(employee, GENERAL, List.of()))
                .isInstanceOf(ClaudeChatClient.ClaudeConfigurationException.class);
        assertThat(guard.availableConcurrency()).isEqualTo(1);
    }

    @Test
    void onlyMinimizedTextIsSentToClaudeAndTheLocalFallbackKeepsTheOriginal() {
        String message = GENERAL + " and ask them to reply to jane.example@example.test or +1 555 010 0199";
        when(claude.chat(anyString(), anyList())).thenThrow(new ClaudeChatClient.ClaudeUnavailableException());
        when(ollama.chat(anyString(), anyList())).thenReturn("Local answer");

        service(false, false, guard(10, 50, 4)).chat(employee, message, List.of());

        ArgumentCaptor<String> sentToClaude = ArgumentCaptor.forClass(String.class);
        verify(claude).chat(sentToClaude.capture(), anyList());
        assertThat(sentToClaude.getValue()).doesNotContain("jane.example@example.test", "555 010 0199")
                .contains(WaviDataMinimizer.EMAIL, WaviDataMinimizer.PHONE, "polite email to my team");
        verify(ollama).chat(eq(message), anyList());
    }

    // --- Grounded (policy) path -------------------------------------------------------------------------------------

    @Test
    void aGroundedPolicyAnswerIsLimitedAndARefusedRequestIsNotEvenRetrieved() {
        when(retrieval.retrieve(eq(employee), anyString())).thenReturn(new RetrievalResult(RetrievalStatus.RETRIEVED,
                List.of(chunk(LEAVE_TEXT)), 1));
        when(claude.chatWithDocuments(any(MyHrGroundedDocumentPrompt.class))).thenReturn(List.of(
                new MyHrCitedSegment("You can carry forward up to 5 unused days.",
                        List.of(new MyHrCitedSegment.Citation("char_location", LEAVE_TEXT, 0, 0, LEAVE_TEXT.length())))));
        MyHrChatService service = service(true, true, guard(1, 50, 4));

        assertThat(service.chat(employee, POLICY_QUESTION, List.of()).message())
                .isEqualTo("You can carry forward up to 5 unused days. [1]");
        assertThatThrownBy(() -> service.chat(employee, POLICY_QUESTION, List.of()))
                .isInstanceOf(ClaudeUsageGuard.UsageLimitException.class);

        verify(claude, times(1)).chatWithDocuments(any());
        verify(retrieval, times(1)).retrieve(any(), anyString()); // no paid embedding for the refused request
    }

    @Test
    void aGroundedAnswerWithoutPolicyTextIsLimitedToo() {
        when(retrieval.retrieve(eq(employee), anyString()))
                .thenReturn(new RetrievalResult(RetrievalStatus.NO_RELEVANT_KNOWLEDGE, List.of(), 0));
        when(claude.chat(any(MyHrGroundedPrompt.class))).thenReturn("Hi team!");
        MyHrChatService service = service(true, false, guard(1, 50, 4));

        assertThat(service.chat(employee, GENERAL, List.of()).message()).isEqualTo("Hi team!");
        assertThatThrownBy(() -> service.chat(employee, GENERAL, List.of()))
                .isInstanceOf(ClaudeUsageGuard.UsageLimitException.class);
        verify(claude, times(1)).chat(any(MyHrGroundedPrompt.class));
    }

    @Test
    void theRouterOrganizationLimitHasItsOwnHonestReply() {
        assertThat(service(false, false, guard(1, 1, 1)).routerFailureReply("organization-limit"))
                .contains("organization has reached its hourly limit").contains("haven't looked anything up");
    }

    private MyHrChatService service(boolean groundingEnabled, boolean externalApproved, ClaudeUsageGuard guard) {
        MyHrChatService service = new MyHrChatService(claude, ollama, mock(TimesheetService.class),
                mock(ProfileChangeRequestService.class), mock(EmployeeManagementService.class),
                mock(DocumentRequestService.class), "claude", retrieval, groundingEnabled, externalApproved, false,
                externalApproved ? (organizationId, chunks) -> true : ExternalPolicyProcessingAuthorization.DENY_ALL);
        service.configureUsageGuard(guard);
        return service;
    }

    private static ClaudeUsageGuard guard(int perUser, int perOrganization, int concurrent) {
        return new ClaudeUsageGuard(new ClaudeUsageGuard.Settings(perUser, perOrganization, concurrent),
                Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC));
    }

    private static RetrievedChunk chunk(String text) {
        return new RetrievedChunk("leave-ingestion-00000", "leave", "Synthetic Leave Policy", "stored-leave",
                "leave.pdf", "leave-ingestion", 0, ChunkAccessLevel.COMPANY_WIDE, LocalDateTime.of(2026, 10, 1, 9, 0),
                0.9, text);
    }
}
