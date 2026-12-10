package com.waypoint.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline checks (a local stub server, no paid call) of the two execution corrections of December 9: the cacheable
 * request layout and the removal of internal result references from user-facing answers.
 */
class WaviPromptCachingAndReferenceTest {

    private static final String FIXED = "Fixed agent instructions that never change between requests.";

    private HttpServer server;
    private final List<String> bodies = new ArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    // --- request layout -------------------------------------------------------------------------------------------------

    @Test
    void theFixedSystemPromptIsIdenticalAcrossDatesRolesAndPreviousTurns() {
        String monday = system("2026-12-07", "an Employee", " The previous turn used the tool get_timesheets.");
        String tuesday = system("2026-12-08", "a Company Admin", "");
        var first = ClaudeChatClient.systemBlocks(monday);
        var second = ClaudeChatClient.systemBlocks(tuesday);
        assertThat(first).hasSize(2);
        assertThat(first.get(0).get("text")).isEqualTo(second.get(0).get("text")).isEqualTo(FIXED);
        assertThat(first.get(0)).containsKey("cache_control");
        assertThat(first.get(1)).doesNotContainKey("cache_control");
        assertThat((String) first.get(1).get("text")).contains("2026-12-07", "an Employee", "get_timesheets");
        assertThat((String) first.get(0).get("text")).doesNotContain("2026-12-07");
    }

