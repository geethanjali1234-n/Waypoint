package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE (scripted model, synthetic world, development wording): multi-turn conversations reach the agent with their
 * earlier turns, minimized, for every role. Before the correction the agent received only turns already approved for
 * external use, so a conversation whose answers showed records or names arrived as the current question alone.
 */
class WaviConversationContinuityTest {

    @Test
    void previousDateRangeRemainsAvailableAsContextWithoutExposingOtherArguments() {
        var state = new WaviDialogueStore.State("turn", WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-01/2026-10-31", "status", "SUBMITTED",
                        "personRef", "private-identifier"), java.time.Instant.now());
        assertThat(WaviAgentLoop.previousLine(state))
                .contains("2026-10-01/2026-10-31", "SUBMITTED", "context, not evidence")
                .doesNotContain("private-identifier", "personRef");
    }

    /** Calls one tool on the first request of each turn, then answers; records the messages of each first request. */
    private static final class Recorder implements ClaudeChatClient.ToolConversation {
        final List<List<Map<String, Object>>> firstRequests = new ArrayList<>();
        final List<String> everything = new ArrayList<>();
        private final String tool;
        private final Map<String, Object> input;
        private final String answer;

        Recorder(String tool, Map<String, Object> input, String answer) {
            this.tool = tool;
            this.input = input;
            this.answer = answer;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            everything.add(system + "\n" + messages);
            if (!messages.toString().contains("tool_result")) {
                firstRequests.add(List.copyOf(messages));
                return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("t1", tool, input)),
                        List.of(Map.of("type", "tool_use", "id", "t1", "name", tool, "input", input)),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            return new ClaudeChatClient.ToolTurn(answer, List.of(), List.of(Map.of("type", "text", "text", answer)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    private static List<MyHrChatHistoryMessage> converse(WaviEvaluationWorld.Person person, Recorder model, List<String> questions) {
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(person, options);
        world.service.useAgentLoop(loop);
        List<MyHrChatHistoryMessage> history = new ArrayList<>();
        for (String question : questions) history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, question));
        return history;
    }

    private static void assertNothingRawLeft(Recorder model) {
        for (String sent : model.everything) {
            for (String raw : List.of("Asha", "Ravi", "Teja", "Hari Kumar", "Anil", "WPT-", "@eval.example", "emp-a", "org-eval")) {
                assertThat(sent).as("outbound request").doesNotContain(raw);
            }
        }
    }

    @Test
    void hrFollowUpsCarryTheEarlierTurnsAsHandlesNotNames() {
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "[P1] and [P2] have timesheets waiting for your review.");
        List<MyHrChatHistoryMessage> history = converse(WaviEvaluationWorld.HR, model, List.of(
                "who's sitting in my approval pile?", "how many separate people is that?",
                "of those, which came from Ravi?", "and when did he send them in?"));

        // The fourth turn's request holds the three earlier exchanges plus the new question (previously: 1 message).
        assertThat(model.firstRequests).hasSize(4);
        assertThat(model.firstRequests.get(3)).hasSize(7);
        assertThat(model.firstRequests.get(3).get(0).get("content")).isEqualTo("who's sitting in my approval pile?");
        assertThat(String.valueOf(model.firstRequests.get(3).get(5).get("content"))).contains("[P");
        // The user still sees real names: they are put back only after the answer is verified.
        assertThat(history.getLast().content()).contains("Asha Rao").contains("Ravi Teja");
        assertNothingRawLeft(model);
    }

    @Test
    void aFollowUpAfterAnAnswerWithCitationMarkersStillReplaysThatAnswer() {
        // The user sees [S1] as [1]; the browser returns that text. The server must find the exchange by it, or the
        // follow-up loses the subject ("answer unavailable").
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "[P1] and [P2] have timesheets waiting for your review [S1].");
        List<MyHrChatHistoryMessage> history = converse(WaviEvaluationWorld.HR, model, List.of(
                "who's waiting for my approval?", "and which of them sent theirs first?"));
        assertThat(history.get(1).content()).as("the answer as shown").contains("[1]").doesNotContain("[S1]");
        assertThat(model.firstRequests).hasSize(2);
        String replayed = String.valueOf(model.firstRequests.get(1).get(1).get("content"));
        assertThat(replayed).contains("[P1]").doesNotContain("answer is unavailable");
    }

    @Test
    void aFollowUpAfterAFailedTurnKeepsWhatWasSearchedButNotTheFailedReply() {
        // The first answer invents a figure and is never shown; the next turn still knows what was asked and searched.
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "There are 999 timesheets waiting.");
        converse(WaviEvaluationWorld.ADMIN, model, List.of("what's waiting for sign-off?", "and what about last week?"));
        String earlierAnswer = String.valueOf(model.firstRequests.get(1).get(1).get("content"));
        assertThat(String.valueOf(model.firstRequests.get(1).get(0).get("content"))).isEqualTo("what's waiting for sign-off?");
        assertThat(earlierAnswer).contains("This earlier question was not answered", "Prior read context, not current evidence",
                "not answered (could not be verified)", "get_review_queue", "TIMESHEETS")
                .doesNotContain("999", "couldn't verify");
        assertNothingRawLeft(model);
    }

    @Test
    void aFollowUpAfterRecordsWereShownKnowsWhatTheUserSawAndThatItWasNotAnAnswer() {
        // The first answer invents a figure: it is not shown, Waypoint's own records are. The next turn is told exactly
        // that - not answered, the records of these reads were shown - so "those" has a referent and nothing unverified
        // is presented as a verified answer.
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "There are 999 timesheets waiting.");
        List<MyHrChatHistoryMessage> history = converse(WaviEvaluationWorld.ADMIN, model,
                List.of("what's waiting for sign-off?", "which of those are the oldest?"));
        assertThat(history.get(1).content()).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
        String replayed = String.valueOf(model.firstRequests.get(1).get(1).get("content"));
        assertThat(replayed).contains(WaviAgentLoop.EARLIER_RECORDS_SHOWN, "the user was shown the records of",
                "get_review_queue", "TIMESHEETS").doesNotContain("999", "answered and verified", "verified answer");
        assertNothingRawLeft(model);
    }

    @Test
    void shownRecordsAreNeverReplayedAsAVerifiedAnswerOnceTheServerNoLongerHoldsTheTurn() {
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "There are 999 timesheets waiting.");
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, options);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        List<MyHrChatHistoryMessage> history = StampedHistory.asked(world.service, world.actor, List.of(),
                "what's waiting for sign-off?");
        assertThat(history.getLast().content()).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
        // A fresh loop (a restart): the model's version of the turn is gone, only what the user was shown remains.
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        StampedHistory.asked(world.service, world.actor, history, "which of those are the oldest?");
        String replayed = String.valueOf(model.firstRequests.getLast().get(1).get("content"));
        assertThat(replayed).isEqualTo(WaviAgentLoop.EARLIER_RECORDS_SHOWN);
    }

    @Test
    void thePreviousTurnsToolIsContextAndNeverClaimsThatTurnWasVerified() {
        var state = new WaviDialogueStore.State("turn", WaviRecordTools.GET_TIMESHEETS, Map.of("status", "SUBMITTED"),
                java.time.Instant.now());
        assertThat(WaviAgentLoop.previousLine(state)).contains("get_timesheets", "SUBMITTED", "context, not evidence")
                .doesNotContain("its answer was verified");
    }

    @Test
    void companyAdminConversationKeepsItsSubjectAcrossTurns() {
        Recorder model = new Recorder(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"),
                "[P1] and [P2] have timesheets waiting for review in your organization.");
        converse(WaviEvaluationWorld.ADMIN, model, List.of(
                "anything stuck waiting on sign-off company-wide?", "who exactly?", "is Asha among them?"));
        assertThat(model.firstRequests.get(2)).hasSize(5);
        assertThat(String.valueOf(model.firstRequests.get(2).get(4).get("content"))).doesNotContain("Asha").contains("[P");
        assertThat(String.valueOf(model.firstRequests.get(2).get(1).get("content")))
                .contains("Prior read context of this verified answer", "read the records again", "get_review_queue", "TIMESHEETS");
        assertNothingRawLeft(model);
    }

    @Test
    void employeeConversationKeepsEarlierRecordTurnsWithIdentifiersRemoved() {
        Recorder model = new Recorder(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "ANY"),
                "Here is what I found in your timesheets.");
        converse(WaviEvaluationWorld.EMPLOYEE, model, List.of(
                "my staff number is WPT-1001 and my mail is emp-a1@eval.example, did my timesheets go through?",
                "and the one before that?", "so which of them do I still have to fix?"));
        List<Map<String, Object>> third = model.firstRequests.get(2);
        assertThat(third).hasSize(5);
        // Intentional (Astra plan, Step 3): the question is replayed as it was sent - minimized - not as displayed.
        assertThat(String.valueOf(third.get(0).get("content"))).contains("[P1]").contains("[email]")
                .doesNotContain("WPT-1001", "emp-a1@eval.example");
        assertNothingRawLeft(model);
    }

    @Test
    void anEmployeeAskingAboutAColleagueMidConversationNeverSendsTheName() {
        Recorder model = new Recorder(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "ANY"),
                "I can only share your own timesheets.");
        converse(WaviEvaluationWorld.EMPLOYEE, model, List.of(
                "did my last timesheet get approved?", "what about Ravi's, did his go through?", "ok and mine from October?"));
        assertNothingRawLeft(model);
        // The colleague's turn is still part of the conversation, with the name replaced.
        assertThat(String.valueOf(model.firstRequests.get(2).get(2).get("content"))).contains(WaviPersonHandles.OUTSIDER);
    }

    // --- Filters, periods and attribution through a follow-up chain (real synthetic records) -------------------------

    /** Plays a fixed sequence of model turns and records every tool result it is given. */
    private static final class Planned implements ClaudeChatClient.ToolConversation {
        final java.util.ArrayDeque<ClaudeChatClient.ToolTurn> plan = new java.util.ArrayDeque<>();
        final List<String> toolResults = new ArrayList<>();
        final List<String> sent = new ArrayList<>();

        Planned call(String tool, Map<String, Object> input) {
            plan.add(new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("t" + plan.size(), tool, input)),
                    List.of(Map.of("type", "tool_use", "id", "t" + plan.size(), "name", tool, "input", input)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted"));
            return this;
        }

        Planned say(String text) {
            plan.add(new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted"));
            return this;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            sent.add(system + " | " + messages);
            Object last = messages.getLast().get("content");
            if (last instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                        toolResults.add(String.valueOf(map.get("content")));
                    }
                }
            }
            return plan.isEmpty() ? new ClaudeChatClient.ToolTurn("Done.", List.of(), List.of(Map.of("type", "text", "text", "Done.")),
                    ClaudeChatClient.RouteUsage.NONE, "scripted") : plan.poll();
        }
    }

    @Test
    void multiToolContextIncludesAllCitedReadsWithoutTreatingThemAsFreshEvidence() {
        Planned model = new Planned()
                .call(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"))
                .call(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "PROFILE_CHANGES", "detail", "LIST"))
                .say("3 timesheets are waiting for review, and profile change requests as well.")
                .call(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"))
                .say("3 timesheets are waiting for review.");
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, new WaviEvaluationWorld.Options());
        world.service.useAgentLoop(loop);
        var history = StampedHistory.asked(world.service, world.actor, List.of(), "What needs my review?");
        StampedHistory.asked(world.service, world.actor, history, "What about those timesheets?");
        assertThat(model.sent).anySatisfy(sent -> assertThat(sent).contains(
                "Prior read context of this verified answer", "TIMESHEETS", "PROFILE_CHANGES"));
    }

    @Test
    void hrFollowUpsKeepPersonStatusAndPeriodFiltersAndAnswerFromTheRightRecords() {
        Planned model = new Planned()
                // Turn 1: who is waiting (Asha is met first, so she is [P1]; Ravi is [P2]).
                .call(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"))
                .say("[P1] and [P2] have timesheets waiting for your review.")
                // Turn 2: "how many of those are his?" about the second person: person + status filter.
                .call(WaviTools.GET_TEAM_TIMESHEETS, Map.of("person", "[P2]", "status", "SUBMITTED"))
                .say("[P2] has 2 timesheets waiting for your review.")
                // Turn 3: "only the one from the week of Oct 26?": the period is added, person and status kept.
                .call(WaviTools.GET_TEAM_TIMESHEETS, Map.of("person", "[P2]", "status", "SUBMITTED", "period", "WEEK",
                        "date", "2026-10-26"))
                .say("Yes, [P2] has 1 timesheet waiting for the week of Oct 26, 2026.");
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(loop);
        List<MyHrChatHistoryMessage> history = new ArrayList<>();
        List<String> answers = new ArrayList<>();
        for (String q : List.of("whose timesheets are waiting on me?", "how many of those are Ravi's?",
                "just the one from the week of October 26th?")) {
            history = new ArrayList<>(StampedHistory.asked(world.service, world.actor, history, q));
            answers.add(history.getLast().content());
        }
        // The tool results the model was given: the filtered ones name only the second person, with the right records.
        assertThat(model.toolResults).hasSize(3);
        assertThat(model.toolResults.get(1)).contains("[P2]").doesNotContain("[P1]").contains("Nov 2").contains("Oct 26")
                .doesNotContain("Oct 19");
        assertThat(model.toolResults.get(2)).contains("[P2]").contains("Oct 26").doesNotContain("Nov 2");
        // What the user sees: real names, the verified figures.
        assertThat(answers.get(1)).isEqualTo("Ravi Teja has 2 timesheets waiting for your review.");
        assertThat(answers.get(2)).contains("Ravi Teja").contains("1 timesheet");
        for (String request : model.sent) assertThat(request).doesNotContain("Ravi").doesNotContain("Asha");
    }

    @Test
    void theVerifierRejectsAnAnswerThatGivesSomeoneElsesRecordsOrAnInventedCount() {
        Planned model = new Planned()
                .call(WaviTools.GET_TEAM_TIMESHEETS, Map.of("person", "[P1]", "status", "SUBMITTED"))
                // Wrong person and wrong count: only Asha ([P1]) was looked up, and she has 1.
                .say("[P2] has 5 timesheets waiting for your review.")
                .say("[P2] has 5 timesheets waiting for your review.");
        List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.observeRejections(rejected::add);
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(loop);
        // Asha is named first so she is [P1].
        String answer = StampedHistory.asked(world.service, world.actor, List.of(),
                "does Asha Rao have anything waiting for me?").getLast().content();
        assertThat(rejected).isNotEmpty();
        assertThat(answer).doesNotContain("5 timesheets").doesNotContain("Ravi");
    }
}
