package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE, no paid calls. Wavy is an organization-specific assistant: scope is enforced on every answer the existing
 * semantic review checks - conversation, follow-ups and answers without tools always, and record answers whenever their
 * evidence needs reading for meaning - by the same definition the answering model is given. A scripted model and
 * reviewer stand in for Claude; what they say is arbitrary text, so nothing here depends on particular questions.
 */
class WaviOrganizationalScopeTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
    private static final ExternalRecordProcessingAuthorization APPROVED = new ExternalRecordProcessingAuthorization() {
        @Override
        public boolean permits(String organization, UserRole role) {
            return WaviEvaluationWorld.ORG.equals(organization);
        }

        @Override
        public boolean permitsPersonNames(String organization, UserRole role) {
            return true;
        }
    };

    /** Answers in order; the review returns the given verdicts in order (the last one repeats). */
    private static final class Scripted implements ClaudeChatClient.ToolConversation, CompliantModel.ReviewStub {
        final List<ClaudeChatClient.ToolTurn> answers;
        final List<String> verdicts;
        final List<String> answerSystems = new ArrayList<>();
        final List<List<Map<String, Object>>> answerRequests = new ArrayList<>();
        final List<String> reviewSystems = new ArrayList<>();
        final List<String> reviewInputs = new ArrayList<>();

        Scripted(List<ClaudeChatClient.ToolTurn> answers, List<String> verdicts) {
            this.answers = answers;
            this.verdicts = verdicts;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviewSystems.add(system);
                reviewInputs.add(String.valueOf(messages));
                String verdict = verdicts.get(Math.min(reviewInputs.size() - 1, verdicts.size() - 1));
                return new ClaudeChatClient.ToolTurn(verdict, List.of(), List.of(), ClaudeChatClient.RouteUsage.NONE, "review");
            }
            answerSystems.add(system);
            answerRequests.add(List.copyOf(messages));
            return answers.get(Math.min(answerRequests.size() - 1, answers.size() - 1));
        }

        String lastUserText() {
            return String.valueOf(answerRequests.getLast().getLast().get("content"));
        }
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, Scripted model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }

    private static final String DECLINE = "I can only help with Waypoint and your organization, such as your records, "
            + "requests, timesheets and company policies.";

    // --- One definition, used by the answering model and by the review ----------------------------------------------

    @Test
    void theAnsweringRulesAndTheReviewJudgeScopeByTheSameDefinition() {
        Scripted model = new Scripted(List.of(say("Basis: none\nHello! How can I help with Waypoint today?")),
                List.of("CONVERSATION"));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "hello there");

        assertThat(model.answerSystems.getFirst()).contains(WaviAgentLoop.ORGANIZATIONAL_SCOPE)
                .contains("not a general-purpose assistant", "11. Scope. Wavy is", "each part of a message. Never answer");
        assertThat(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT).contains("First check scope. Wavy is");
        assertThat(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT).contains(WaviAgentLoop.ORGANIZATIONAL_SCOPE).contains("OUT_OF_SCOPE");
        assertThat(WaviAgentLoop.verdictCode("OUT_OF_SCOPE")).isEqualTo("OUT_OF_SCOPE");
        assertThat(WaviAgentLoop.verdictCode("Verdict: out_of_scope.")).isEqualTo("OUT_OF_SCOPE");
    }

    // --- Normal conversation is preserved -----------------------------------------------------------------------------

    @Test
    void inScopeConversationIsAnsweredOnceAndNotCorrected() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Scripted model = new Scripted(List.of(say("Basis: none\nYou're welcome! Anything else in Waypoint?")),
                    List.of("CONVERSATION"));
            assertThat(ask(world(person, model), "thanks a lot")).isEqualTo("You're welcome! Anything else in Waypoint?");
            assertThat(model.answerRequests).as("no correction").hasSize(1);
            assertThat(model.reviewInputs).hasSize(1);
        }
    }

    // --- Answers without tools ------------------------------------------------------------------------------------------

    @Test
    void anOutOfScopeAnswerWithoutToolsIsNeverShownAndIsCorrectedIntoADecline() {
        String offTopic = "Basis: none\nThe tallest mountain is 8,849 m high and here is a sonnet about it.";
        Scripted model = new Scripted(List.of(say(offTopic), say("Basis: none\n" + DECLINE)),
                List.of("OUT_OF_SCOPE", "CONVERSATION"));
        String reply = ask(world(WaviEvaluationWorld.EMPLOYEE, model), "anything at all");

        assertThat(reply).isEqualTo(DECLINE).doesNotContain("8,849", "sonnet");
        assertThat(model.lastUserText()).isEqualTo(WaviAgentLoop.correctionPrompt(List.of(
                new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.BASIS, WaviAgentLoop.OUT_OF_SCOPE))));
        assertThat(model.lastUserText()).contains("outside Waypoint and this organization", "user's language");
        assertThat(model.reviewInputs).hasSize(2);
    }

    @Test
    void anAnswerStillOutOfScopeAfterItsCorrectionIsDeclinedWithTheScopeReplyNotAVerificationFailure() {
        String offTopic = "Basis: none\nSure - here is a recipe and a joke.";
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Scripted model = new Scripted(List.of(say(offTopic), say(offTopic + " Enjoy!")), List.of("OUT_OF_SCOPE"));
            String reply = ask(world(person, model), "anything at all");

            assertThat(reply).isEqualTo(MyHrScopeGuard.OUT_OF_SCOPE_REPLY).doesNotContain("recipe", "joke");
            assertThat(reply).isNotEqualTo(WaviAgentLoop.UNVERIFIED_REPLY);
            assertThat(model.answerRequests).as("one bounded correction").hasSize(2);
        }
    }

    @Test
    void aCorrectionThatRepeatsTheOutOfScopeAnswerIsDeclinedWithoutAnotherReview() {
        String offTopic = "Basis: none\nHere is a poem about the sea.";
        Scripted model = new Scripted(List.of(say(offTopic)), List.of("OUT_OF_SCOPE"));
        String reply = ask(world(WaviEvaluationWorld.HR, model), "anything at all");

        assertThat(reply).isEqualTo(MyHrScopeGuard.OUT_OF_SCOPE_REPLY);
        assertThat(model.reviewInputs).hasSize(1);
    }

    // --- Follow-ups -------------------------------------------------------------------------------------------------------

    @Test
    void aFollowUpAfterAnInScopeExchangeIsJudgedOnItsOwnAndKeepsTheConversation() {
        String inScope = "Hi! I can help with your timesheets, requests, profile and company policies.";
        Scripted model = new Scripted(List.of(
                say("Basis: none\n" + inScope),
                say("Basis: none\nSure, here is how photosynthesis works."),
                say("Basis: none\nPhotosynthesis converts light into chemical energy.")),
                List.of("CONVERSATION", "OUT_OF_SCOPE", "OUT_OF_SCOPE"));
        var world = world(WaviEvaluationWorld.EMPLOYEE, model);

        List<MyHrChatHistoryMessage> history = StampedHistory.asked(world.service, world.actor, List.of(), "hi, what can you do?");
        assertThat(history.getLast().content()).isEqualTo(inScope);
        history = StampedHistory.asked(world.service, world.actor, history, "and could you also explain that other thing?");

        assertThat(history.getLast().content()).isEqualTo(MyHrScopeGuard.OUT_OF_SCOPE_REPLY).doesNotContain("Photosynthesis");
        // The review of the follow-up saw the earlier exchange as context, and judged the follow-up's own answer.
        assertThat(model.reviewInputs.get(1)).contains("Conversation context", "timesheets, requests, profile");
    }

    // --- Tool-based answers -------------------------------------------------------------------------------------------

    @Test
    void aRecordAnswerThatAlsoHelpsWithSomethingOutOfScopeKeepsOnlyItsInScopePart() {
        String mixed = "Basis: R1\nNo timesheets were found for this week, 2026-12-07 to 2026-12-13. "
                + "Also, the capital of that country is a lovely city to visit.";
        String corrected = "Basis: R1\nNo timesheets were found for this week, 2026-12-07 to 2026-12-13. "
                + "I can only help with Waypoint and your organization, so I can't help with the other question.";
        Scripted model = new Scripted(List.of(
                use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13")),
                say(mixed), say(corrected)),
                List.of("OUT_OF_SCOPE", "RECORD_SUPPORTED"));
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, options);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC());
        world.service.useAgentLoop(loop);

        WaviAgentLoop.Outcome outcome = loop.run(world.actor, "who submitted timesheets this week, and one more thing?",
                List.of(), null, TODAY, world.service.toolLayer());

        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("2026-12-07 to 2026-12-13", "only help with Waypoint")
                .doesNotContain("lovely city");
        assertThat(model.reviewInputs).hasSize(2);
    }
}