    @Test
    void aPromptWithoutRequestContextIsStillCachedWhole() {
        var blocks = ClaudeChatClient.systemBlocks(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT);
        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0)).containsKey("cache_control");
        assertThat(blocks.get(0).get("text")).isEqualTo(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT);
    }

    @Test
    void theLastMessageCarriesTheConversationBreakpointWithoutChangingTheCallersMessages() {
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "user", "content", "How many hours did I work in November?"),
                Map.of("role", "assistant", "content", List.of(Map.of("type", "tool_use", "id", "t1", "name", "get_timesheets",
                        "input", Map.of()))),
                Map.of("role", "user", "content", List.of(Map.of("type", "tool_result", "tool_use_id", "t1", "content", "rows"))));
        var marked = ClaudeChatClient.withConversationBreakpoint(messages);
        @SuppressWarnings("unchecked")
        var lastBlocks = (List<Map<String, Object>>) marked.get(2).get("content");
        assertThat(lastBlocks.get(0)).containsEntry("cache_control", Map.of("type", "ephemeral"))
                .containsEntry("tool_use_id", "t1");
        assertThat(marked.get(0)).isSameAs(messages.get(0));
        @SuppressWarnings("unchecked")
        var original = (List<Map<String, Object>>) messages.get(2).get("content");
        assertThat(original.get(0)).doesNotContainKey("cache_control");

        var text = ClaudeChatClient.withConversationBreakpoint(List.of(Map.of("role", "user", "content", "hello")));
        assertThat(text.get(0).get("content")).isEqualTo(List.of(Map.of("type", "text", "text", "hello",
                "cache_control", Map.of("type", "ephemeral"))));
        var thinking = List.<Map<String, Object>>of(Map.of("role", "assistant", "content",
                List.of(Map.of("type", "thinking", "thinking", "x", "signature", "s"))));
        assertThat(ClaudeChatClient.withConversationBreakpoint(thinking)).isSameAs(thinking);
    }

    @Test
    void theRequestSentToClaudeUsesTheCacheableLayout(@TempDir Path dir) throws Exception {
        ClaudeChatClient client = client(dir);
        var tool = new ClaudeChatClient.ToolDefinition("get_timesheets", "Timesheets", Map.of("type", "object"));
        String system = system("2026-12-09", "an Employee", "");
        try (var mocked = syntheticReservation()) {
            client.converse(system, List.of(Map.of("role", "user", "content", "hello")), List.of(tool), true, 512);
            client.converse(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT, List.of(Map.of("role", "user", "content", "review")),
                    List.of(), false, 512);
        }
        JsonNode agent = new ObjectMapper().readTree(bodies.get(0));
        assertThat(agent.get("system")).hasSize(2);
        assertThat(agent.get("system").get(0).has("cache_control")).isTrue();
        assertThat(agent.get("system").get(1).has("cache_control")).isFalse();
        assertThat(agent.get("messages").get(0).get("content").get(0).get("cache_control").get("type").asText()).isEqualTo("ephemeral");
        JsonNode review = new ObjectMapper().readTree(bodies.get(1));
        assertThat(review.get("system")).hasSize(1);
        assertThat(review.get("messages").get(0).get("content").isTextual()).isTrue(); // one-off check: no breakpoint
    }

    // --- internal references ---------------------------------------------------------------------------------------------

    @Test
    void internalReferencesAreRemovedFromTheAnswer() {
        Set<String> issued = Set.of("R20", "R21", "R22");
        assertThat(WaviAgentLoop.withoutReadReferences(
                "You have five items to act on (R20, R21). Your Nov 16-22 timesheet was rejected [R22].", issued))
                .isEqualTo("You have five items to act on. Your Nov 16-22 timesheet was rejected.");
        assertThat(WaviAgentLoop.withoutReadReferences("As shown in R20 and R21, two requests wait on you.", issued))
                .isEqualTo("Two requests wait on you.");
        assertThat(WaviAgentLoop.withoutReadReferences("Based on R21 you worked 70 approved hours.", issued))
                .isEqualTo("You worked 70 approved hours.");
        assertThat(WaviAgentLoop.withoutReadReferences("Your hours. Per R20, the timesheet is approved.", issued))
                .isEqualTo("Your hours. The timesheet is approved.");
        // References from an earlier turn are internal too; a mid-sentence one is removed without other changes.
        assertThat(WaviAgentLoop.withoutReadReferences("The draft from R3 is still open.", issued))
                .isEqualTo("The draft is still open.");
        // A bracketed reference is internal even when nothing was read in this turn.
        assertThat(WaviAgentLoop.withoutReadReferences("Nothing new (R4).", Set.of())).isEqualTo("Nothing new.");
    }

    @Test
    void ordinaryTextThatLooksSimilarIsKept() {
        Set<String> issued = Set.of("R1", "R2");
        String text = "Submit form R40 to HR; employee WRAGT003 works in room r2.\n- Line one\n  - indented item";
        assertThat(WaviAgentLoop.withoutReadReferences(text, issued)).isSameAs(text);
        assertThat(WaviAgentLoop.withoutReadReferences("No references here.", issued)).isEqualTo("No references here.");
    }

    // --- helpers ----------------------------------------------------------------------------------------------------------

    private static String system(String date, String role, String previous) {
        LocalDate today = LocalDate.parse(date);
        return FIXED + ClaudeChatClient.SYSTEM_CONTEXT_SEPARATOR + "Today is " + today + " ("
                + today.getDayOfWeek() + "). The signed-in user's role is " + role + "." + previous;
    }

    private ClaudeChatClient client(Path dir) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/messages", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = ("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\","
                    + "\"usage\":{\"input_tokens\":20,\"output_tokens\":5}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages";
        Path ledger = dir.resolve("ledger.txt");
        Files.writeString(ledger, "0.00000000");
        ClaudeChatClient client = new ClaudeChatClient(RestClient.builder().build(), "sk-ant-test-key-0000", url, "claude-sonnet-5");
        client.useAgentModel("claude-sonnet-5", Duration.ofSeconds(5));
        client.useSpendLimiter(new ClaudeSpendLimiter(1.0, ledger, null));
        return client;
    }

    private static org.mockito.MockedStatic<ClaudeSpendLimiter> syntheticReservation() {
        var mocked = org.mockito.Mockito.mockStatic(ClaudeSpendLimiter.class);
        mocked.when(() -> ClaudeSpendLimiter.fromSettings(org.mockito.Mockito.anyDouble(), org.mockito.Mockito.any()))
                .thenCallRealMethod();
        mocked.when(() -> ClaudeSpendLimiter.closed(org.mockito.Mockito.anyDouble())).thenCallRealMethod();
        return mocked;
    }
}
