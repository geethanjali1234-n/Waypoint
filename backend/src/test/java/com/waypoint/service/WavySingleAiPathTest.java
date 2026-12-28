package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wavy has ONE answering system: Claude, through the agent. Whatever is asked - a record question, a greeting, an
 * unfamiliar or off-topic message, a follow-up - Claude reads it; when Claude cannot answer, the user gets an honest
 * reason and never an answer from another system. Every model here is a scripted stand-in: no paid call is made and only
 * the synthetic evaluation world's data is used.
 */
class WavySingleAiPathTest {

    private static final List<WaviEvaluationWorld.Person> ROLES =
            List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN);
    private static final Pattern HANDLE = Pattern.compile("\\[(P\\d+)\\]");

    /** One scripted model step: given the conversation so far, a tool call or the final text. */
    record Step(String tool, Map<String, Object> input, boolean personFromMessage, String text) {
        static Step tool(String name, Map<String, Object> input) {
            return new Step(name, input, false, null);
        }

        static Step toolForNamedPerson(String name, Map<String, Object> input) {
            return new Step(name, input, true, null);
        }

        static Step answer(String text) {
            return new Step(null, null, false, text);
        }
    }

    /** Plays the steps in order (the last one repeats) and records what Claude was given. */
    static final class ScriptedClaude implements ClaudeChatClient.ToolConversation {
        final List<Step> steps;
        final List<String> toolResults = new ArrayList<>();
        final List<String> userMessages = new ArrayList<>();
        int calls;
        RuntimeException failure;

        ScriptedClaude(Step... steps) {
            this.steps = List.of(steps);
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            calls++;
            if (failure != null) throw failure;
            Object last = messages.get(messages.size() - 1).get("content");
            if (last instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                        toolResults.add(String.valueOf(map.get("content")));
                    }
                }
            } else {
                userMessages.add(String.valueOf(last));
            }
            Step step = steps.get(Math.min(calls - 1, steps.size() - 1));
            if (step.tool() != null && allowTools) {
                Map<String, Object> input = new java.util.LinkedHashMap<>(step.input());
                if (step.personFromMessage()) {
                    Matcher handle = HANDLE.matcher(userMessages.isEmpty() ? "" : userMessages.get(0));
                    if (handle.find()) input.put("person", handle.group(1));
                }
                String id = "call-" + calls;
                return new ClaudeChatClient.ToolTurn("", List.of(new ClaudeChatClient.ToolCall(id, step.tool(), input)),
                        List.of(Map.of("type", "tool_use", "id", id, "name", step.tool(), "input", input)),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            String text = step.text() == null ? "Here is what I found." : step.text();
            return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ScriptedClaude claude) {
        return world(person, claude, WaviAgentLoop.Settings.defaults(true), true);
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ScriptedClaude claude,
                                             WaviAgentLoop.Settings settings, boolean wavyAiEnabled) {
        var policyApproved = new WaviEvaluationWorld.Options();
        policyApproved.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, policyApproved);
        ExternalRecordProcessingAuthorization decision = (organization, role) -> wavyAiEnabled
                && WaviEvaluationWorld.ORG.equals(organization);
        world.service.useWavyAiAuthorization(decision);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(claude), decision, settings, Clock.systemUTC()));
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }

    // --- Claude reads every message ---------------------------------------------------------------------------------

    @Test
    void greetingsUnfamiliarAndOffTopicMessagesAllReachClaudeForEveryRole() {
        for (var person : ROLES) {
            for (String question : List.of("hi", "what can you do?", "Write a Python function that sorts a list",
                    "gimme the thing from before about the stuff")) {
                ScriptedClaude claude = new ScriptedClaude(Step.answer("Claude's own reply."));
                var world = world(person, claude);
                assertThat(ask(world, question)).as(person.role() + ": " + question).isEqualTo("Claude's own reply.");
                assertThat(claude.calls).isPositive();
            }
        }
    }

    // --- When Claude cannot answer: an honest reason, never another system's answer ---------------------------------

    @Test
    void whenClaudeIsUnavailableTheUserIsToldSoAndNoJavaAnswerIsGiven() {
        for (var person : ROLES) {
            ScriptedClaude claude = new ScriptedClaude(Step.answer("unused"));
            claude.failure = new ClaudeChatClient.ClaudeUnavailableException();
            var world = world(person, claude);
            // A question the old Java routes used to answer from templates.
            assertThat(ask(world, "What is my timesheet status?")).as(person.role().name())
                    .isEqualTo(MyHrChatService.WAVY_UNAVAILABLE_REPLY);
        }
    }

    @Test
    void aSpendingLimitIsNamedHonestly() {
        ScriptedClaude claude = new ScriptedClaude(Step.answer("unused"));
        claude.failure = new ClaudeChatClient.ClaudeSpendLimitException();
        assertThat(ask(world(WaviEvaluationWorld.HR, claude), "Who is waiting on me?"))
                .isEqualTo(MyHrChatService.WAVY_SPEND_LIMIT_REPLY);
    }

    @Test
    void anOrganizationWithoutWavyAiGetsTheHonestReplyAndClaudeIsNeverCalled() {
        for (var person : ROLES) {
            ScriptedClaude claude = new ScriptedClaude(Step.answer("unused"));
            var world = world(person, claude, WaviAgentLoop.Settings.defaults(true), false);
            for (String question : List.of("hi", "What is my timesheet status?", "Write a note to my team")) {
                assertThat(ask(world, question)).isEqualTo(MyHrChatService.WAVY_AI_OFF_REPLY);
            }
            assertThat(claude.calls).isZero();
        }
    }

    @Test
    void anAnswerThatCannotBeVerifiedIsNeverShownTheRecordsItWasBasedOnAreShownInstead() {
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_work_totals", Map.of()),
                Step.answer("You have 17 items waiting."));
        String answer = ask(world(WaviEvaluationWorld.ADMIN, claude), "how much is waiting for me?");
        // Never the unverified wording and never an answer written in its place: the user is told no verified answer
        // could be given, followed by the authorized records the turn read, exactly as Waypoint renders them.
        assertThat(answer).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO).doesNotContain("17 items");
    }

    @Test
    void theVerifiedPartOfAnAnswerIsGivenDirectlyAndOnlyTheUnconfirmedStatementIsLeftOut() {
        // The first sentence is Waypoint's own figure; the second is not, and the correction repeats it. The user gets
        // the confirmed sentence as the answer, with the limitation said - not a page of records.
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_work_totals", Map.of()),
                Step.answer("You have 3 submitted timesheets to review.\nYou also have 9 profile changes waiting."));
        String answer = ask(world(WaviEvaluationWorld.ADMIN, claude), "what's waiting for me?");
        assertThat(answer).startsWith("You have 3 submitted timesheets to review.")
                .endsWith(WaviAgentLoop.PARTIAL_LIMITATION).doesNotContain("9 profile changes");
    }

    @Test
    void whenNothingCanBeConfirmedTheFallbackIsShortTheResultsOwnSummaryAndAFewRecords() {
        String result = "Timesheets you can see that match: 9 (by status: SUBMITTED 9).\n"
                + "Population searched: the whole organization; a note written for the model.\n"
                + "Records (newest first):\n"
                + "- a | 1\n- b | 2\n- c | 3\n- d | 4\n- e | 5\n- f | 6\n- g | 7\n  - 2026-11-03: 8 h\n- h | 8\n- i | 9\n"
                + "(Rows 1 to 9 of 9.)";
        String brief = WaviAgentLoop.brief(result, 112);
        assertThat(brief).startsWith("Timesheets you can see that match: 9 (by status: submitted 9).")
                .contains("- a | 1", "- f | 6", "...and 3 more records")
                .doesNotContain("Population searched", "- g | 7", "2026-11-03", "Rows 1 to 9");
    }

    // --- Claude may calculate from the facts it was given ------------------------------------------------------------

    @Test
    void claudeMayAddAndCompareFiguresTheToolsStated() {
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_work_totals", Map.of()),
                Step.answer("You have 3 timesheets and 2 profile changes waiting: 5 between those two kinds, and 1 more "
                        + "timesheet than profile changes."));
        String answer = ask(world(WaviEvaluationWorld.ADMIN, claude), "how do my timesheets compare to profile changes?");
        assertThat(answer).startsWith("You have 3 timesheets and 2 profile changes waiting");
        assertThat(claude.toolResults.get(0)).contains("3 submitted timesheets").contains("2 pending profile change");
    }

    // --- Details: work facts to Claude, identifiers filled in by Waypoint --------------------------------------------

    @Test
    void personDetailsReachClaudeWithTheEmployeeIdAsAPlaceholderThatWaypointFillsIn() {
        ScriptedClaude claude = new ScriptedClaude(
                Step.toolForNamedPerson("get_team_member", Map.of("field", "SUMMARY")),
                Step.answer("[P1] is a QA Engineer; their employee ID is [[V1]]."));
        String answer = ask(world(WaviEvaluationWorld.HR, claude), "Show me the details of Ravi Teja");

        assertThat(claude.userMessages.get(0)).doesNotContain("Ravi").contains("[P");
        assertThat(claude.toolResults).hasSize(1);
        assertThat(claude.toolResults.get(0)).contains("QA Engineer").contains("[[V1]]")
                .doesNotContain(WaviEvaluationWorld.COLLEAGUE.employeeId()).doesNotContain("Ravi");
        assertThat(answer).isEqualTo("Ravi Teja is a QA Engineer; their employee ID is "
                + WaviEvaluationWorld.COLLEAGUE.employeeId() + ".");
    }

    // --- A misspelled name still finds the person in scope -----------------------------------------------------------

    @Test
    void aMisspelledNameResolvesToThePersonInScope() {
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_team_member", Map.of("field", "JOB_TITLE")),
                Step.answer("Their job title is QA Engineer."));
        ask(world(WaviEvaluationWorld.HR, claude), "what is ravii's job title?");
        assertThat(claude.toolResults).hasSize(1);
        assertThat(claude.toolResults.get(0)).contains("QA Engineer");
    }

    @Test
    void oneSlipApartAcceptsTyposButNotOrdinaryWords() {
        assertThat(MyHrChatService.oneSlipApart("ravii", "ravi")).isTrue();
        assertThat(MyHrChatService.oneSlipApart("ashaa", "asha")).isTrue();
        assertThat(MyHrChatService.oneSlipApart("jhon", "john")).isTrue();
        assertThat(MyHrChatService.oneSlipApart("kumr", "kumar")).isTrue();
        assertThat(MyHrChatService.oneSlipApart("show", "shaw")).isFalse();
        assertThat(MyHrChatService.oneSlipApart("hours", "harish")).isFalse();
        assertThat(MyHrChatService.oneSlipApart("ravi", "ravi")).isFalse();
        assertThat(MyHrChatService.oneSlipApart("raj", "ram")).isFalse();
    }

    // --- Long results are marked as cut, never silently shortened ----------------------------------------------------

    @Test
    void aResultTooLongForOneAnswerIsMarkedAsCutShort() {
        var small = new WaviAgentLoop.Settings(true, 4, 5, Duration.ofSeconds(20), 1024, 48_000, 200, 600, 8, 30, 8, 5,
                Duration.ofSeconds(60));
        ScriptedClaude claude = new ScriptedClaude(Step.tool("workflow_help", Map.of("topic", "TIMESHEET_ENTRY")),
                Step.answer("Open Timesheets to enter your hours; this list may be incomplete."));
        ask(world(WaviEvaluationWorld.EMPLOYEE, claude, small, true), "how do I enter my timesheet?");
        assertThat(claude.toolResults).hasSize(1);
        assertThat(claude.toolResults.get(0)).contains("[Result cut short here");
    }

    // --- Policy questions go to the cited policy answer, not to another system --------------------------------------

    @Test
    void aPolicyQuestionIsAnsweredByTheCitedPolicyPath() {
        ScriptedClaude claude = new ScriptedClaude(Step.tool("policy_question", Map.of()),
                Step.answer("Up to 5 unused vacation days can be carried forward [S1]."));
        var world = world(WaviEvaluationWorld.EMPLOYEE, claude);
        List<MyHrChatService.RouteStage> stages = new ArrayList<>();
        world.service.observeRouteStages(stages::add);
        String answer = ask(world, "How many unused vacation days can I carry forward?");
        // Answered inside the agent loop: no handoff to another answering path.
        assertThat(stages).containsExactly(MyHrChatService.RouteStage.AGENT);
        assertThat(answer).isNotIn(MyHrChatService.WAVY_UNAVAILABLE_REPLY, MyHrChatService.WAVY_AI_OFF_REPLY);
        assertThat(claude.toolResults).hasSize(1);
        assertThat(claude.toolResults.get(0)).contains("POLICY");
    }

    // --- Follow-ups: the earlier exchange is given to Claude ---------------------------------------------------------

    @Test
    void aFollowUpIsAnsweredByClaudeWithTheEarlierExchange() {
        ScriptedClaude claude = new ScriptedClaude(Step.answer("Claude's answer."));
        var world = world(WaviEvaluationWorld.HR, claude);
        List<MyHrChatHistoryMessage> history = StampedHistory.asked(world.service, world.actor, List.of(),
                "Who is waiting on me?");
        int before = claude.calls;
        String followUp = world.service.chat(world.actor, "Why?", history, StampedHistory.SESSION).message();
        assertThat(followUp).isEqualTo("Claude's answer.");
        assertThat(claude.calls).isGreaterThan(before);
    }

    // --- Pricing for the model comparison -----------------------------------------------------------------------------

    @Test
    void sonnetFiveIsPricedAtItsOwnRateHaikuAtItsAndAnythingElseConservatively() {
        assertThat(ClaudeSpendLimiter.Prices.forModel("claude-sonnet-5-5")).isEqualTo(ClaudeSpendLimiter.Prices.SONNET_5);
        assertThat(ClaudeSpendLimiter.Prices.forModel("claude-sonnet-5")).isEqualTo(ClaudeSpendLimiter.Prices.SONNET_5);
        assertThat(ClaudeSpendLimiter.Prices.forModel("claude-haiku-5-5")).isEqualTo(ClaudeSpendLimiter.Prices.HAIKU);
        assertThat(ClaudeSpendLimiter.Prices.forModel("claude-opus-5-5")).isEqualTo(ClaudeSpendLimiter.Prices.CONSERVATIVE);
        assertThat(ClaudeSpendLimiter.Prices.forModel(null)).isEqualTo(ClaudeSpendLimiter.Prices.CONSERVATIVE);
    }

    // --- Value placeholders keep contact details and identifiers in Waypoint -----------------------------------------

    @Test
    void contactDetailsAndIdentifiersBecomePlaceholdersAndAreFilledBack() {
        Map<String, String> vault = new java.util.LinkedHashMap<>();
        String text = "Ravi: Employee ID: WPT-1002; work email ravi.teja@example.test; phone +1 415 555 0100; "
                + "submitted 2026-11-03; again WPT-1002.";
        String sent = WaviDataMinimizer.withValuePlaceholders(text, vault);
        assertThat(sent).doesNotContain("WPT-1002").doesNotContain("ravi.teja@").doesNotContain("555 0100")
                .contains("2026-11-03");
        assertThat(WaviDataMinimizer.sensitiveShape(WaviDataMinimizer.minimize(sent))).isNull();
        assertThat(vault).hasSize(3);
        assertThat(WaviDataMinimizer.fillValuePlaceholders(sent, vault)).isEqualTo(text);
        Function<String, String> fill = answer -> WaviDataMinimizer.fillValuePlaceholders(answer, vault);
        String idToken = vault.entrySet().stream().filter(entry -> entry.getValue().equals("WPT-1002"))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        // The same value always has the same placeholder, and a placeholder Waypoint never issued stays as written.
        assertThat(sent.split(java.util.regex.Pattern.quote(idToken), -1)).hasSize(3);
        assertThat(fill.apply("Their ID is " + idToken + "; [[V9]] is not one of ours."))
                .isEqualTo("Their ID is WPT-1002; [[V9]] is not one of ours.");
    }
}
