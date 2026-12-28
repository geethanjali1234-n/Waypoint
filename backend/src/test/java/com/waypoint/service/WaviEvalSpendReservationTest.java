package com.waypoint.service;

import com.waypoint.service.WaviAgentEvalHarness.Budget;
import com.waypoint.service.WaviAgentEvalHarness.BudgetExhausted;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The live evaluation's spending reservation: sized from the request actually sent, never below what that request
 * can cost, and unable to let a run spend past its own allowance or the lifetime cap - whatever the extended-cap
 * approval flag says. Offline only: no request leaves this machine.
 */
class WaviEvalSpendReservationTest {

    private static final Path OUT = Path.of("target", "wavi-eval-reservation");
    private static final String SONNET = WaviAgentEvalHarness.SONNET_MODEL;
    private static final int MAX = WaviAgentEvalHarness.MAX_OUTPUT_TOKENS;

    private static String request(String system, String toolResult, String schemaText) {
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "user", "content", "Show me Ravi Teja's full profile."),
                Map.of("role", "user", "content", List.of(Map.of("type", "tool_result", "tool_use_id", "t1", "content", toolResult))));
        var tool = new ClaudeChatClient.ToolDefinition("get_people", "People the user can see.",
                Map.of("type", "object", "properties", Map.of("person", Map.of("type", "string", "description", schemaText))));
        return WaviAgentEvalHarness.serializedRequest(SONNET, system, messages, List.of(tool), true, MAX);
    }

    /** The reservation is never below the most expensive usage the request could report: every byte a cache write. */
    @Test
    void theReservationCoversTheMostExpensiveUsageTheRequestCanIncur() {
        String body = request("x".repeat(30_000), "row ".repeat(5_000), "a handle");
        BigDecimal worst = WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, body, MAX);
        int bytes = body.getBytes(StandardCharsets.UTF_8).length;
        for (var usage : List.of(new ClaudeChatClient.RouteUsage(0, MAX, bytes + 4_096, 0),
                new ClaudeChatClient.RouteUsage(bytes + 4_096, MAX, 0, 0),
                new ClaudeChatClient.RouteUsage(bytes / 2, MAX, bytes / 2, 4_096))) {
            assertThat(WaviAgentEvalHarness.cost(usage, SONNET)).as(usage.toString()).isLessThanOrEqualTo(worst);
        }
        // Multibyte text is counted in bytes, never characters.
        String wide = request("é".repeat(30_000), "", "");
        assertThat(WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, wide, MAX))
                .isGreaterThan(WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, request("e".repeat(30_000), "", ""), MAX));
    }

    /** System prompt, tool schemas and tool results all count: growing any of them raises the reservation. */
    @Test
    void everyPartOfTheRequestIsReserved() {
        BigDecimal base = WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, request("rules", "r", "s"), MAX);
        for (String bigger : List.of(request("rules".repeat(4_000), "r", "s"), request("rules", "r".repeat(20_000), "s"),
                request("rules", "r", "s".repeat(20_000)))) {
            assertThat(WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, bigger, MAX)).isGreaterThan(base);
        }
        // Even an empty conversation reserves the full output limit and the framing allowance.
        assertThat(base).isGreaterThanOrEqualTo(new BigDecimal("10").multiply(BigDecimal.valueOf(MAX))
                .add(new BigDecimal("2.50").multiply(BigDecimal.valueOf(WaviAgentEvalHarness.REQUEST_OVERHEAD_TOKENS)))
                .divide(BigDecimal.valueOf(1_000_000)));
    }

    @Test
    void aOneHourCacheIsPricedAtItsHigherWriteRateAndUnboundableRequestsAreRefused() {
        String fiveMinute = request("rules", "r", "s");
        String oneHour = fiveMinute.replace("\"rules\"", "\"rules\",\"cache\":{\"ttl\":\"1h\"}");
        assertThat(WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, oneHour, MAX))
                .isGreaterThan(WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, fiveMinute, MAX));
        assertThatThrownBy(() -> WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, "x".repeat(1_000_000), MAX))
                .isInstanceOf(IllegalArgumentException.class);
        // The output limit is not lowered to make a reservation fit: a larger one is refused, not trimmed.
        assertThatThrownBy(() -> WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, fiveMinute, MAX + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Budget ledgerWithEarlierSpend(Path ledger, String spent) {
        Budget earlier = new Budget(new BigDecimal("2.00"), new BigDecimal("2.00"), ledger, "earlier", null, 10, 10, false, SONNET);
        earlier.reserve(new BigDecimal(spent));
        earlier.recordUnknown(new BigDecimal(spent));
        return earlier;
    }

    /** The approved run's exact settings: however requests are charged, this run never passes $0.25. */
    @Test
    void theRunAllowanceCannotBeExceededEvenWithTheExtendedLifetimeCap() throws IOException {
        Files.createDirectories(OUT);
        Path ledger = OUT.resolve("run-cap-ledger.json");
        Files.deleteIfExists(ledger);
        ledgerWithEarlierSpend(ledger, "0.91896964");
        Budget run = new Budget(new BigDecimal("1.16896"), new BigDecimal("2.00"), ledger, "final-gaps", new BigDecimal("0.25"),
                1_000, 1_000, true, SONNET);
        BigDecimal worst = WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, request("x".repeat(40_000), "r".repeat(8_000), "s"), MAX);
        int sent = 0;
        try {
            while (true) {
                run.reserve(worst);
                run.recordUnknown(worst); // charged at its full worst case: the most a request can cost
                sent++;
            }
        } catch (BudgetExhausted stopped) {
            // Lifetime cap and run allowance are both set to the same $0.25 increment: either may stop it first.
            assertThat(stopped.getMessage()).containsAnyOf("allowance", "remaining budget");
        }
        assertThat(sent).isPositive();
        assertThat(run.runSpent()).isLessThanOrEqualTo(new BigDecimal("0.25"));
        assertThat(run.spent()).isLessThanOrEqualTo(new BigDecimal("1.16896"));
        // A refused request is not counted or charged.
        int before = run.requests();
        BigDecimal spentBefore = run.spent();
        assertThatThrownBy(() -> run.reserve(worst)).isInstanceOf(BudgetExhausted.class);
        assertThat(run.requests()).isEqualTo(before);
        assertThat(run.spent()).isEqualByComparingTo(spentBefore);
        // Reopening the ledger under the same run label continues from what this run already spent.
        Budget reopened = new Budget(new BigDecimal("1.16896"), new BigDecimal("2.00"), ledger, "final-gaps",
                new BigDecimal("0.25"), 1_000, 1_000, true, SONNET);
        assertThat(reopened.runSpent()).isEqualByComparingTo(run.runSpent());
        assertThatThrownBy(() -> reopened.reserve(worst)).isInstanceOf(BudgetExhausted.class);
    }

    /** With the lifetime cap at the full approved $2.00, the run allowance alone still stops the run at $0.25. */
    @Test
    void theRunAllowanceAloneStopsTheRun() throws IOException {
        Files.createDirectories(OUT);
        Path ledger = OUT.resolve("run-cap-only-ledger.json");
        Files.deleteIfExists(ledger);
        ledgerWithEarlierSpend(ledger, "0.91896964");
        Budget run = new Budget(new BigDecimal("2.00"), new BigDecimal("2.00"), ledger, "final-gaps", new BigDecimal("0.25"),
                1_000, 1_000, true, SONNET);
        BigDecimal worst = WaviAgentEvalHarness.sizedLiveWorstCase(SONNET, request("x".repeat(40_000), "r".repeat(8_000), "s"), MAX);
        BudgetExhausted stopped = null;
        try {
            while (true) {
                run.reserve(worst);
                run.recordUnknown(worst);
            }
        } catch (BudgetExhausted exhausted) {
            stopped = exhausted;
        }
        assertThat(stopped.getMessage()).contains("this run's allowance $0.25");
        assertThat(run.runSpent()).isLessThanOrEqualTo(new BigDecimal("0.25"));
    }

    /** Outstanding reservations count against both limits until settled; settlement uses the reported usage. */
    @Test
    void reservationsAreHeldUntilReconciledAgainstReportedUsage() throws IOException {
        Files.createDirectories(OUT);
        Path ledger = OUT.resolve("reconcile-ledger.json");
        Files.deleteIfExists(ledger);
        Budget run = new Budget(new BigDecimal("0.25"), new BigDecimal("2.00"), ledger, "reconcile", new BigDecimal("0.25"),
                100, 100, false, SONNET);
        run.reserve(new BigDecimal("0.15"));
        // A second request whose worst case would exceed the allowance alongside the open one is refused.
        assertThatThrownBy(() -> run.reserve(new BigDecimal("0.15"))).isInstanceOf(BudgetExhausted.class);
        var usage = new ClaudeChatClient.RouteUsage(1_000, 500, 10_000, 20_000);
        run.recordActual(usage);
        assertThat(run.spent()).isEqualByComparingTo(WaviAgentEvalHarness.cost(usage, SONNET));
        assertThat(run.remaining()).isEqualByComparingTo(new BigDecimal("0.25").subtract(WaviAgentEvalHarness.cost(usage, SONNET)));
        // With the reservation settled at its actual cost, the next request fits again.
        run.reserve(new BigDecimal("0.15"));
    }

    /** The launcher: the approval flag raises only the lifetime ceiling; the run allowance is separate and bounded. */
    @Test
    void theExtendedCapFlagDoesNotRaiseTheRunAllowance() {
        var properties = new java.util.HashMap<String, String>(Map.of("wavi.live.run", "final-gaps-v1",
                "wavi.live.max-spend-usd", "1.16896", "wavi.live.extended-cap", "approved-2.00",
                "wavi.live.run-max-usd", "0.25", "wavi.live.model", SONNET, "wavi.live.phase", "C"));
        var plan = WaviLiveAgentEvaluation.plan(properties);
        assertThat(plan.runCap()).isEqualByComparingTo("0.25");
        assertThat(plan.cap()).isEqualByComparingTo("1.16896");
        // A run allowance above the lifetime cap, or a lifetime cap above the approved ceiling, is rejected.
        properties.put("wavi.live.run-max-usd", "1.20");
        assertThatThrownBy(() -> WaviLiveAgentEvaluation.plan(properties)).isInstanceOf(AssertionError.class);
        properties.put("wavi.live.run-max-usd", "0.25");
        properties.put("wavi.live.max-spend-usd", "2.01");
        assertThatThrownBy(() -> WaviLiveAgentEvaluation.plan(properties)).isInstanceOf(AssertionError.class);
    }
}
