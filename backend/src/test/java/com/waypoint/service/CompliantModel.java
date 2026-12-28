package com.waypoint.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test support: a scripted model that follows the answer contract (WaviAgentLoop rule 14) the way a compliant model
 * does - its final answer begins with a Basis line citing every result it read in this turn, or "Basis: none" when it
 * read nothing. Tests of the loop's other mechanics (privacy, roles, continuity) use it so their scripts need no Basis
 * lines; tests of the contract itself use their scripts unwrapped. A scripted answer that already has a Basis line is
 * left exactly as written.
 */
final class CompliantModel {

    private static final Pattern RESULT = Pattern.compile("Result (R\\d+) - status");

    private CompliantModel() {
    }

    interface ReviewStub extends ClaudeChatClient.ToolConversation { }

    static ClaudeChatClient.ToolConversation cite(ClaudeChatClient.ToolConversation model) {
        return (system, messages, tools, allowTools, maxOutputTokens) -> {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                if (model instanceof ReviewStub) return model.next(system, messages, tools, allowTools, maxOutputTokens);
                String verdict = reviewVerdict(String.valueOf(messages));
                return new ClaudeChatClient.ToolTurn(verdict, List.of(), List.of(), ClaudeChatClient.RouteUsage.NONE, "review-stub");
            }
            ClaudeChatClient.ToolTurn turn = model.next(system, messages, tools, allowTools, maxOutputTokens);
            if (turn == null || turn.wantsTools() || turn.text() == null || turn.text().contains("Basis:")) return turn;
            String text = basisFor(messages) + "\n" + turn.text();
            return new ClaudeChatClient.ToolTurn(text, turn.calls(), List.of(Map.of("type", "text", "text", text)),
                    turn.usage(), turn.model());
        };
    }

    private static final Pattern FIGURE = Pattern.compile("\\d+(?:[.,]\\d+)?");

    /**
     * A strict stand-in reviewer: it does not approve by keyword. An answer citing nothing is conversation; an answer
     * citing results is supported only when every figure it states appears in those cited results, else UNSUPPORTED.
     */
    static String reviewVerdict(String input) {
        int answerAt = input.indexOf("Proposed answer: ");
        int citedAt = input.indexOf("Cited results:");
        if (answerAt < 0 || citedAt < answerAt) return "UNSUPPORTED";
        String answer = input.substring(answerAt + 17, citedAt);
        String cited = input.substring(citedAt);
        boolean record = cited.contains("status FOUND") || cited.contains("status NONE") || cited.contains("status PARTIAL")
                || cited.contains("status EARLIER")
                || cited.contains("status POLICY");
        boolean guidance = cited.contains("status GUIDANCE");
        if (!record && !guidance) return cited.contains("cites none") ? "UNSUPPORTED" : "CONVERSATION";
        for (Matcher figure = FIGURE.matcher(answer); figure.find(); ) {
            if (!cited.contains(figure.group())) return "UNSUPPORTED";
        }
        return record ? "RECORD_SUPPORTED" : "GUIDANCE_SUPPORTED";
    }

    /** "Basis: R1, R2" for every result in this request (replayed history holds no results), else "Basis: none". */
    static String basisFor(List<Map<String, Object>> messages) {
        Set<String> ids = new LinkedHashSet<>();
        for (Map<String, Object> message : messages) {
            if (!(message.get("content") instanceof List<?> blocks)) continue;
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                    for (Matcher id = RESULT.matcher(String.valueOf(map.get("content"))); id.find(); ) ids.add(id.group(1));
                }
            }
        }
        return ids.isEmpty() ? "Basis: none" : "Basis: " + String.join(", ", new ArrayList<>(ids));
    }
}
