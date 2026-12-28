package com.waypoint.service;

import com.waypoint.exception.UnauthorizedException;
import com.waypoint.security.VerifiedMyHrActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs one router decision: gate, then tool, then output bounds. Exceptions from the underlying services
 * (authorization, data access) propagate unchanged, exactly as on the existing routes.
 *
 * <p>Output bounds: the reply is at most {@link #MAX_REPLY_CHARS} characters, and page buttons are limited to
 * known pages the verified role has, at most {@link #MAX_PAGE_KEYS}.
 */
class WaviToolLayer {

    static final String TOOL_MARKER = "MYHR_WAVI_TOOL";
    static final int MAX_REPLY_CHARS = 4000;
    static final int MAX_PAGE_KEYS = 4;
    private static final Logger log = LoggerFactory.getLogger(WaviToolLayer.class);

    /**
     * The outcome of one decision.
     *
     * @param tool the tool's name, or null when the decision named none the registry knows
     * @param executed whether the tool ran (a lookup may have happened); false for gate answers
     * @param externallyShareable whether the reply may later reach an external provider as history
     */
    record Outcome(String tool, WaviToolResult result, boolean executed, boolean externallyShareable,
                   java.util.Map<String, Object> arguments) {
        Outcome(String tool, WaviToolResult result, boolean executed, boolean externallyShareable) {
            this(tool, result, executed, externallyShareable, java.util.Map.of());
        }
    }

    private final WaviToolRegistry registry;
    private final WaviRouterPolicyGate gate;
    private final java.util.function.Function<VerifiedMyHrActor, java.util.Set<OrganizationAccessService.Permission>> capabilitiesProvider;
    /** Tests only: sees each outcome. */
    private volatile Consumer<Outcome> observer;
    /** Tests only: sees each decision (with its source) together with its outcome. */
    private volatile Consumer<Decided> decisionObserver;

    /** Tests only: a decision as received from its source (router or fast path) and what the layer did with it. */
    record Decided(WaviRouterDecision decision, Outcome outcome) { }

    WaviToolLayer(WaviToolRegistry registry) {
        this(registry, actor -> java.util.Set.of());
    }

    WaviToolLayer(WaviToolRegistry registry,
                  java.util.function.Function<VerifiedMyHrActor, java.util.Set<OrganizationAccessService.Permission>> capabilitiesProvider) {
        this.registry = registry;
        this.gate = new WaviRouterPolicyGate(registry);
        this.capabilitiesProvider = capabilitiesProvider == null ? actor -> java.util.Set.of() : capabilitiesProvider;
    }

    WaviToolRegistry registry() {
        return registry;
    }

    java.util.Set<OrganizationAccessService.Permission> capabilitiesOf(VerifiedMyHrActor actor) {
        if (actor == null) return java.util.Set.of();
        try {
            var caps = capabilitiesProvider.apply(actor);
            return caps == null ? java.util.Set.of() : caps;
        } catch (RuntimeException ex) {
            return java.util.Set.of();
        }
    }

    /** Tools currently available to this actor, combining primary role and live delegated organization access. */
    List<WaviTool> availableTo(VerifiedMyHrActor actor) {
        if (actor == null) return List.of();
        var capabilities = capabilitiesOf(actor);
        return registry.all().stream().filter(tool -> tool.availableFor(actor.role(), capabilities)).toList();
    }

    /** Tests only. */
    void observe(Consumer<Outcome> observer) {
        this.observer = observer;
    }

    /** Tests only. */
    void observeDecisions(Consumer<Decided> observer) {
        this.decisionObserver = observer;
    }

    Outcome execute(WaviRouterDecision decision, VerifiedMyHrActor actor, LocalDate today) {
        return execute(decision, actor, today, null);
    }

    Outcome execute(WaviRouterDecision decision, VerifiedMyHrActor actor, LocalDate today, String message) {
        return execute(decision, actor, today, message, null);
    }

    /** As above, for a person the agent resolved from a handle against the actor's CURRENT scope (never the model's word). */
    Outcome execute(WaviRouterDecision decision, VerifiedMyHrActor actor, LocalDate today, String message,
                    WaviPersonHandles.Person person) {
        if (actor == null) {
            throw new UnauthorizedException("Authentication is required");
        }
        long started = System.nanoTime();
        WaviTool.Context context = new WaviTool.Context(today, message, person);
        var capabilities = capabilitiesOf(actor);
        WaviRouterPolicyGate.Verdict verdict = gate.check(decision, actor.role(), capabilities, context);
        Outcome outcome;
        if (verdict instanceof WaviRouterPolicyGate.Execute execute) {
            WaviToolResult result = execute.tool().execute(actor, execute.arguments(), context);
            if (result == null || (!isHandoff(result) && result.text() == null)) {
                result = WaviToolResult.notAvailable("NO_ANSWER", WaviRouterPolicyGate.CANNOT_HELP_REPLY, List.of());
            }
            outcome = new Outcome(execute.tool().name(), bounded(result, actor, capabilities, replyLimit(execute.tool().name())), true,
                    execute.tool().externallyShareable(), execute.arguments().routingValues());
        } else {
            WaviRouterPolicyGate.Answer answer = (WaviRouterPolicyGate.Answer) verdict;
            WaviTool tool = answer.tool();
            boolean shareable = tool != null && tool.externallyShareable()
                    && answer.result().kind() == WaviToolResult.Kind.NOT_AVAILABLE;
            outcome = new Outcome(tool == null ? null : tool.name(), bounded(answer.result(), actor, capabilities,
                    replyLimit(tool == null ? null : tool.name())), false, shareable);
        }
        // Codes only: never the question, arguments' values or the reply.
        log.info("{} tool={} source={} executed={} result={} latencyMs={} request={} parameterNames={}", TOOL_MARKER,
                outcome.tool() == null ? "none" : outcome.tool(),
                decision == null ? "none" : decision.source(), outcome.executed(), outcome.result().reasonCode(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), MyHrChatService.requestId(),
                outcome.arguments().keySet());
        Consumer<Outcome> watching = observer;
        if (watching != null) watching.accept(outcome);
        Consumer<Decided> decisions = decisionObserver;
        if (decisions != null) decisions.accept(new Decided(decision, outcome));
        return outcome;
    }

    /**
     * What the gate would do with a decision, without running any tool (shadow mode): "allowed", "clarify",
     * "outside-role" or "rejected:CODE". Outside-role replies are fixed text, so even that path reads no record.
     */
    String dryRun(WaviRouterDecision decision, com.waypoint.enums.UserRole role, LocalDate today) {
        WaviRouterPolicyGate.Verdict verdict = gate.check(decision, role, new WaviTool.Context(today));
        if (verdict instanceof WaviRouterPolicyGate.Execute) return "allowed";
        WaviToolResult result = ((WaviRouterPolicyGate.Answer) verdict).result();
        return switch (result.kind()) {
            case REJECTED -> "rejected:" + result.reasonCode();
            case CLARIFY -> "clarify";
            default -> "outside-role";
        };
    }

    static boolean isHandoff(WaviToolResult result) {
        return result.kind() == WaviToolResult.Kind.POLICY_HANDOFF || result.kind() == WaviToolResult.Kind.GENERAL_HANDOFF;
    }

    /**
     * The longest reply a tool may return. The record tools answer only the agent, whose own room for one result is
     * larger ({@link WaviAgentLoop#MAX_TOOL_RESULT_CHARS}), so an organization-sized list arrives in one read instead of
     * in pages; so does the agent's review queue list (MyHrChatService#MAX_AGENT_LISTED_REVIEW_ITEMS); every other reply may be shown to the user as written and keeps {@link #MAX_REPLY_CHARS}.
     */
    static int replyLimit(String tool) {
        return tool != null && (WaviRecordTools.NAMES.contains(tool) || WaviTools.GET_REVIEW_QUEUE.equals(tool)) ? WaviAgentLoop.MAX_TOOL_RESULT_CHARS : MAX_REPLY_CHARS;
    }

    private static WaviToolResult bounded(WaviToolResult result, VerifiedMyHrActor actor,
                                          java.util.Set<OrganizationAccessService.Permission> capabilities, int limit) {
        String text = result.text();
        boolean truncated = false;
        if (text != null && text.length() > limit) {
            // Only between lines, so no row loses the status, date or person that qualifies its figures.
            int lineEnd = text.lastIndexOf('\n', limit - 2);
            // One line of prose (no rows) is shortened where it must be.
            text = lineEnd > 0 ? text.substring(0, lineEnd) + "\n…"
                    : text.indexOf('\n') < 0 ? text.substring(0, limit - 1) + "…" : "…";
            truncated = true;
        }
        List<String> pages = null;
        if (result.pageKeys() != null) {
            pages = new ArrayList<>();
            for (String key : result.pageKeys()) {
                MyHrConversationIntents.Page page = page(key);
                boolean delegatedOk = page != MyHrConversationIntents.Page.DELEGATED_ACCESS
                        || (capabilities != null && !capabilities.isEmpty());
                // Never a button for a page the verified user does not currently have.
                if (page != null && page.availableTo(actor.role(), capabilities) && delegatedOk
                        && !pages.contains(key) && pages.size() < MAX_PAGE_KEYS) {
                    pages.add(key);
                }
            }
        }
        // The agent must not treat clipped rows as a complete result, even if the tool originally reported success.
        // A length limit means only part of an otherwise successful result is visible. Preserve a genuine source
        // failure as INCOMPLETE, and never turn a successful read into an apparent service outage.
        String reason = truncated && result.kind() == WaviToolResult.Kind.ANSWER
                && !WaviRecordTools.INCOMPLETE.equals(result.reasonCode())
                ? WaviRecordTools.PARTIAL : result.reasonCode();
        WaviToolResult.Evidence evidence = result.evidence();
        if (truncated && evidence != null && evidence.completeness() != WaviToolResult.Completeness.INCOMPLETE)
            evidence = new WaviToolResult.Evidence(WaviToolResult.Completeness.PARTIAL, evidence.matchingRecords());
        return new WaviToolResult(result.kind(), text, pages, reason, result.policyQuery(), result.facts(), evidence);
    }

    private static MyHrConversationIntents.Page page(String key) {
        if (key == null) return null;
        for (MyHrConversationIntents.Page page : MyHrConversationIntents.Page.values()) {
            if (page.name().equals(key)) return page;
        }
        return null;
    }
}
