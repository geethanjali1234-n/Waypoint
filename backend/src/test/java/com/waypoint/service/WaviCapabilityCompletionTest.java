package com.waypoint.service;

import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE, no paid calls. Capability-level behaviour of the agent loop's execution budget and record-tool sizes:
 * <ol>
 *   <li>records the user already waited for are composed into one final, verified answer (tools disabled) when the
 *       deadline passes during a read and the verification reserve still has room - never discarded;</li>
 *   <li>without room to write and verify that answer, the turn is declined, never answered unverified;</li>
 *   <li>record tools may return up to the loop's per-result limit, so an organization-sized list arrives in one read;
 *       every other tool stays at the user-visible reply limit.</li>
 * </ol>
 */
class WaviCapabilityCompletionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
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

    /** A scripted model whose first, tool-requesting turn is slow - as a slow read would be. */
    private static final class SlowFirstRead implements ClaudeChatClient.ToolConversation, CompliantModel.ReviewStub {
        final List<Boolean> toolsAllowed = new ArrayList<>();
        final AtomicInteger reviews = new AtomicInteger();
        private final long firstTurnMillis;

        SlowFirstRead(long firstTurnMillis) {
            this.firstTurnMillis = firstTurnMillis;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                reviews.incrementAndGet();
                return new ClaudeChatClient.ToolTurn(CompliantModel.reviewVerdict(String.valueOf(messages)), List.of(),
                        List.of(), ClaudeChatClient.RouteUsage.NONE, "review");
            }
            toolsAllowed.add(allowTools);
            if (toolsAllowed.size() == 1) {
                pause(firstTurnMillis);
                return use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"));
            }
            // A model asked to answer with tools disabled answers; one still allowed tools keeps reading.
            return allowTools ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-30/2026-12-06"))
                    : say("No timesheets were found for this week, 2026-12-07 to 2026-12-13.\nBasis: R1");
        }

        private static void pause(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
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

    private static WaviAgentLoop.Settings withDeadline(Duration deadline) {
        WaviAgentLoop.Settings defaults = WaviAgentLoop.Settings.defaults(true);
        return new WaviAgentLoop.Settings(true, defaults.maxModelCalls(), defaults.maxToolCalls(), deadline,
                defaults.maxOutputTokens(), defaults.maxTotalTokens(), defaults.maxToolResultChars(),
                defaults.maxTotalToolChars(), defaults.maxHistoryMessages(), defaults.perUserPerHour(),
                defaults.maxConcurrent(), defaults.breakerThreshold(), defaults.breakerPause());
    }

    private static WaviAgentLoop.Outcome run(ClaudeChatClient.ToolConversation model, Duration deadline, Duration reserve) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, options);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, ALLOW, withDeadline(deadline), Clock.systemUTC());
        loop.useVerificationReserve(reserve);
        world.service.useAgentLoop(loop);
        return loop.run(world.actor, "who submitted timesheets this week?", List.of(), null, TODAY,
                world.service.toolLayer());
    }

    @Test
    void readsThatFinishPastTheDeadlineAreComposedIntoOneVerifiedAnswer() {
        SlowFirstRead claude = new SlowFirstRead(400);
        WaviAgentLoop.Outcome outcome = run(claude, Duration.ofMillis(300), Duration.ofSeconds(5));

        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("2026-12-07 to 2026-12-13");
        assertThat(claude.toolsAllowed).as("the composing call may not start another read").containsExactly(true, false);
        assertThat(claude.reviews.get()).as("the composed answer is still verified").isEqualTo(1);
    }

    @Test
    void withoutRoomToWriteAndVerifyTheAnswerTheTurnIsDeclined() {
        SlowFirstRead claude = new SlowFirstRead(400);
        WaviAgentLoop.Outcome outcome = run(claude, Duration.ofMillis(300), Duration.ZERO);

        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.DECLINED);
        assertThat(outcome.reason()).isEqualTo("deadline");
        assertThat(claude.toolsAllowed).as("no answer call is started").containsExactly(true);
        assertThat(claude.reviews.get()).isZero();
    }

    @Test
    void withinTheDeadlineTheModelMayKeepReading() {
        SlowFirstRead claude = new SlowFirstRead(0);
        WaviAgentLoop.Outcome outcome = run(claude, Duration.ofSeconds(20), Duration.ofSeconds(8));

        assertThat(claude.toolsAllowed.getFirst()).isTrue();
        assertThat(claude.toolsAllowed.get(1)).as("no early compose while time remains").isTrue();
        assertThat(claude.toolsAllowed.getLast()).as("the final call answers").isFalse();
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
    }

    @Test
    void recordToolsMayReturnAnOrganizationSizedPageOtherToolsStayAtTheReplyLimit() {
        assertThat(WaviAgentLoop.MAX_TOOL_RESULT_CHARS).isEqualTo(WaviAgentLoop.Settings.defaults(true).maxToolResultChars());
        for (String tool : WaviRecordTools.NAMES) {
            assertThat(WaviToolLayer.replyLimit(tool)).as(tool).isEqualTo(WaviAgentLoop.MAX_TOOL_RESULT_CHARS);
        }
        assertThat(WaviToolLayer.replyLimit(WaviTools.FIND_PEOPLE)).isEqualTo(WaviToolLayer.MAX_REPLY_CHARS);
        assertThat(WaviToolLayer.replyLimit(null)).isEqualTo(WaviToolLayer.MAX_REPLY_CHARS);
        assertThat(WaviRecordTools.PAGE_CHARS).isLessThan(WaviAgentLoop.MAX_TOOL_RESULT_CHARS)
                .isGreaterThan(WaviToolLayer.MAX_REPLY_CHARS);
        assertThat(WaviAgentLoop.Settings.defaults(true).maxOutputTokens()).isEqualTo(WaviAgentLoop.MAX_OUTPUT_TOKENS);
    }
}
