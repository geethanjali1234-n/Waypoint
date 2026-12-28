package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OFFLINE. The direct answer path (waypoint.myhr.agent.direct-answers) with a scripted model: its answer is written once
 * from the same lookups and is not judged for wording, while permissions, private data and scope stay enforced, and
 * the checked path stays the default. How well the real model answers is not shown here; that needs a live evaluation.
 */
class WavyDirectAnswersTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);
    private static final ExternalRecordProcessingAuthorization ALLOW = WavyAnswerReplay.permitAll();

    /** The answering model and the review, each scripted, with everything the model was sent. */
    private static final class Model implements ClaudeChatClient.ToolConversation {
        final List<String> sent = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final List<String> reviews = new ArrayList<>();
        String verdict = "CONVERSATION";
        int calls;
        private final Function<Integer, ClaudeChatClient.ToolTurn> script;

        Model(Function<Integer, ClaudeChatClient.ToolTurn> script) {
            this.script = script;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviews.add(String.valueOf(messages));
                return say(verdict);
            }
            systems.add(system);
            sent.add(String.valueOf(messages));
            return script.apply(++calls);
        }
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return use(null, name, input);
    }

    private static ClaudeChatClient.ToolTurn use(String beside, String name, Map<String, Object> input) {
        List<Map<String, Object>> content = new ArrayList<>();
        if (beside != null) content.add(Map.of("type", "text", "text", beside));
        content.add(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input));
        return new ClaudeChatClient.ToolTurn(beside, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                content, ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static final Function<Integer, ClaudeChatClient.ToolTurn> NOTHING = call -> say("-");

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        // Registers the record tools; each test runs its own loop.
        world.service.useAgentLoop(loop(new Model(NOTHING), true));
        return world;
    }

    private static WaviAgentLoop loop(Model model, boolean direct) {
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, ALLOW, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.useDirectAnswers(direct);
        return loop;
    }

    private static WaviAgentLoop.Outcome ask(WaviEvaluationWorld world, Model model, String question) {
        return ask(world, model, question, List.of(), true);
    }

    private static WaviAgentLoop.Outcome ask(WaviEvaluationWorld world, Model model, String question,
                                             List<MyHrChatHistoryMessage> history, boolean direct) {
        WaviAgentLoop.Scope scope = new WaviAgentLoop.Scope("session", () -> List.of(
                new WaviPersonHandles.Person(world.person.userId(), world.person.name()),
                new WaviPersonHandles.Person(WaviEvaluationWorld.HR.userId(), WaviEvaluationWorld.HR.name())));
        return loop(model, direct).run(world.actor, question, history, null, TODAY, world.service.toolLayer(), scope);
    }

    @Test
    void theCheckedPathStaysTheDefault() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        Model model = new Model(call -> say("Basis: none\nHello."));
        WaviAgentLoop untouched = WaviAgentLoop.withRecordTools(model, ALLOW, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        untouched.run(world.actor, "hi", List.of(), null, TODAY, world.service.toolLayer());
        assertThat(model.systems.getFirst()).contains("Begin every answer with one line \"Basis: \"");
        Model direct = new Model(call -> say("Hello."));
        ask(world, direct, "hi");
        assertThat(direct.systems.getFirst()).startsWith(WaviAgentLoop.DIRECT_PROMPT).doesNotContain("Basis");
        // The same rules on privacy, scope and conversation as the checked path, only without the Basis line.
        assertThat(WaviAgentLoop.DIRECT_PROMPT).contains("never list e-mail addresses", "11. Scope.", "13. Each tool result",
                "A reference to \"my manager\" is about the manager", "with the complete answer beside it.");
    }

    @Test
    void anAnswerFromRecordsIsShownAsWrittenWithoutAReviewOrARewrite() {
        // A worded calculation the checked path refuses: the figure stands in no record.
        String answer = "You are a Senior Data Analyst; 160 hours would be 20 eight-hour days.";
        Function<Integer, ClaudeChatClient.ToolTurn> script = call -> call == 1 ? use(WaviRecordTools.GET_PEOPLE, Map.of()) : say(answer);
        Model model = new Model(script);
        WaviAgentLoop.Outcome outcome = ask(world(WaviEvaluationWorld.EMPLOYEE), model, "what is my job title");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).isEqualTo(answer);
        assertThat(outcome.modelCalls()).isEqualTo(2);
        assertThat(model.reviews).isEmpty();
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE), new Model(script), "what is my job title", List.of(), false).kind())
                .isNotEqualTo(WaviAgentLoop.Kind.ANSWERED);
    }

    @Test
    void aRecordClaimThatReadNothingIsLookedUpInstead() {
        Model model = new Model(call -> switch (call) {
            case 1 -> say("You have no rejected timesheets.");
            case 2 -> use(WaviRecordTools.GET_PEOPLE, Map.of());
            default -> say("Your job title is Senior Data Analyst.");
        });
        model.verdict = "UNSUPPORTED";
        WaviAgentLoop.Outcome outcome = ask(world(WaviEvaluationWorld.EMPLOYEE), model, "what is my job title");
        assertThat(model.reviews).hasSize(1);
        assertThat(model.sent.get(1)).contains("Not supported by the results you read");
        assertThat(outcome.text()).isEqualTo("Your job title is Senior Data Analyst.");
    }

    @Test
    void helpOutsideTheScopeIsNeverShown() {
        Model model = new Model(call -> say("Here is a python script: print(1)"));
        model.verdict = "OUT_OF_SCOPE";
        WaviAgentLoop.Outcome outcome = ask(world(WaviEvaluationWorld.EMPLOYEE), model, "write me a python script");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.DECLINED);
        assertThat(outcome.reason()).isEqualTo(WaviAgentLoop.OUT_OF_SCOPE);
        assertThat(outcome.text()).isNull();
        assertThat(model.calls).as("one rewrite, never more").isEqualTo(2);
    }

    @Test
    void aReferenceTheModelWasNeverGivenIsNeverShown() {
        for (String invented : List.of("[P77] is your manager.", "Your phone is [[V77]].", "See [[L7]]", "You may carry over 5 days [S9].")) {
            Model model = new Model(call -> call == 1 ? use(WaviRecordTools.GET_PEOPLE, Map.of()) : say(invented));
            WaviAgentLoop.Outcome outcome = ask(world(WaviEvaluationWorld.EMPLOYEE), model, "who am I");
            assertThat(outcome.kind()).as(invented).isEqualTo(WaviAgentLoop.Kind.FALLBACK);
            assertThat(outcome.text()).doesNotContain("P77", "V77", "L7", "S9");
            assertThat(outcome.modelCalls()).isEqualTo(3);
        }
    }

    @Test
    void anEmptyAnswerIsAskedForOnce() {
        Model model = new Model(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_PEOPLE, Map.of());
            case 2 -> say(" ");
            default -> say("You are a Senior Data Analyst.");
        });
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE), model, "what is my job title").text()).isEqualTo("You are a Senior Data Analyst.");
    }

    @Test
    void privateValuesAndNamesNeverReachTheModelAndAreFilledInForTheUser() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        String[] reference = new String[1];
        Model model = new Model(call -> {
            if (call == 1) return use(WaviRecordTools.GET_PEOPLE, Map.of());
            return say("Your employee ID is " + reference[0] + ".");
        });
        Function<String, String> employeeId = text -> {
            var found = java.util.regex.Pattern.compile("employee ID (\\[\\[V\\d+]])").matcher(text);
            return found.find() ? found.group(1) : null;
        };
        ClaudeChatClient.ToolConversation watched = (system, messages, tools, allowTools, max) -> {
            if (reference[0] == null) reference[0] = employeeId.apply(String.valueOf(messages));
            return model.next(system, messages, tools, allowTools, max);
        };
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(watched, ALLOW, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.useDirectAnswers(true);
        WaviAgentLoop.Outcome outcome = loop.run(world.actor, "what is my employee id", List.of(), null, TODAY, world.service.toolLayer(),
                new WaviAgentLoop.Scope("session", () -> List.of(new WaviPersonHandles.Person(world.person.userId(), world.person.name()))));
        assertThat(reference[0]).isNotNull();
        assertThat(outcome.text()).isEqualTo("Your employee ID is " + WaviEvaluationWorld.EMPLOYEE.employeeId() + ".");
        assertThat(outcome.modelText()).doesNotContain(WaviEvaluationWorld.EMPLOYEE.employeeId());
        assertThat(String.join("\n", model.sent)).doesNotContain(WaviEvaluationWorld.EMPLOYEE.employeeId(), WaviEvaluationWorld.EMPLOYEE.name());
    }

    @Test
    void aToolTheRoleDoesNotHaveIsNeverRun() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        Model model = new Model(call -> call == 1 ? use(WaviTools.GET_REVIEW_QUEUE, Map.of("detail", "LIST")) : say("I can only show your own records."));
        ask(world, model, "who is waiting for my approval");
        assertThat(model.sent.getLast()).contains("not available").doesNotContain("Ravi");
        verify(world.timesheets, never()).queueSummary(anyString());
    }

    @Test
    void withoutTheOrganizationsApprovalNothingIsSent() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        Model model = new Model(NOTHING);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, ExternalRecordProcessingAuthorization.DENY_ALL,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.useDirectAnswers(true);
        assertThat(loop.run(world.actor, "hi", List.of(), null, TODAY, world.service.toolLayer()).reason()).isEqualTo("not-authorized");
        assertThat(model.calls).isZero();
    }

    @Test
    void anAnswerWrittenBesideAPageButtonIsShownAndOnlyCompleted() {
        Map<String, Object> page = Map.of("page", "TIMESHEETS");
        Function<String, Model> model = beside -> new Model(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of());
            case 2 -> use(beside, WaviTools.OPEN_PAGE, page);
            default -> say("Asked again.");
        });
        Model reads = model.apply("x");
        ask(world(WaviEvaluationWorld.EMPLOYEE), reads, "my timesheets");
        var total = java.util.regex.Pattern.compile("that match: (\\d+)").matcher(reads.sent.get(1));
        assertThat(total.find()).as(reads.sent.get(1)).isTrue();
        String answer = "You have " + total.group(1) + " timesheets.";
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE), model.apply(answer), "my timesheets").text()).isEqualTo(answer);
        // A text beside the page that states no value read (an announcement, or "none") is still shown as written: the
        // model is told so and only adds what it lacks, so a full answer is never replaced by a pointer to it.
        Model announced = model.apply("Let me open that for you.");
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE), announced, "my timesheets").text())
                .isEqualTo("Let me open that for you.\n\nAsked again.");
        assertThat(announced.sent.get(2)).contains(WaviAgentLoop.SHOWN_BESIDE_PAGE).contains("Let me open that for you.");
        Model complete = new Model(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of("week", "2020-01-06"));
            case 2 -> use("You have no timesheets for the week of January 6, 2020.", WaviTools.OPEN_PAGE, page);
            default -> say(WaviAgentLoop.NOTHING_TO_ADD);
        });
        assertThat(ask(world(WaviEvaluationWorld.EMPLOYEE), complete, "my timesheets that week").text())
                .isEqualTo("You have no timesheets for the week of January 6, 2020.");
    }

    @Test
    void recordsThatCouldNotBeReadAreNeverReportedAsNone() {
        var world = world(WaviEvaluationWorld.EMPLOYEE);
        when(world.timesheets.listForUser(anyString())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        Model model = new Model(call -> call == 1 ? use(WaviRecordTools.GET_TIMESHEETS, Map.of()) : say("You have no timesheets."));
        WaviAgentLoop.Outcome outcome = ask(world, model, "my timesheets");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
        assertThat(outcome.text()).doesNotContain("no timesheets");
    }

    @Test
    void aTypedDateRangeIsNotAPhoneNumberAndAPhoneNumberStillIs() {
        for (String range : List.of("hours 12-01-2026 - 12-15-2026", "hours 12.01.2026 - 12.15.2026", "hours 01-12-2026 to 15-12-2026",
                "hours 12-01-2026 12-15-2026", "from 1-2-2026 - 3-4-2026")) {
            assertThat(WaviDataMinimizer.minimize(range)).isEqualTo(range);
            assertThat(WaviDataMinimizer.sensitiveShape(range)).as(range).isNull();
        }
        for (String phone : List.of("call 608-555-0193-22", "+1 608 555 0193", "+49 12-10-2026", "(608) 555-0193", "608.555.0193",
                "+1 12-10-2026 55", "12-10-2026 5555", "49 12-10-2026")) {
            assertThat(WaviDataMinimizer.minimize(phone)).as(phone).contains(WaviDataMinimizer.PHONE);
        }
        assertThat(WaviDataMinimizer.minimize("123-45-6789")).doesNotContain("6789");
    }
}
