package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrTimesheetReportResponse;
import com.waypoint.dto.myhr.MyHrTimesheetReportSummary;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OFFLINE, no paid calls. The common mechanisms behind the December 8 manual run, replayed through the real loop, tools
 * and verifier. The scripted model is not Sonnet: these tests show the server side is correct, not that live answers are.
 */
class WaviDecember8RegressionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 8);
    private static final WaviAgentLoop.Settings DEFAULTS = WaviAgentLoop.Settings.defaults(true);
    private static final ExternalRecordProcessingAuthorization ALLOW = new ExternalRecordProcessingAuthorization() {
        @Override
        public boolean permits(String organization, UserRole role) {
            return true;
        }

        @Override
        public boolean permitsPersonNames(String organization, UserRole role) {
            return true;
        }
    };

    /**
     * A scripted answering model plus a review that behaves like Sonnet 5.5: thinking cannot be turned off and counts
     * toward max_tokens, so a review given too small a limit is cut off (the client throws TRUNCATED) before its verdict.
     */
    private static final class SonnetLike implements ClaudeChatClient.ToolConversation {
        static final int THINKING_TOKENS = 300;
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final List<Integer> reviewLimits = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final AtomicInteger answerCalls = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> answers;
        private final String verdict;

        SonnetLike(String verdict, Function<Integer, ClaudeChatClient.ToolTurn> answers) {
            this.verdict = verdict;
            this.answers = answers;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviewLimits.add(max);
                if (max < THINKING_TOKENS + 16) {
                    throw new ClaudeChatClient.ClaudeIncompleteResponseException(
                            ClaudeChatClient.IncompleteReason.TRUNCATED);
                }
                return say(verdict);
            }
            requests.add(List.copyOf(messages));
            systems.add(system);
            return answers.apply(answerCalls.incrementAndGet());
        }
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviAgentLoop.Outcome run(WaviEvaluationWorld.Person person, ClaudeChatClient.ToolConversation model,
                                             String question) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, options);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, ALLOW, DEFAULTS, Clock.systemUTC());
        world.service.useAgentLoop(loop);
        return loop.run(world.actor, question, List.of(), null, TODAY, world.service.toolLayer());
    }

    // --- 1. The evidence review must be able to finish (every December 8 generic failure) ----------------------------

    @Test
    void aConfirmationReplyIsNotLostToACutOffReview() {
        // "YES" after Wavy asked which year was meant: answered as conversation, which the review must confirm.
        SonnetLike sonnet = new SonnetLike("CONVERSATION", call -> say("Thanks for confirming. Which timesheet period "
                + "should I check for you?\nBasis: none"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.EMPLOYEE, sonnet, "yes");
        assertThat(sonnet.reviewLimits).isNotEmpty().allMatch(limit -> limit >= DEFAULTS.maxOutputTokens());
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
    }

    @Test
    void anEmptyResultAnswerIsNotLostToACutOffReview() {
        // "Which of my requests are still pending?" answered from empty reads: only the review can confirm absence.
        SonnetLike sonnet = new SonnetLike("RECORD_SUPPORTED", call -> call == 1
                ? use(WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, Map.of("whose", "MINE", "status", "PENDING"))
                : say("You have no pending profile change requests.\nBasis: R1"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.EMPLOYEE, sonnet, "which of my requests r still pending");
        assertThat(sonnet.reviewLimits).allMatch(limit -> limit >= DEFAULTS.maxOutputTokens());
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isNotEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
    }

    @Test
    void aReviewThatRejectsStillRejects() {
        // The review keeps its authority: an answer it finds unsupported is not shown.
        SonnetLike sonnet = new SonnetLike("UNSUPPORTED", call -> say("Your manager approved everything yesterday.\nBasis: none"));
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.EMPLOYEE, sonnet, "did my manager approve everything?");
        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.UNVERIFIED);
        assertThat(outcome.text()).doesNotContain("approved everything");
    }

    // --- 2. Metric definitions travel with the figures ---------------------------------------------------------------

    @Test
    void theReportTotalCarriesItsDefinitionAndIsNeverHoursOverview() {
        VerifiedMyHrActor hr = TestActors.actor("hr-a1", WaviEvaluationWorld.ORG, UserRole.HR);
        var sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheetReport(eq(hr), any(), any(), anyInt())).thenReturn(new MyHrTimesheetReportResponse(
                List.of(), 0, 20, 13, 1, new MyHrTimesheetReportSummary(4, 13, new BigDecimal("326.00"), 1, 7, 4, 1, 8),
                List.of(), List.of(), List.of()));
        WaviTool report = WaviRecordTools.catalog(sources).stream()
                .filter(tool -> tool.name().equals(WaviRecordTools.GET_TIMESHEET_REPORT)).findFirst().orElseThrow();
        var arguments = report.schema().validate(Map.of("period", "2026-11-01/2026-11-30"), TODAY).arguments();
        WaviToolResult result = report.execute(hr, arguments, new WaviTool.Context(TODAY));
        // The definition is on the shareable totals line itself: what Claude may state carries what it means.
        assertThat(result.evidence().shareableSummary()).contains("326.00", "all statuses including draft and rejected",
                "not Hours Overview");
    }

    // --- 3. Procedure, not only a page --------------------------------------------------------------------------------

    @Test
    void aResultTellsClaudeWhichPageButtonItBringsSoGuidanceIsExplained() {
        SonnetLike sonnet = new SonnetLike("RECORD_SUPPORTED", call -> call == 1
                ? use(WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of("type", "LCA"))
                : say("LCA is one of the document types you can request; HR or a company admin uploads it to your "
                        + "request.\nBasis: R1"));
        run(WaviEvaluationWorld.EMPLOYEE, sonnet, "how do i get an LCA?");
        assertThat(String.valueOf(sonnet.requests.get(1))).contains("Page button shown with this result: Document Requests");
    }

    // --- 4. Relevance and privacy of withheld results ----------------------------------------------------------------
    // Withheld rows (shown when the answer rests on them, not appended to an answer written from other results) are
    // covered with real report fixtures in WaviRecordToolsTest.


    @Test
    void privateValuesAreOfferedOnlyWhenAsked() {
        SonnetLike sonnet = new SonnetLike("CONVERSATION", call -> say("Hello!\nBasis: none"));
        run(WaviEvaluationWorld.HR, sonnet, "hi");
        // The rule is in the instructions every answer is written under.
        assertThat(sonnet.systems.getFirst()).contains("Include such a value only when the user asked for it",
                "never list e-mail addresses");
    }
}
