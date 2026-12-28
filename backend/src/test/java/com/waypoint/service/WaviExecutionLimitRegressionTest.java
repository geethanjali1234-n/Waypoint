package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE regression tests of the shared agent execution path, over the integrated chatbot with SYNTHETIC data and a
 * scripted model that is NOT wrapped in citation injection: what the model writes is exactly what the loop verifies.
 *
 * <p>The defect these pin (logged 2026-12-10 and 2026-12-14): the model spent the whole tool budget in its first call,
 * was still offered tools, wrote its full answer beside a further tool request (text that is never shown), had that
 * request refused, saw its own undisplayed answer echoed back, and then replied with a pointer to it ("shown above")
 * plus page buttons - which passed verification. The scripted model below reproduces that behaviour whenever the loop
 * lets it; the assertions are on the response the user actually receives.
 */
class WaviExecutionLimitRegressionTest {

    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;
    /** Two tool calls in all, so one parallel round spends the budget. */
    private static final WaviAgentLoop.Settings TWO_TOOLS = new WaviAgentLoop.Settings(true, 4, 2, Duration.ofSeconds(20),
            1024, 24_000, 3_000, 9_000, 8, 30, 8, 5, Duration.ofSeconds(60));

    private static final String FULL_ANSWER = "You have 7 items waiting in all: 3 timesheets, 2 profile changes and "
            + "2 document requests.";
    private static final String POINTER = "The pending items are listed above. Use the pages below to review them.";

    /** A model under test: records every request, whether tools were offered, and every evidence review. */
    private static final class Model implements CompliantModel.ReviewStub {
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final List<Boolean> toolsOffered = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger reviews = new AtomicInteger();
        String reviewVerdict;
        private final Function<Model, ClaudeChatClient.ToolTurn> behaviour;

        Model(Function<Model, ClaudeChatClient.ToolTurn> behaviour) {
            this.behaviour = behaviour;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviews.incrementAndGet();
                return say(reviewVerdict != null ? reviewVerdict : CompliantModel.reviewVerdict(String.valueOf(messages)));
            }
            requests.add(List.copyOf(messages));
            toolsOffered.add(allowTools);
            calls.incrementAndGet();
            return behaviour.apply(this);
        }

        int call() {
            return calls.get();
        }

        boolean toolsNow() {
            return toolsOffered.getLast();
        }

        /** Whether any assistant text the model wrote earlier in this turn was given back to it. */
        boolean seesOwnText(String text) {
            for (Map<String, Object> message : requests.getLast()) {
                if (!"assistant".equals(message.get("role"))) continue;
                if (String.valueOf(message.get("content")).contains(text)) return true;
            }
            return false;
        }

        List<String> lastToolResults() {
            List<String> shown = new ArrayList<>();
            for (Map<String, Object> message : requests.getLast()) {
                if (message.get("content") instanceof List<?> blocks) {
                    for (Object block : blocks) {
                        if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                            shown.add(String.valueOf(map.get("content")));
                        }
                    }
                }
            }
            return shown;
        }

        String lastUserMessage() {
            return String.valueOf(requests.getLast().getLast().get("content"));
        }
    }

    private static ClaudeChatClient.ToolCall call(String id, String tool, Map<String, Object> input) {
        return new ClaudeChatClient.ToolCall(id, tool, input);
    }

    /** Tool requests, optionally with text written beside them (as the real model does). */
    private static ClaudeChatClient.ToolTurn use(String besideText, ClaudeChatClient.ToolCall... calls) {
        List<Map<String, Object>> content = new ArrayList<>();
        if (besideText != null) content.add(Map.of("type", "text", "text", besideText));
        for (ClaudeChatClient.ToolCall call : calls) {
            content.add(Map.of("type", "tool_use", "id", call.id(), "name", call.name(), "input", call.input()));
        }
        return new ClaudeChatClient.ToolTurn(besideText, List.of(calls), content, ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private record Fixture(WaviEvaluationWorld world, WaviAgentLoop loop) {
    }

    private static Fixture fixture(WaviEvaluationWorld.Person person, Model model, WaviAgentLoop.Settings settings) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, options);
        // No citation injection: the scripted model's text is verified exactly as written.
        var loop = new WaviAgentLoop(model, ALLOW, settings, Clock.systemUTC());
        world.service.useAgentLoop(loop);
        return new Fixture(world, loop);
    }

    private static String ask(Fixture fixture, String question) {
        return fixture.world().service.chat(fixture.world().actor, question, List.of(), StampedHistory.SESSION).message();
    }

    /**
     * The logged behaviour: every tool it wants in its first call; offered tools again, it writes its whole answer beside
     * another request; once it can see an answer of its own above, it only points to it.
     */
    private static Model claudeLike() {
        return new Model(model -> {
            if (model.call() == 1) {
                return use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()),
                        call("t2", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST")));
            }
            if (model.seesOwnText(FULL_ANSWER)) return say(POINTER);
            if (model.toolsNow() && model.call() == 2) {
                return use(FULL_ANSWER, call("t3", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "PROFILE_CHANGES", "detail", "LIST")));
            }
            return say(FULL_ANSWER);
        });
    }

    // ===== Exhausted tool budget ========================================================================================

    @Test
    void onceTheToolBudgetIsSpentTheNextCallIsAnAnswerCallAndTheUserGetsTheSubstantiveAnswer() {
        Model model = claudeLike();
        var fixture = fixture(WaviEvaluationWorld.HR, model, TWO_TOOLS);
        String visible = ask(fixture, "what is pending for me?");

        assertThat(visible).isEqualTo(FULL_ANSWER);
        assertThat(visible).doesNotContain("above");
        // Tools were offered for the first call only: the budget (2) was spent by it.
        assertThat(model.toolsOffered).containsExactly(true, false);
        assertThat(model.calls).hasValue(2);
    }

    @Test
    void textWrittenBesideAToolRequestIsNeverEchoedBackAsIfTheUserHadSeenIt() {
        // A budget that allows the further read: the text beside it is still never shown, so it is not given back.
        Model model = claudeLike();
        var fixture = fixture(WaviEvaluationWorld.HR, model, WaviAgentLoop.Settings.defaults(true));
        String visible = ask(fixture, "what is pending for me?");

        assertThat(visible).isEqualTo(FULL_ANSWER).doesNotContain("above");
        assertThat(model.calls).hasValue(3);
        // The third request carries the tool requests and their results, not the undisplayed draft.
        assertThat(model.requests.getLast().toString()).contains("tool_use").doesNotContain(FULL_ANSWER);
    }

    @Test
    void aRequestBeyondTheBudgetIsRefusedWithoutRunningAndTheModelIsToldNothingWasShown() {
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()),
                        call("t2", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "COUNT")),
                        call("t3", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "PROFILE_CHANGES", "detail", "COUNT")))
                : say(FULL_ANSWER));
        var fixture = fixture(WaviEvaluationWorld.HR, model, TWO_TOOLS);
        assertThat(ask(fixture, "what is pending for me?")).isEqualTo(FULL_ANSWER);
        assertThat(model.lastToolResults().getLast()).contains("Tool call limit reached")
                .contains("Nothing has been shown to the user yet");
        assertThat(model.toolsOffered).containsExactly(true, false);
    }

    @Test
    void anAnswerReturnedWithAToolRequestWhenNoToolCouldRunIsVerifiedInsteadOfDropped() {
        // A provider that still returns a tool request on an answer call (tool_choice none) does not cost the answer.
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()),
                        call("t2", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "COUNT")))
                : use(FULL_ANSWER, call("t3", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "PROFILE_CHANGES", "detail", "LIST"))));
        var fixture = fixture(WaviEvaluationWorld.HR, model, TWO_TOOLS);
        assertThat(ask(fixture, "what is pending for me?")).isEqualTo(FULL_ANSWER);
        assertThat(model.calls).hasValue(2);
    }

    // ===== Navigation-only and empty answers ============================================================================

    @Test
    void aPointerToElsewhereWithRecordPageButtonsIsRejectedAndCorrectedIntoTheAnswer() {
        // Declared basis: the record tools' own page buttons count as navigation, so a reply that says nothing the
        // records say is not accepted as the answer.
        Model declared = new Model(m -> switch (m.call()) {
            case 1 -> use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()));
            case 2 -> say("Basis: R1\n" + POINTER);
            default -> say("Basis: R1\n" + FULL_ANSWER);
        });
        var fixture = fixture(WaviEvaluationWorld.HR, declared, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "what is pending for me?")).isEqualTo(FULL_ANSWER);
        assertThat(declared.lastUserMessage()).contains("only points to a page")
                .contains("Nothing else has been shown to the user");

        // No Basis line: bound by the server, held to the same check.
        Model undeclared = new Model(m -> switch (m.call()) {
            case 1 -> use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()));
            case 2 -> say(POINTER);
            default -> say(FULL_ANSWER);
        });
        fixture = fixture(WaviEvaluationWorld.HR, undeclared, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "what is pending for me?")).isEqualTo(FULL_ANSWER);
        assertThat(undeclared.lastUserMessage()).contains("only points to a page");
    }

    @Test
    void aPointerThatIsNeverCorrectedEndsInTheHonestFallbackNotAsAnAnswer() {
        Model stubborn = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                : say(POINTER));
        var fixture = fixture(WaviEvaluationWorld.HR, stubborn, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "what is pending for me?")).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
    }

    @Test
    void anEmptyAnswerAfterARecordReadIsNeverShownAsAnAnswer() {
        Model empty = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                : say(""));
        var fixture = fixture(WaviEvaluationWorld.HR, empty, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "what is pending for me?")).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
    }

    @Test
    void aDirectNoIsAnAnswerEvenBesideARecordPageButton() {
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                : say("Basis: R1\nNo, nothing else is assigned to you."));
        var fixture = fixture(WaviEvaluationWorld.HR, model, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "is anything else assigned to me?"))
                .isEqualTo("No, nothing else is assigned to you.");
    }

    // ===== Evidence binding ==============================================================================================

    @Test
    void anAnswerStatingRecordValuesIsBoundToThoseReadsAndNeedsNoExtraModelCall() {
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                : say(FULL_ANSWER));
        var fixture = fixture(WaviEvaluationWorld.HR, model, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "what is pending for me?")).isEqualTo(FULL_ANSWER);
        // Every figure is checked deterministically against the read that states it: no review call is spent.
        assertThat(model.reviews).hasValue(0);
    }

    @Test
    void aFigureNoReadStatesIsRejectedWithOrWithoutABasisLine() {
        for (String answer : List.of("You have 9 items waiting in all.", "Basis: R1\nYou have 9 items waiting in all.")) {
            Model model = new Model(m -> m.call() == 1
                    ? use(null, call("t1", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                    : say(answer));
            var fixture = fixture(WaviEvaluationWorld.HR, model, WaviAgentLoop.Settings.defaults(true));
            assertThat(ask(fixture, "what is pending for me?")).as(answer).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
        }
    }

    @Test
    void anAnswerStatingNoValueOfAnyReadIsNotSupportedMerelyBecauseRecordsWereRetrieved() {
        // Nothing in the answer ties it to a read: the retrieved records do not support it by themselves; its meaning
        // is reviewed (one call), and an unsupported verdict means it is not shown.
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviRecordTools.GET_TIMESHEETS, Map.of()))
                : say("Your timesheets are all approved."));
        model.reviewVerdict = "UNSUPPORTED";
        var fixture = fixture(WaviEvaluationWorld.EMPLOYEE, model, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "are my timesheets done?")).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO);
        assertThat(model.reviews.get()).isPositive();

        // The same answer stands only when the review finds the retrieved records support it.
        Model supported = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviRecordTools.GET_TIMESHEETS, Map.of()))
                : say("Your timesheets are all approved."));
        supported.reviewVerdict = "RECORD_SUPPORTED";
        fixture = fixture(WaviEvaluationWorld.EMPLOYEE, supported, WaviAgentLoop.Settings.defaults(true));
        assertThat(ask(fixture, "are my timesheets done?")).isEqualTo("Your timesheets are all approved.");
        assertThat(supported.reviews).hasValue(1);
    }

    // ===== Mixed disclosure levels =======================================================================================

    @Test
    void withheldRowsAreStillShownWhenAnUnreferencedAnswerAlsoRestsOnAVisibleRead() {
        // One read the model may see (job title) and one kept inside Waypoint (login ID). The answer places neither,
        // so the protected rows are shown by the server after it, never sent to the model.
        Model model = new Model(m -> m.call() == 1
                ? use(null, call("t1", WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "JOB_TITLE")),
                        call("t2", WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "LOGIN_ID")))
                : say("Here are the profile details you asked for."));
        model.reviewVerdict = "RECORD_SUPPORTED";
        var fixture = fixture(WaviEvaluationWorld.EMPLOYEE, model, WaviAgentLoop.Settings.defaults(true));
        String visible = ask(fixture, "what are my job title and login?");
        assertThat(visible).startsWith("Here are the profile details you asked for.")
                .contains("Your login ID is not available in your profile.");
        assertThat(model.requests.toString()).doesNotContain("login ID is not available");
    }

    // ===== Approval consistency ==========================================================================================

    private static final Pattern LISTED = Pattern.compile("(?m)^(\\d+) timesheets? from ");
    private static final Pattern TOTALLED = Pattern.compile("(\\d+) submitted timesheets? to review");

    @Test
    void theReviewQueueListAndTheWorkTotalsCountTheSameTimesheets() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            Model model = new Model(m -> m.call() == 1
                    ? use(null, call("t1", WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST")),
                            call("t2", WaviAgentTools.GET_WORK_TOTALS, Map.of()))
                    : say("Basis: none\nDone."));
            var fixture = fixture(reviewer, model, WaviAgentLoop.Settings.defaults(true));
            ask(fixture, "which timesheets wait for me, and how many items in all?");
            List<String> results = model.lastToolResults();
            Matcher listed = LISTED.matcher(results.get(0));
            Matcher totalled = TOTALLED.matcher(results.get(1));
            assertThat(listed.find()).as(reviewer.name() + ": " + results.get(0)).isTrue();
            assertThat(totalled.find()).as(reviewer.name() + ": " + results.get(1)).isTrue();
            assertThat(listed.group(1)).as(reviewer.name()).isEqualTo(totalled.group(1));
        }
    }
}
