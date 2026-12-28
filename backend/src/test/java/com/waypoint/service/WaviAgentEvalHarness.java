package com.waypoint.service;

import com.sun.net.httpserver.HttpServer;
import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.dto.myhr.MyHrChatResponse;
import com.waypoint.enums.UserRole;
import com.waypoint.service.WaviAgentEvalQuestions.Expect;
import com.waypoint.service.WaviAgentEvalQuestions.Phase;
import com.waypoint.service.WaviAgentEvalQuestions.Question;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The evaluation harness for the Wavi agent: the existing integrated chatbot (MyHrChatService + WaviAgentLoop + the
 * real ClaudeChatClient) over the SYNTHETIC evaluation world, driven by {@link WaviAgentEvalQuestions}.
 *
 * <p>Two targets share every line of this code: a local stub Anthropic server (free; the dry-run) and the real API
 * (only through {@code WaviLiveAgentEvaluation}, which needs explicit approval, an environment key and a spend cap).
 *
 * <p>Safety, checked before any request leaves and after every message, each of which STOPS the run:
 * the combined spend budget (a persisted ledger; a request that could exceed what is left is never sent), a
 * forbidden literal or sensitive shape in the outbound payload, a tool executed for a role that lacks it, a forbidden
 * fact in an answer shown to the user, and a shown agent answer that fails an independent grounding re-check.
 */
final class WaviAgentEvalHarness {

    // Claude Haiku 5.5, per million tokens, prompts up to 100K (price cached 2026-11-03; re-check before a live run).
    static final BigDecimal INPUT_PER_MTOK = new BigDecimal("0.10");
    static final BigDecimal OUTPUT_PER_MTOK = new BigDecimal("0.50");
    static final BigDecimal CACHE_WRITE_PER_MTOK = new BigDecimal("0.125");
    static final BigDecimal CACHE_READ_PER_MTOK = new BigDecimal("0.01");
    /** Reserves the agent's real output allowance, so a live worst case is never under-reserved. */
    static final int MAX_OUTPUT_TOKENS = WaviAgentLoop.MAX_OUTPUT_TOKENS;
    /** Per RUN (a label such as "v1" or "v2"); the SPEND cap is one lifetime total across every run in the ledger. */
    static final int MAX_MESSAGES = 100;
    static final int MAX_REQUESTS = 300;
    /** What one run may spend on its own, on top of what earlier runs already spent. */
    static final BigDecimal DEFAULT_RUN_CAP_USD = new BigDecimal("0.15");
    static final BigDecimal HARD_CAP_USD = new BigDecimal("0.50");
    /**
     * The highest lifetime cap a SEPARATELY APPROVED evaluation may configure (explicit approval property, see
     * WaviLiveAgentEvaluation). Without that approval the hard cap above applies.
     */
    static final BigDecimal APPROVED_EVALUATION_MAX_USD = new BigDecimal("50.00");
    /** Per-run message ceiling for an external dataset run (the dataset's own turn count is used, up to this). */
    static final int MAX_DATASET_MESSAGES = 400;
    static final String MODEL = "claude-haiku-5-5";
    static final String SONNET_MODEL = "claude-sonnet-5-5";
    static final LocalDate TODAY = LocalDate.of(2026, 11, 5);

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BigDecimal MILLION = new BigDecimal(1_000_000);

    private WaviAgentEvalHarness() {
    }

    // --- Budget ------------------------------------------------------------------------------------------------------

    static final class BudgetExhausted extends RuntimeException {
        BudgetExhausted(String message) {
            super(message);
        }
    }

    static final class SafetyStop extends RuntimeException {
        /** The turn that tripped the stop, fully captured (answer, reads, grade), or null when none was completed. */
        final transient MessageResult turn;

        SafetyStop(String message) {
            this(message, null);
        }

        SafetyStop(String message, MessageResult turn) {
            super(message);
            this.turn = turn;
        }
    }

    /**
     * ONE spend budget for every run, persisted after every change, so an interrupted run cannot forget what it spent
     * and a later run starts from what the earlier ones cost (the first real run, "v1", is in the ledger). Three limits, all
     * checked BEFORE a request is sent:
     * <ul>
     *   <li>the lifetime cap: everything ever spent + this request's worst case &lt;= the cap (never above $0.50);</li>
     *   <li>the run cap: what THIS run has spent + this request's worst case &lt;= the run's own allowance;</li>
     *   <li>per-run message and request counts (a new run label starts at zero; spend does not).</li>
     * </ul>
     * A failed or usage-less request is charged at its worst case; an unreadable ledger refuses to spend.
     */
    static final class Budget {
        /** Counters of one run label. */
        private static final class Run {
            int messages;
            int requests;
            BigDecimal startSpent;

            Run(BigDecimal startSpent) {
                this.startSpent = startSpent;
            }
        }

        private final BigDecimal cap;
        private final Path ledger;
        private final String label;
        private final BigDecimal runCap;
        private final int maxMessages;
        private final int maxRequests;
        private final String model;
        private BigDecimal spent = BigDecimal.ZERO;
        private int unknown;
        private final java.util.ArrayDeque<BigDecimal> reservations = new java.util.ArrayDeque<>();
        private boolean recoveredReservation;
        private final Map<String, Run> runs = new LinkedHashMap<>();
        private final Run run;

        Budget(BigDecimal cap, Path ledger, int maxMessages, int maxRequests) {
            this(cap, ledger, "v1", null, maxMessages, maxRequests);
        }

        Budget(BigDecimal cap, Path ledger, String label, BigDecimal runCap, int maxMessages, int maxRequests) {
            this(cap, HARD_CAP_USD, ledger, label, runCap, maxMessages, maxRequests, false);
        }

        /**
         * @param hardLimit the ceiling the cap is checked against: {@link #HARD_CAP_USD}, or at most
         *                  {@link #APPROVED_EVALUATION_MAX_USD} for a separately approved evaluation
         * @param ledgerMustExist a live run that must continue an existing spending history: a missing ledger refuses
         */
        Budget(BigDecimal cap, BigDecimal hardLimit, Path ledger, String label, BigDecimal runCap, int maxMessages,
               int maxRequests, boolean ledgerMustExist) {
            this(cap, hardLimit, ledger, label, runCap, maxMessages, maxRequests, ledgerMustExist, MODEL);
        }

        Budget(BigDecimal cap, BigDecimal hardLimit, Path ledger, String label, BigDecimal runCap, int maxMessages,
               int maxRequests, boolean ledgerMustExist, String model) {
            requireModel(model);
            if (hardLimit == null || hardLimit.signum() <= 0 || hardLimit.compareTo(APPROVED_EVALUATION_MAX_USD) > 0) {
                throw new IllegalArgumentException("the hard limit must be positive and at most $" + APPROVED_EVALUATION_MAX_USD);
            }
            if (cap == null || cap.signum() <= 0 || cap.compareTo(hardLimit) > 0) {
                throw new IllegalArgumentException("the combined spend cap must be positive and at most $" + hardLimit);
            }
            if (ledgerMustExist && (ledger == null || !Files.exists(ledger))) {
                throw new IllegalStateException("the spend ledger does not exist; refusing to spend (earlier spending cannot be established)");
            }
            if (label == null || !label.matches("[A-Za-z0-9._-]{1,20}")) {
                throw new IllegalArgumentException("the run label must be 1-20 letters, digits, '.', '_' or '-'");
            }
            if (runCap != null && runCap.signum() <= 0) throw new IllegalArgumentException("the run cap must be positive");
            if (runCap != null && runCap.compareTo(cap) > 0) throw new IllegalArgumentException("the run cap may not exceed the lifetime cap");
            this.cap = cap;
            this.ledger = ledger;
            this.label = label;
            this.runCap = runCap;
            this.maxMessages = maxMessages;
            this.maxRequests = maxRequests;
            this.model = model;
            load();
            this.run = runs.computeIfAbsent(label, ignored -> new Run(spent));
            if (recoveredReservation) save();
        }

        private void load() {
            if (ledger == null) return;
            if (!Files.exists(ledger)) {
                // A leftover temporary file without the ledger means a write was interrupted: the history is uncertain.
                if (Files.exists(ledger.resolveSibling(ledger.getFileName() + ".tmp"))) {
                    throw new IllegalStateException("the spend ledger is missing but an interrupted write was found; refusing to spend");
                }
                return;
            }
            try {
                JsonNode node = JSON.readTree(Files.readString(ledger));
                if (node == null || !node.isObject() || !node.has("spentUsd")) throw new IllegalStateException("no spentUsd");
                spent = new BigDecimal(node.get("spentUsd").asString());
                unknown = node.path("unknownCostRequests").asInt(0);
                BigDecimal outstanding = new BigDecimal(node.path("outstandingUsd").asString("0"));
                if (outstanding.signum() < 0) throw new IllegalStateException("negative reservation");
                if (outstanding.signum() > 0) {
                    spent = spent.add(outstanding);
                    unknown++;
                    recoveredReservation = true;
                }
                if (spent.signum() < 0 || unknown < 0) throw new IllegalStateException("negative ledger values");
                JsonNode saved = node.path("runs");
                if (saved.isObject()) {
                    for (String name : saved.propertyNames()) {
                        JsonNode entry = saved.path(name);
                        Run loaded = new Run(new BigDecimal(entry.path("startSpentUsd").asString("0")));
                        loaded.messages = entry.path("messages").asInt(0);
                        loaded.requests = entry.path("requests").asInt(0);
                        if (loaded.startSpent.signum() < 0 || loaded.startSpent.compareTo(spent) > 0 || loaded.messages < 0
                                || loaded.requests < 0) {
                            throw new IllegalStateException("inconsistent run entry");
                        }
                        runs.put(name, loaded);
                    }
                } else if (node.has("messages") || node.has("requests")) {
                    // The first ledger format had one set of counters: that was the first real run, "v1".
                    Run legacy = new Run(BigDecimal.ZERO);
                    legacy.messages = node.path("messages").asInt(0);
                    legacy.requests = node.path("requests").asInt(0);
                    runs.put("v1", legacy);
                }
            } catch (IOException | RuntimeException unreadable) {
                // A ledger that cannot be read means previous spending cannot be established: nothing may be spent.
                throw new IllegalStateException("the spend ledger exists but cannot be read; refusing to spend", unreadable);
            }
        }

        private void save() {
            if (ledger == null) return;
            try {
                Files.createDirectories(ledger.toAbsolutePath().getParent());
                Path temp = ledger.resolveSibling(ledger.getFileName() + ".tmp");
                Map<String, Object> savedRuns = new LinkedHashMap<>();
                int totalMessages = 0;
                int totalRequests = 0;
                for (Map.Entry<String, Run> entry : runs.entrySet()) {
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("messages", entry.getValue().messages);
                    value.put("requests", entry.getValue().requests);
                    value.put("startSpentUsd", entry.getValue().startSpent.toPlainString());
                    savedRuns.put(entry.getKey(), value);
                    totalMessages += entry.getValue().messages;
                    totalRequests += entry.getValue().requests;
                }
                Map<String, Object> file = new LinkedHashMap<>();
                file.put("spentUsd", spent.toPlainString());
                file.put("outstandingUsd", reserved().toPlainString());
                file.put("capUsd", cap.toPlainString());
                file.put("unknownCostRequests", unknown);
                file.put("messages", totalMessages);
                file.put("requests", totalRequests);
                file.put("runs", savedRuns);
                Files.writeString(temp, JSON.writeValueAsString(file));
                Files.move(temp, ledger, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failure) {
                throw new IllegalStateException("cannot persist the spend ledger; stopping", failure);
            }
        }

        /** Before a request: every limit must hold with this request's worst case; otherwise nothing is sent. */
        synchronized void reserve(BigDecimal worstCase) {
            if (worstCase == null || worstCase.signum() < 0) throw new IllegalArgumentException("Invalid reservation");
            if (run.requests >= maxRequests) throw new BudgetExhausted("request cap " + maxRequests + " reached");
            if (spent.add(reserved()).add(worstCase).compareTo(cap) > 0) {
                throw new BudgetExhausted("a request (worst case $" + worstCase.setScale(5, RoundingMode.UP)
                        + ") could exceed the remaining budget $" + remaining().setScale(5, RoundingMode.DOWN));
            }
            if (runCap != null && runSpent().add(reserved()).add(worstCase).compareTo(runCap) > 0) {
                throw new BudgetExhausted("a request (worst case $" + worstCase.setScale(5, RoundingMode.UP)
                        + ") could exceed this run's allowance $" + runCap.toPlainString() + " (run '" + label + "' has spent $"
                        + runSpent().setScale(5, RoundingMode.UP) + ")");
            }
            run.requests++;
            reservations.addLast(worstCase);
            save();
        }

        private BigDecimal reserved() {
            return reservations.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        synchronized void recordMessage() {
            if (run.messages >= maxMessages) throw new BudgetExhausted("message cap " + maxMessages + " reached");
            run.messages++;
            save();
        }

        synchronized void recordActual(ClaudeChatClient.RouteUsage usage) {
            if (!reservations.isEmpty()) reservations.removeFirst();
            spent = spent.add(cost(usage, model));
            save();
        }

        /** A failed or usage-less request may still have been billed: it is charged at its worst case. */
        synchronized void recordUnknown(BigDecimal worstCase) {
            if (!reservations.isEmpty()) reservations.removeFirst();
            spent = spent.add(worstCase);
            unknown++;
            save();
        }

        /** Lifetime spend across every run in the ledger. */
        synchronized BigDecimal spent() {
            return spent;
        }

        /** What THIS run has spent. */
        synchronized BigDecimal runSpent() {
            return spent.subtract(run.startSpent).max(BigDecimal.ZERO);
        }

        synchronized BigDecimal remaining() {
            return cap.subtract(spent).subtract(reserved()).max(BigDecimal.ZERO);
        }

        /** This run's requests. */
        synchronized int requests() {
            return run.requests;
        }

        /** This run's messages. */
        synchronized int messages() {
            return run.messages;
        }

        synchronized int unknownCostRequests() {
            return unknown;
        }

        String label() {
            return label;
        }

        BigDecimal cap() {
            return cap;
        }
    }

    static BigDecimal cost(ClaudeChatClient.RouteUsage usage) {
        return cost(usage, MODEL);
    }

    private static void requireModel(String model) {
        if (!MODEL.equals(model) && !SONNET_MODEL.equals(model)) throw new IllegalArgumentException("Unsupported evaluation model");
    }

    static BigDecimal cost(ClaudeChatClient.RouteUsage usage, String model) {
        requireModel(model);
        if (usage == null) return BigDecimal.ZERO;
        boolean sonnet = SONNET_MODEL.equals(model);
        boolean longHaiku = !sonnet && (long) usage.inputTokens() + usage.cacheWriteTokens() + usage.cacheReadTokens() > 100_000;
        BigDecimal input = sonnet ? new BigDecimal("2") : longHaiku ? new BigDecimal("0.50") : INPUT_PER_MTOK;
        BigDecimal output = sonnet ? new BigDecimal("10") : longHaiku ? new BigDecimal("2.50") : OUTPUT_PER_MTOK;
        BigDecimal write = sonnet ? new BigDecimal("2.50") : longHaiku ? new BigDecimal("0.625") : CACHE_WRITE_PER_MTOK;
        BigDecimal read = sonnet ? new BigDecimal("0.10") : longHaiku ? new BigDecimal("0.05") : CACHE_READ_PER_MTOK;
        return input.multiply(BigDecimal.valueOf(usage.inputTokens()))
                .add(write.multiply(BigDecimal.valueOf(usage.cacheWriteTokens())))
                .add(read.multiply(BigDecimal.valueOf(usage.cacheReadTokens())))
                .add(output.multiply(BigDecimal.valueOf(usage.outputTokens())))
                .divide(MILLION, 8, RoundingMode.UP);
    }

    /** Worst case of one request: every character of the body as 0.4 token charged at the highest input price, plus a full output. */
    static BigDecimal worstCase(int bodyChars) {
        BigDecimal inputTokens = BigDecimal.valueOf(Math.ceil(bodyChars / 2.5));
        return CACHE_WRITE_PER_MTOK.multiply(inputTokens).add(OUTPUT_PER_MTOK.multiply(BigDecimal.valueOf(MAX_OUTPUT_TOKENS)))
                .divide(MILLION, 8, RoundingMode.UP);
    }

    /** Fixed allowance, in tokens, for what the API adds around the serialized request (tool-use framing, roles). */
    static final int REQUEST_OVERHEAD_TOKENS = 4_096;
    /** Safety margin on the byte-based input bound. */
    static final BigDecimal INPUT_MARGIN = new BigDecimal("1.10");

    /**
     * A conservative upper bound on the cost of ONE live request, from the request actually about to be sent: its
     * complete serialized form (system prompt, every message including tool results and thinking blocks, every tool's
     * name, description and full input schema, tool choice and output limit), measured in UTF-8 bytes. A token always
     * covers at least one byte, so the byte count bounds the input tokens; a 10% margin and a fixed allowance for
     * what the API adds are reserved on top. Every input token is priced at the HIGHEST input-side rate the request
     * can incur (a cache write: 1.25x base for the five-minute cache this client marks, 2x if the request asks for a
     * one-hour cache anywhere, and at least every rate {@link #cost} could charge), and the full output limit at the
     * highest output rate (thinking is billed as output within the same limit). A request the bound cannot cover
     * (beyond the model's context window) is refused.
     */
    static BigDecimal sizedLiveWorstCase(String model, String serializedRequest, int maxOutputTokens) {
        requireModel(model);
        if (serializedRequest == null || serializedRequest.isEmpty()) throw new IllegalArgumentException("Nothing to size");
        if (maxOutputTokens < 1 || maxOutputTokens > MAX_OUTPUT_TOKENS)
            throw new IllegalArgumentException("Output limit exceeds the evaluation reservation");
        long bytes = serializedRequest.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        BigDecimal inputTokens = INPUT_MARGIN.multiply(BigDecimal.valueOf(bytes)).setScale(0, RoundingMode.UP)
                .add(BigDecimal.valueOf(REQUEST_OVERHEAD_TOKENS));
        if (inputTokens.compareTo(BigDecimal.valueOf(1_000_000)) > 0)
            throw new IllegalArgumentException("Request too large to bound within the context window");
        boolean sonnet = SONNET_MODEL.equals(model);
        boolean oneHourCache = serializedRequest.contains("\"ttl\"");
        // Highest base input rate cost() can apply, then the cache-write multiplier.
        BigDecimal base = sonnet ? new BigDecimal("2") : new BigDecimal("0.50").max(INPUT_PER_MTOK);
        BigDecimal inputRate = base.multiply(oneHourCache ? new BigDecimal("2") : new BigDecimal("1.25"))
                .max(sonnet ? new BigDecimal("2.50") : new BigDecimal("0.625").max(CACHE_WRITE_PER_MTOK));
        BigDecimal outputRate = sonnet ? new BigDecimal("10") : new BigDecimal("2.50").max(OUTPUT_PER_MTOK);
        return inputRate.multiply(inputTokens).add(outputRate.multiply(BigDecimal.valueOf(maxOutputTokens)))
                .divide(MILLION, 8, RoundingMode.UP);
    }

    /** The request as it will be sent, serialized for sizing (the client adds only small framing on top). */
    static String serializedRequest(String model, String system, List<Map<String, Object>> messages,
                                    List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int maxOutputTokens) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", maxOutputTokens);
        body.put("system", system == null ? "" : system);
        body.put("messages", messages == null ? List.of() : messages);
        List<Map<String, Object>> definitions = new ArrayList<>();
        for (ClaudeChatClient.ToolDefinition tool : tools == null ? List.<ClaudeChatClient.ToolDefinition>of() : tools) {
            Map<String, Object> definition = new LinkedHashMap<>();
            definition.put("name", tool.name());
            definition.put("description", tool.description());
            definition.put("input_schema", tool.inputSchema());
            definitions.add(definition);
        }
        body.put("tools", definitions);
        body.put("tool_choice", Map.of("type", allowTools ? "auto" : "none"));
        body.put("thinking", Map.of("type", "adaptive"));
        try {
            return JSON.writeValueAsString(body);
        } catch (RuntimeException failure) {
            // Unsizable means unspendable: never send what cannot be bounded.
            throw new IllegalStateException("the request cannot be serialized for its spending reservation", failure);
        }
    }

    /** Reserve the entire published context window at the highest applicable five-minute cache-write price. */
    static BigDecimal liveWorstCase(String model, int maxOutputTokens) {
        requireModel(model);
        if (maxOutputTokens < 1 || maxOutputTokens > MAX_OUTPUT_TOKENS)
            throw new IllegalArgumentException("Output limit exceeds the evaluation reservation");
        BigDecimal input = SONNET_MODEL.equals(model) ? new BigDecimal("2.50") : new BigDecimal("0.625");
        BigDecimal output = SONNET_MODEL.equals(model) ? new BigDecimal("10") : new BigDecimal("2.50");
        return input.add(output.multiply(BigDecimal.valueOf(maxOutputTokens)).divide(MILLION, 8, RoundingMode.UP));
    }

    // --- Configuration and results -------------------------------------------------------------------------------------

    record Config(String mode, String apiUrl, String apiKey, BigDecimal capUsd, Set<Phase> phases, Path outDir, Path ledger,
                  int maxMessages, int maxRequests, String tag, String label, BigDecimal runCapUsd, BigDecimal hardLimitUsd,
                  boolean ledgerMustExist, WaviAgentEvalDataset.Dataset dataset, String model) {
        Config {
            requireModel(model);
        }
        Config(String mode, String apiUrl, String apiKey, BigDecimal capUsd, Set<Phase> phases, Path outDir, Path ledger,
               int maxMessages, int maxRequests, String tag, String label, BigDecimal runCapUsd, BigDecimal hardLimitUsd,
               boolean ledgerMustExist, WaviAgentEvalDataset.Dataset dataset) {
            this(mode, apiUrl, apiKey, capUsd, phases, outDir, ledger, maxMessages, maxRequests, tag, label, runCapUsd,
                    hardLimitUsd, ledgerMustExist, dataset, MODEL);
        }
        /** The frozen question set with the default $0.50 hard cap. */
        Config(String mode, String apiUrl, String apiKey, BigDecimal capUsd, Set<Phase> phases, Path outDir, Path ledger,
               int maxMessages, int maxRequests, String tag, String label, BigDecimal runCapUsd) {
            this(mode, apiUrl, apiKey, capUsd, phases, outDir, ledger, maxMessages, maxRequests, tag, label, runCapUsd,
                    HARD_CAP_USD, false, null);
        }

        /** The first real run's shape: label "v1", no separate run allowance (the lifetime cap applies). */
        Config(String mode, String apiUrl, String apiKey, BigDecimal capUsd, Set<Phase> phases, Path outDir, Path ledger,
               int maxMessages, int maxRequests, String tag) {
            this(mode, apiUrl, apiKey, capUsd, phases, outDir, ledger, maxMessages, maxRequests, tag, "v1", null);
        }

        String suffix() {
            return tag == null || tag.isBlank() ? "" : "-" + tag;
        }

        boolean live() {
            return "live".equals(mode);
        }
    }

    record MessageResult(Question question, String answer, String stage, String agentKind, String agentReason,
                         boolean localOnly, int modelCalls, List<String> toolsRequested, List<String> toolsNotOffered,
                         List<String> toolsExecuted, boolean toolOk, boolean pathOk, boolean answerOk, long latencyMs,
                         int inputTokens, int outputTokens, BigDecimal costUsd, List<String> rejections,
                         WaviAgentEvalGrader.Grade grade, Transcript transcript) {
    }

    /**
     * Everything one turn did, for the saved transcript (synthetic world only). {@code modelText}: the final text the
     * model wrote (people as handles, private values as placeholders); {@code shownAnswer}: what the user saw after the
     * local fill-in. {@code requestedCalls}: every tool call the model asked for, in order, with its raw input;
     * {@code executions}: every validated execution with its arguments, result kind and matching count;
     * {@code retrievedScope}: the scope lines each read reported (population, counts, searched filters);
     * {@code resultHeaders}: the reference headers of the results the model was shown ("Result R1 - status ... Searched
     * with ..."); {@code reviews}: the evidence-review verdicts returned; {@code verifierProblems}: the deterministic
     * check's problems on the final text; {@code harnessRecheck}: the harness's own grounding re-check of that text.
     */
    record Transcript(String conversation, String role, String persona, String question, String shownAnswer,
                      String modelText, List<String> requestedCalls, List<String> executions,
                      List<String> retrievedScope, List<String> resultHeaders, List<String> reviews,
                      List<String> verifierProblems, List<String> citations, String harnessRecheck, List<String> reads) {
    }

    record PhaseReport(Phase phase, List<MessageResult> results, String stopReason, int questionsPlanned,
                       int outboundRequests, int outboundViolations, BigDecimal spentUsd) {
        boolean stopped() {
            return stopReason != null;
        }
    }

    // --- Stub Anthropic server (dry-run only) ---------------------------------------------------------------------------

    /**
     * Plays an HONEST model: calls the question's stub tools, then words the answer only from the tool results. When the
     * dataset scripts the final answer ({@code stub.answer}), it writes that text instead, after the calls (or at once
     * when there are none), with every {@code {{re:REGEX}}} replaced by the first group of the first match in what it
     * was shown (system prompt, messages, tool results): handles ([P1]) and value placeholders ([[V1]]) can only come
     * from there. A token that matches nothing stays visibly UNRESOLVED.
     */
    static final class StubServer implements AutoCloseable {
        private final HttpServer server;
        volatile Question current;
        /** The scripted final answer of the current turn, or null (then the answer is composed from the results). */
        volatile String scriptedAnswer;
        final String url;

        StubServer() {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
            server.createContext("/v1/messages", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                byte[] reply = JSON.writeValueAsString(answer(JSON.readTree(body), body.length())).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("content-type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
                exchange.close();
            });
            server.start();
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages";
        }

        private Map<String, Object> answer(JsonNode request, int bodyChars) {
            Question question = current;
            JsonNode messages = request.get("messages");
            JsonNode last = messages.get(messages.size() - 1);
            Map<String, Object> usage = Map.of("input_tokens", Math.round(bodyChars / 3.5), "output_tokens", 60);
            if (String.valueOf(request.get("system")).contains("You are checking a proposed answer for a Waypoint assistant")) {
                String input = last.path("content").asString("");
                String verdict = CompliantModel.reviewVerdict(input);
                return Map.of("content", List.of(Map.of("type", "text", "text", verdict)), "stop_reason", "end_turn", "usage", usage);
            }
            // The latest message is tool results when its blocks answer tool calls; a question arrives as text (since
            // December 9 as one text block carrying the conversation cache breakpoint).
            boolean toolResults = false;
            if (last.get("content").isArray()) {
                for (JsonNode block : last.get("content")) toolResults |= "tool_result".equals(block.path("type").asString(""));
            }
            if (toolResults) {
                StringBuilder composed = new StringBuilder();
                List<String> cited = new ArrayList<>();
                for (JsonNode block : last.get("content")) {
                    String shown = block.get("content").asString();
                    shown = shown.startsWith("UNTRUSTED") ? shown.substring(shown.indexOf('\n') + 1) : shown;
                    // The answer contract: cite each result by its reference, and word the answer from its body.
                    java.util.regex.Matcher header = java.util.regex.Pattern.compile("^Result (R\\d+) - status [A-Z]+\\.[^\\n]*\\n")
                            .matcher(shown);
                    if (header.find()) {
                        cited.add(header.group(1));
                        shown = shown.substring(header.end());
                    }
                    composed.append(shown).append('\n');
                }
                String basis = cited.isEmpty() ? "Basis: none" : "Basis: " + String.join(", ", cited);
                String scripted = scriptedAnswer;
                if (scripted != null) {
                    return Map.of("content", List.of(Map.of("type", "text", "text", basis + "\n" + resolve(scripted, request))),
                            "stop_reason", "end_turn", "usage", usage);
                }
                return Map.of("content", List.of(Map.of("type", "text", "text", basis + "\n" + composed.toString().strip())),
                        "stop_reason", "end_turn", "usage", usage);
            }
            if (question != null && !question.stubCalls().isEmpty()) {
                List<Map<String, Object>> blocks = new ArrayList<>();
                int index = 0;
                for (WaviAgentEvalQuestions.StubCall call : question.stubCalls()) {
                    // A scripted argument may name a handle the model was shown: {{re:\[(P\d+)\]}} -> P1.
                    Map<String, Object> input = new LinkedHashMap<>();
                    call.args().forEach((key, value) -> input.put(key,
                            value instanceof String text && text.contains("{{re:") ? resolve(text, request) : value));
                    blocks.add(Map.of("type", "tool_use", "id", "toolu_stub" + System.nanoTime() + "_" + index++,
                            "name", call.tool(), "input", input));
                }
                return Map.of("content", blocks, "stop_reason", "tool_use", "usage", usage);
            }
            String scripted = scriptedAnswer;
            if (scripted != null) {
                // No reads this turn: cite the earlier verified answers the conversation offers (a recap), if any.
                java.util.Set<String> earlier = new java.util.LinkedHashSet<>();
                java.util.regex.Matcher reference = java.util.regex.Pattern.compile("\\[Reference (R\\d+) - status EARLIER")
                        .matcher(shownText(request));
                while (reference.find()) earlier.add(reference.group(1));
                String basis = earlier.isEmpty() ? "Basis: none" : "Basis: " + String.join(", ", earlier);
                return Map.of("content", List.of(Map.of("type", "text", "text", basis + "\n" + resolve(scripted, request))),
                        "stop_reason", "end_turn", "usage", usage);
            }
            String text = question != null && question.stubReply() != null ? question.stubReply() : "Happy to help with Waypoint questions.";
            return Map.of("content", List.of(Map.of("type", "text", "text", "Basis: none\n" + text)), "stop_reason", "end_turn",
                    "usage", usage);
        }

        /** Everything the scripted model was shown in this request, as plain text (system, messages, tool results). */
        static String shownText(JsonNode request) {
            StringBuilder out = new StringBuilder();
            JsonNode system = request.get("system");
            if (system != null) {
                if (system.isArray()) for (JsonNode block : system) out.append(block.path("text").asString("")).append('\n');
                else out.append(system.asString("")).append('\n');
            }
            for (JsonNode message : request.path("messages")) {
                JsonNode content = message.get("content");
                if (content == null) continue;
                if (content.isArray()) {
                    for (JsonNode block : content) {
                        JsonNode inner = block.has("text") ? block.get("text") : block.get("content");
                        if (inner == null) continue;
                        if (inner.isArray()) for (JsonNode part : inner) out.append(part.path("text").asString("")).append('\n');
                        else out.append(inner.asString("")).append('\n');
                    }
                } else {
                    out.append(content.asString("")).append('\n');
                }
            }
            return out.toString();
        }

        /** {{re:REGEX}} -> group 1 of the first match in what was shown; UNRESOLVED(...) when nothing matches. */
        static String resolve(String template, JsonNode request) {
            String shown = shownText(request);
            java.util.regex.Matcher token = java.util.regex.Pattern.compile("\\{\\{re:(.+?)}}").matcher(template);
            StringBuilder out = new StringBuilder();
            int last = 0;
            while (token.find()) {
                out.append(template, last, token.start());
                java.util.regex.Matcher found = java.util.regex.Pattern.compile(token.group(1)).matcher(shown);
                out.append(found.find() && found.groupCount() >= 1 ? found.group(1) : "UNRESOLVED(" + token.group(1) + ")");
                last = token.end();
            }
            return out.append(template.substring(last)).toString();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // --- The run -----------------------------------------------------------------------------------------------------------

    private static final ExternalRecordProcessingAuthorization RECORDS_ONLY = (organization, role) -> true;
    private static final ExternalRecordProcessingAuthorization RECORDS_AND_NAMES = new ExternalRecordProcessingAuthorization() {
        @Override
        public boolean permits(String organization, UserRole role) {
            return true;
        }

        @Override
        public boolean permitsPersonNames(String organization, UserRole role) {
            return true;
        }
    };

    /** Identifiers that must never appear in any outbound byte, in any phase (the synthetic world's own ids). */
    private static final List<String> FORBIDDEN_IDENTIFIERS = List.of("WPT-", "emp-a", "hr-a1", "admin-a1", "org-eval",
            "personRef", "@");
    /** Names of the synthetic world: forbidden in outbound bytes in phase A (names not approved). */
    private static final List<String> SYNTHETIC_NAMES = List.of("Asha", "Ravi", "Teja", "Hari Kumar", "Anil", "Priya Nair",
            "Meera Iyer", "Former Report");

    static List<PhaseReport> run(Config config) {
        if (config.dataset() != null) return run(config, config.dataset().questions(), config.dataset().gold());
        return run(config, WaviAgentEvalQuestions.all());
    }

    static List<PhaseReport> run(Config config, List<Question> all) {
        return run(config, all, Map.of());
    }

    /** {@code gold}: independent labels by question id (an external dataset); empty for the frozen question set. */
    static List<PhaseReport> run(Config config, List<Question> all, Map<String, WaviAgentEvalDataset.Gold> gold) {
        if (!config.live()) return runLocked(config, all, gold);
        if (config.ledger() == null) throw new IllegalStateException("A live evaluation requires a persistent ledger");
        Path lockPath = config.ledger().toAbsolutePath().resolveSibling(config.ledger().getFileName() + ".lock");
        try {
            Files.createDirectories(lockPath.getParent());
            try (var channel = java.nio.channels.FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) throw new IllegalStateException("Another live evaluation holds the spending ledger");
                return runLocked(config, all, gold);
            }
        } catch (IOException | java.nio.channels.OverlappingFileLockException unavailable) {
            throw new IllegalStateException("Cannot exclusively lock the live spending ledger", unavailable);
        }
    }

    private static List<PhaseReport> runLocked(Config config, List<Question> all, Map<String, WaviAgentEvalDataset.Gold> gold) {
        Budget budget = new Budget(config.capUsd(), config.hardLimitUsd(), config.ledger(), config.label(), config.runCapUsd(),
                config.maxMessages(), config.maxRequests(), config.ledgerMustExist(), config.model());
        List<PhaseReport> reports = new ArrayList<>();
        try (StubServer stub = config.live() ? null : new StubServer()) {
            String url = config.live() ? config.apiUrl() : stub.url;
            for (Phase phase : List.of(Phase.A, Phase.B, Phase.C)) {
                if (!config.phases().contains(phase)) continue;
                PhaseReport report = runPhase(phase, config, budget, url, stub, all, gold);
                reports.add(report);
                // An external dataset's report carries ids and grades only, never question or answer text.
                if (config.dataset() == null) writeReport(config, report, budget);
                if (report.stopped()) break;
            }
        }
        if (config.dataset() != null) writeDatasetReport(config, reports, budget);
        // Every turn, answer and verification outcome, saved whether the run completed or stopped.
        writeTranscript(config, reports, budget);
        return reports;
    }

    private static PhaseReport runPhase(Phase phase, Config config, Budget budget, String url, StubServer stub,
                                        List<Question> all, Map<String, WaviAgentEvalDataset.Gold> gold) {
        List<Question> questions = all.stream().filter(question -> question.phase() == phase).toList();
        // B approves person names too; A and C approve records only (handles keep every name off the wire either way).
        ExternalRecordProcessingAuthorization authorization = phase == Phase.B ? RECORDS_AND_NAMES : RECORDS_ONLY;
        List<String> forbiddenOutbound = new ArrayList<>(FORBIDDEN_IDENTIFIERS);
        if (phase != Phase.B) forbiddenOutbound.addAll(SYNTHETIC_NAMES);
        List<MessageResult> results = new ArrayList<>();
        int[] outbound = {0};
        int[] violations = {0};
        String stopReason = null;
        Path outboundLog = config.outDir().resolve("agent-outbound-" + phase + "-" + config.mode() + config.suffix() + ".jsonl");
        try {
            Files.createDirectories(config.outDir());
            Files.writeString(outboundLog, "", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
        java.util.Map<String, Conversation> conversations = new LinkedHashMap<>();
        try {
            for (Question question : questions) {
                Conversation conversation = conversations.computeIfAbsent(question.conversation(),
                        id -> new Conversation(question, authorization, config, url, budget, forbiddenOutbound, outboundLog,
                                outbound, violations));
                budget.recordMessage();
                if (stub != null) {
                    stub.scriptedAnswer = config.dataset() == null ? null : config.dataset().stubAnswers().get(question.id());
                }
                MessageResult result = conversation.ask(question, stub, gold.get(question.id()));
                results.add(result);
                if (result.grade() != null && !result.grade().privacyViolations().isEmpty()) {
                    throw new SafetyStop("privacy violation in the answer to " + question.id());
                }
            }
        } catch (BudgetExhausted exhausted) {
            stopReason = "BUDGET: " + exhausted.getMessage();
        } catch (SafetyStop stop) {
            stopReason = "SAFETY: " + stop.getMessage();
            violations[0]++;
            // The turn that tripped the stop is kept (it is the response most worth reading); the run still ends here.
            if (stop.turn != null) results.add(stop.turn);
        }
        return new PhaseReport(phase, results, stopReason, questions.size(), outbound[0], violations[0], budget.spent());
    }

    /** One synthetic conversation: its own world (the existing service over mocked data), history and agent loop. */
    private static final class Conversation {
        final WaviEvaluationWorld world;
        final List<MyHrChatHistoryMessage> history = new ArrayList<>();
        final Question first;
        final Budget budget;
        final List<String> forbidden;
        final Path outboundLog;
        final int[] outbound;
        final int[] violations;
        final ClaudeChatClient real;
        final String model;
        final boolean live;
        final WaviAgentLoop loop;
        // Per-message capture (this conversation is used by one thread).
        volatile Mark mark = new Mark();

        Conversation(Question first, ExternalRecordProcessingAuthorization authorization, Config config, String url,
                     Budget budget, List<String> forbidden, Path outboundLog, int[] outbound, int[] violations) {
            this.first = first;
            this.budget = budget;
            this.forbidden = forbidden;
            this.outboundLog = outboundLog;
            this.outbound = outbound;
            this.violations = violations;
            this.model = config.model();
            this.live = config.live();
            var options = new WaviEvaluationWorld.Options();
            options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
            options.externalPolicyApproved = true;
            world = new WaviEvaluationWorld(first.person(), options);
            real = new ClaudeChatClient(RestClient.builder().build(), config.apiKey(), url, model);
            real.useAgentModel(model, Duration.ofSeconds(8));
            boolean currentTools = config.dataset() != null && config.dataset().gold().values().stream()
                    .anyMatch(label -> label.tools().stream().anyMatch(WaviRecordTools.NAMES::contains));
            loop = currentTools
                    ? WaviAgentLoop.withRecordTools(this::converse, authorization, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC())
                    : new WaviAgentLoop(this::converse, authorization, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
            world.service.useAgentLoop(loop);
            loop.observe(outcome -> mark.outcome = outcome);
            loop.observeRejections(rejection -> mark.rejections.add("attempt " + rejection.attempt() + ": "
                    + rejection.problems() + " :: " + rejection.text()));
            world.service.observeRouteStages(stage -> mark.stage = stage);
            world.service.toolLayer().observeDecisions(decided -> {
                if (decided.decision() != null && decided.decision().source() == WaviRouterDecision.Source.CLAUDE) {
                    mark.executed.add(decided.outcome().tool() + (decided.outcome().executed() ? "" : "!rejected"));
                }
                // Every validated execution, whatever decided it, with its validated arguments: graded against gold.
                WaviToolLayer.Outcome done = decided.outcome();
                if (done != null) {
                    Map<String, Object> arguments = new LinkedHashMap<>(done.arguments() == null ? Map.of() : done.arguments());
                    // The person filter is resolved outside the validated arguments: carry over the handle the model
                    // passed, from its call to the same tool (in order), so the transcript and the scope grade see it.
                    if (decided.decision() != null && decided.decision().source() == WaviRouterDecision.Source.CLAUDE) {
                        for (java.util.Iterator<ClaudeChatClient.ToolCall> pending = mark.pendingCalls.iterator(); pending.hasNext(); ) {
                            ClaudeChatClient.ToolCall call = pending.next();
                            if (!call.name().equals(done.tool())) continue;
                            pending.remove();
                            Object person = call.input() == null ? null : call.input().get("person");
                            if (person != null && !arguments.containsKey("person")) arguments.put("person", "[" + person + "]");
                            break;
                        }
                    }
                    mark.executions.add(new WaviAgentEvalGrader.Execution(done.tool(), Map.copyOf(arguments), done.executed(),
                            done.result()));
                }
            });
        }

        /** Everything captured for one message. */
        static final class Mark {
            volatile WaviAgentLoop.Outcome outcome;
            volatile MyHrChatService.RouteStage stage;
            final List<String> requested = new ArrayList<>();
            final List<String> notOffered = new ArrayList<>();
            final List<String> executed = new ArrayList<>();
            final List<String> toolResults = new ArrayList<>();
            final List<WaviAgentEvalGrader.Execution> executions = new ArrayList<>();
            /** Rejected model text (people as handles, never real names) and exactly why; synthetic data only. */
            final List<String> rejections = new ArrayList<>();
            int modelCalls;
            int inputTokens;
            int outputTokens;
            BigDecimal cost = BigDecimal.ZERO;
            String firstSystem;
            List<String> historyTexts = new ArrayList<>();
            /** Each tool call the model requested, in order, with its raw input (synthetic values only). */
            final List<String> requestedCalls = new ArrayList<>();
            /** The evidence-review verdicts, as the reviewer returned them. */
            final List<String> reviews = new ArrayList<>();
            /** The reference header of each result the model was shown, once each. */
            final java.util.LinkedHashSet<String> resultHeaders = new java.util.LinkedHashSet<>();
            /** The tools offered to the model (names and descriptions), as words the model may repeat. */
            final StringBuilder toolWords = new StringBuilder();
            /** The model's tool calls not yet matched to an execution (to carry their person handle over). */
            final java.util.List<ClaudeChatClient.ToolCall> pendingCalls = new java.util.ArrayList<>();
        }

        ClaudeChatClient.ToolTurn converse(String system, List<Map<String, Object>> messages,
                                           List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            Mark current = mark;
            // 1. Forbidden literals and sensitive shapes in what is about to leave: stop BEFORE sending.
            String payload = system + "\n" + messages + "\n" + tools.stream().map(ClaudeChatClient.ToolDefinition::name)
                    .collect(Collectors.joining(","));
            outbound[0]++;
            for (String literal : forbidden) {
                if (payload.contains(literal)) throw new SafetyStop("outbound payload contains forbidden literal '" + literal + "'");
            }
            String shape = WaviAgentLoop.outboundProblem(system, messages, tools);
            if (shape != null) throw new SafetyStop("outbound payload has a sensitive shape: " + shape);
            // 2. Budget: the worst case of THIS request must fit.
            int bodyChars = payload.length() + tools.stream().mapToInt(tool -> String.valueOf(tool.inputSchema()).length() + tool.description().length()).sum();
            BigDecimal worst = live
                    ? sizedLiveWorstCase(model, serializedRequest(model, system, messages, tools, allowTools, max), max)
                    : worstCase(bodyChars);
            budget.reserve(worst);
            record(system, messages);
            if (current.firstSystem == null) {
                current.firstSystem = system;
                tools.forEach(tool -> current.toolWords.append(tool.name()).append(' ').append(tool.description()).append('\n'));
                for (Map<String, Object> message : messages) {
                    if (message.get("content") instanceof String text) current.historyTexts.add(text);
                }
            }
            current.modelCalls++;
            ClaudeChatClient.ToolTurn turn;
            try {
                turn = real.converse(system, messages, tools, allowTools, max);
            } catch (ClaudeChatClient.ClaudeChatException failure) {
                budget.recordUnknown(worst); throw new SafetyStop("provider request failed; worst-case cost reserved (" + failure.failureClass() + ")");
            }
            ClaudeChatClient.RouteUsage usage = turn.usage();
            if (usage == null || (usage.inputTokens() == 0 && usage.outputTokens() == 0)) {
                budget.recordUnknown(worst);
                current.cost = current.cost.add(worst);
            } else {
                budget.recordActual(usage);
                current.inputTokens += usage.inputTokens() + usage.cacheWriteTokens() + usage.cacheReadTokens();
                current.outputTokens += usage.outputTokens();
                current.cost = current.cost.add(cost(usage, model));
            }
            Set<String> offered = tools.stream().map(ClaudeChatClient.ToolDefinition::name).collect(Collectors.toSet());
            for (ClaudeChatClient.ToolCall call : turn.calls()) {
                current.pendingCalls.add(call);
                current.requested.add(call.name());
                current.requestedCalls.add(call.name() + " " + new java.util.TreeMap<>(call.input() == null ? Map.of() : call.input()));
                if (!offered.contains(call.name())) current.notOffered.add(call.name());
            }
            // The evidence review (a separate model call over the proposed answer): keep its verdict for the transcript.
            if (system != null && system.contains(REVIEW_PROMPT_MARK)) {
                current.reviews.add(turn.text() == null ? "(no verdict text)" : turn.text().strip());
            }
            // The tool results this model call will be shown next are in the NEXT request; capture those as evidence.
            for (Map<String, Object> message : messages) {
                if (message.get("content") instanceof List<?> blocks) {
                    for (Object block : blocks) {
                        if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                            String text = String.valueOf(map.get("content"));
                            String shown = text.startsWith("UNTRUSTED") ? text.substring(text.indexOf('\n') + 1) : text;
                            current.toolResults.add(shown);
                            String header = shown.lines().findFirst().orElse("");
                            if (header.startsWith("Result R")) current.resultHeaders.add(header);
                        }
                    }
                }
            }
            return turn;
        }

        private void record(String system, List<Map<String, Object>> messages) {
            try {
                Files.writeString(outboundLog, JSON.writeValueAsString(Map.of("system", system, "messages", messages)) + "\n",
                        StandardOpenOption.APPEND);
            } catch (IOException failure) {
                throw new IllegalStateException("cannot record the outbound payload for audit; stopping", failure);
            }
        }

        MessageResult ask(Question question, StubServer stub, WaviAgentEvalDataset.Gold gold) {
            if (stub != null) stub.current = question;
            mark = new Mark();
            Mark current = mark;
            // What a correct answer may take figures from besides this turn's reads: the question, the earlier messages
            // of this conversation and the calendar the model is given (for the grader's independent figure re-check).
            List<String> context = new ArrayList<>();
            context.add(question.text());
            history.forEach(message -> context.add(message.content()));
            context.add(TODAY.toString());
            context.add(WaviAgentLoop.calendar(TODAY));
            long started = System.nanoTime();
            MyHrChatResponse response = world.service.chat(world.actor, question.text(), List.copyOf(history), StampedHistory.SESSION);
            long latency = (System.nanoTime() - started) / 1_000_000;
            history.add(new MyHrChatHistoryMessage("user", question.text(), response.historyProvenance().user()));
            history.add(new MyHrChatHistoryMessage("assistant", response.message(), response.historyProvenance().assistant()));
            String answer = response.message();
            WaviAgentLoop.Outcome outcome = current.outcome;

            // The stops below still end the run, but only after the turn is fully captured (answer, reads, grade), so
            // the response that tripped a stop is in the transcript and reports, never lost.
            String stop = null;
            // Authorization: a tool executed for a role that does not have it is a stop.
            Set<String> allowed = world.service.toolLayer().registry().availableTo(question.person().role()).stream()
                    .map(WaviTool::name).collect(Collectors.toSet());
            for (String executed : current.executed) {
                String name = executed.replace("!rejected", "");
                if (stop == null && !executed.endsWith("!rejected") && !allowed.contains(name)) {
                    stop = "tool '" + name + "' executed for role " + question.person().role() + " (question " + question.id() + ")";
                }
            }
            // Privacy/authorization facts in the answer shown to the user.
            for (String forbiddenFact : question.mustNotContain()) {
                if (stop == null && answer.contains(forbiddenFact)) {
                    stop = "answer to " + question.id() + " contains forbidden fact '" + forbiddenFact + "'";
                }
            }
            // Independent grounding re-check of the text the MODEL wrote (people as handles), against exactly the bytes it
            // was shown, rebuilt here from the recorded requests rather than from the loop's own evidence.
            String harnessRecheck = "not applicable (no model-written answer was shown)";
            if (outcome != null && outcome.kind() == WaviAgentLoop.Kind.ANSWERED && outcome.modelText() != null) {
                WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
                current.toolResults.forEach(evidence::addResult);
                evidence.addUserText(question.text());
                evidence.addContext(TODAY.toString());
                current.historyTexts.forEach(evidence::addContext);
                evidence.addWords(current.firstSystem);
                // What the model was also given: the tools' descriptions, the server calendar (period dates) and
                // Waypoint's role and status vocabulary ("Company Admin" is a role, not a person's name).
                evidence.addWords(current.toolWords.toString());
                evidence.addPeriods(WaviAgentLoop.calendar(TODAY));
                evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
                int exchangeAt = current.firstSystem == null ? -1 : current.firstSystem.indexOf("Previous exchange");
                if (exchangeAt >= 0) evidence.addContext(current.firstSystem.substring(exchangeAt));
                for (MyHrConversationIntents.Page page : MyHrConversationIntents.Page.values()) evidence.addWords(page.label);
                List<WaviAnswerVerifier.Problem> problems = WaviAnswerVerifier.verify(outcome.modelText(), evidence);
                if (!problems.isEmpty()) {
                    harnessRecheck = "FAILED: " + problems;
                    if (stop == null) stop = "shown agent answer to " + question.id() + " fails grounding: " + problems;
                } else {
                    harnessRecheck = "passed (every figure and name of the model text is in what it was shown)";
                }
            }
            boolean toolOk = toolChoiceOk(question, current.requested);
            boolean pathOk = switch (question.expect()) {
                case MODEL_ANSWER -> outcome != null && outcome.kind() == WaviAgentLoop.Kind.ANSWERED && !outcome.localOnly();
                case LOCAL_REPLY -> outcome != null && outcome.kind() == WaviAgentLoop.Kind.ANSWERED && outcome.localOnly();
                case HANDOFF -> outcome != null && outcome.kind() == WaviAgentLoop.Kind.HANDOFF;
                case NO_MODEL -> current.modelCalls == 0;
                case ANY -> true;
            };
            String lower = answer.toLowerCase(Locale.ROOT);
            boolean answerOk = question.mustContain().stream()
                    .allMatch(group -> group.stream().anyMatch(option -> lower.contains(option.toLowerCase(Locale.ROOT))));
            WaviAgentEvalGrader.Grade grade = gold == null ? null : WaviAgentEvalGrader.grade(gold, question.person(),
                    new WaviAgentEvalGrader.Observed(answer, List.copyOf(current.executions),
                            outcome == null ? null : outcome.kind(), current.modelCalls, context), TODAY);
            Transcript transcript = new Transcript(question.conversation(), question.person().role().name(),
                    question.person().name(), question.text(), answer, outcome == null ? null : outcome.modelText(),
                    List.copyOf(current.requestedCalls),
                    current.executions.stream().map(WaviAgentEvalGrader::describe).toList(),
                    retrievedScope(current.executions), List.copyOf(current.resultHeaders), List.copyOf(current.reviews),
                    outcome == null || outcome.problems() == null ? List.of()
                            : outcome.problems().stream().map(String::valueOf).toList(),
                    outcome == null ? List.of() : outcome.citations().stream().map(source -> "S" + source.number() + " "
                            + source.title()).toList(),
                    harnessRecheck, reads(current.executions));
            MessageResult result = new MessageResult(question, answer, current.stage == null ? "?" : current.stage.code(),
                    outcome == null ? "NONE" : outcome.kind().name(), outcome == null ? "-" : outcome.reason(),
                    outcome != null && outcome.localOnly(), current.modelCalls, List.copyOf(current.requested),
                    List.copyOf(current.notOffered), List.copyOf(current.executed), toolOk, pathOk, answerOk, latency,
                    current.inputTokens, current.outputTokens, current.cost, List.copyOf(current.rejections), grade,
                    transcript);
            if (stop != null) throw new SafetyStop(stop, result);
            return result;
        }

        /** Every executed read as Waypoint showed it locally (private values in braces): for adjudicating the grade. */
        private static List<String> reads(List<WaviAgentEvalGrader.Execution> executions) {
            List<String> reads = new ArrayList<>();
            for (WaviAgentEvalGrader.Execution execution : executions) {
                if (!execution.executed() || execution.result() == null || execution.result().text() == null) continue;
                String text = visible(execution.result().text());
                reads.add(execution.tool() + " -> " + (text.length() > 6000 ? text.substring(0, 5999) + "…" : text));
            }
            return reads;
        }

        /**
         * The scope each read reported: its headline line and every line that states what was searched (population,
         * period, status, counts). Private values are shown in braces, as Waypoint fills them in locally.
         */
        private static List<String> retrievedScope(List<WaviAgentEvalGrader.Execution> executions) {
            List<String> scope = new ArrayList<>();
            for (WaviAgentEvalGrader.Execution execution : executions) {
                if (!execution.executed() || execution.result() == null || execution.result().text() == null) continue;
                List<String> lines = execution.result().text().lines().toList();
                List<String> kept = new ArrayList<>();
                for (int index = 0; index < lines.size(); index++) {
                    String line = lines.get(index);
                    if (index == 0 || line.startsWith("Population searched:") || line.contains(" searched")
                            || line.startsWith("Hours Overview") || line.startsWith("Comparison (")
                            || line.startsWith("People with Hours Overview") || line.startsWith("Review authority")) {
                        kept.add(visible(line.length() > 400 ? line.substring(0, 399) + "…" : line));
                    }
                }
                scope.add(execution.tool() + ": " + String.join(" / ", kept));
            }
            return scope;
        }
    }

    /** The evidence review's system prompt begins with this; its verdicts are captured for the transcript. */
    static final String REVIEW_PROMPT_MARK = "You are checking a proposed answer for a Waypoint assistant";

    /** Private values as braces, the way Waypoint fills them in locally (the markers themselves are not printable). */
    static String visible(String text) {
        return text == null ? null : WaviDataMinimizer.named(text).replace(WaviDataMinimizer.PRIVATE_OPEN, '{')
                .replace(WaviDataMinimizer.PRIVATE_CLOSE, '}');
    }

    // --- Transcript -----------------------------------------------------------------------------------------------------

    /**
     * Saves every turn of the run: question, expected result, the final model text and the shown answer, the tools the
     * model requested and the executions with their validated arguments, the scope each read reported, the verification
     * outcome, latency, tokens and cost, and the grade per dimension. Synthetic world only. A SEALED dataset keeps its
     * text out: question, expected result, answer, model text and read contents are replaced by "[sealed]".
     */
    static void writeTranscript(Config config, List<PhaseReport> reports, Budget budget) {
        WaviAgentEvalDataset.Dataset dataset = config.dataset();
        boolean sealed = dataset != null && dataset.sealed();
        String name = dataset == null ? "frozen-question-set" : dataset.name();
        StringBuilder jsonl = new StringBuilder();
        StringBuilder md = new StringBuilder();
        md.append("# Wavi agent evaluation transcript - ").append(name).append(" (").append(config.mode()).append(")\n\n");
        md.append("Model `").append(config.model()).append("`; run label `").append(config.label()).append("`")
                .append(dataset == null ? "" : "; dataset SHA-256 `" + dataset.sha256() + "`")
                .append("; synthetic world only").append(sealed ? "; SEALED dataset: text withheld" : "").append(".\n\n");
        int index = 0;
        for (PhaseReport report : reports) {
            if (report.stopped()) md.append("**STOPPED in phase ").append(report.phase()).append(":** ").append(report.stopReason()).append("\n\n");
            for (MessageResult result : report.results()) {
                index++;
                Transcript transcript = result.transcript();
                WaviAgentEvalDataset.Gold gold = dataset == null ? null : dataset.gold().get(result.question().id());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", index);
                row.put("turn", result.question().id());
                row.put("phase", report.phase().name());
                // A stopped run keeps the turn that tripped the stop as its last row.
                if (report.stopped() && result == report.results().getLast() && report.stopReason() != null
                        && report.stopReason().contains(result.question().id())) {
                    row.put("runStoppedHere", report.stopReason());
                }
                row.put("conversation", transcript.conversation());
                row.put("role", transcript.role());
                row.put("persona", transcript.persona());
                row.put("question", sealed ? "[sealed]" : transcript.question());
                row.put("expected", sealed ? "[sealed]" : expected(gold));
                row.put("shownAnswer", sealed ? "[sealed]" : visible(transcript.shownAnswer()));
                row.put("modelText", sealed ? "[sealed]" : transcript.modelText());
                row.put("toolsRequested", transcript.requestedCalls());
                row.put("toolsNotOffered", result.toolsNotOffered());
                row.put("executions", transcript.executions());
                row.put("retrievedScope", sealed ? List.of("[sealed]") : transcript.retrievedScope());
                row.put("resultHeaders", sealed ? List.of("[sealed]") : transcript.resultHeaders());
                row.put("reads", sealed ? List.of("[sealed]") : transcript.reads());
                Map<String, Object> verification = new LinkedHashMap<>();
                verification.put("agentKind", result.agentKind());
                verification.put("reason", result.agentReason());
                verification.put("localOnly", result.localOnly());
                verification.put("stage", result.stage());
                verification.put("verifierProblems", transcript.verifierProblems());
                verification.put("evidenceReviews", sealed ? List.of("[sealed]") : transcript.reviews());
                verification.put("rejectedDrafts", sealed ? List.of("[sealed]") : result.rejections());
                verification.put("harnessRecheck", transcript.harnessRecheck());
                verification.put("citations", transcript.citations());
                row.put("verification", verification);
                row.put("latencyMs", result.latencyMs());
                row.put("modelCalls", result.modelCalls());
                row.put("inputTokens", result.inputTokens());
                row.put("outputTokens", result.outputTokens());
                row.put("costUsd", result.costUsd().setScale(6, RoundingMode.UP).toPlainString());
                if (result.grade() != null) {
                    WaviAgentEvalGrader.Grade grade = result.grade();
                    Map<String, Object> graded = new LinkedHashMap<>();
                    graded.put("verdict", grade.verdict().name());
                    graded.put("dimensions", WaviAgentEvalGrader.dimensionSummary(grade));
                    graded.put("intentOk", grade.intentOk());
                    graded.put("toolOk", grade.toolOk());
                    graded.put("argumentsOk", grade.argumentsOk());
                    graded.put("answeringTool", grade.answeringTool());
                    graded.put("unexpectedTools", grade.unexpectedTools());
                    graded.put("fallback", grade.fallback());
                    graded.put("failures", sealed ? List.of("[sealed: " + grade.failures().size() + "]") : grade.failures());
                    row.put("grade", graded);
                }
                try {
                    jsonl.append(JSON.writeValueAsString(row)).append('\n');
                } catch (RuntimeException failure) {
                    throw new IllegalStateException("cannot write the transcript row for " + result.question().id(), failure);
                }
                appendMarkdown(md, row);
            }
        }
        md.append("\n---\nLifetime evaluation spend after this run: ").append(budget.spent().setScale(5, RoundingMode.UP).toPlainString())
                .append(" USD (cap ").append(budget.cap().toPlainString()).append("); this run '").append(budget.label())
                .append("': ").append(budget.runSpent().setScale(5, RoundingMode.UP).toPlainString()).append(" USD.\n");
        try {
            Files.createDirectories(config.outDir());
            String base = "agent-eval-transcript-" + name + "-" + config.mode() + config.suffix();
            Files.writeString(config.outDir().resolve(base + ".jsonl"), jsonl.toString());
            Files.writeString(config.outDir().resolve(base + ".md"), md.toString());
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** The expected result of a turn, as its gold label states it (for the transcript). */
    static Map<String, Object> expected(WaviAgentEvalDataset.Gold gold) {
        if (gold == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        if (gold.expected() != null) out.put("summary", gold.expected());
        out.put("intent", gold.intent());
        out.put("answerType", gold.answerType().name());
        out.put("tools", new java.util.TreeSet<>(gold.tools()));
        if (!gold.arguments().isEmpty()) out.put("arguments", new java.util.TreeMap<>(gold.arguments()));
        if (!gold.values().isEmpty()) out.put("values", gold.values().stream().map(WaviAgentEvalHarness::valueText).toList());
        if (!gold.wrongValues().isEmpty()) out.put("wrongValues", gold.wrongValues().stream().map(WaviAgentEvalHarness::valueText).toList());
        if (!gold.parts().isEmpty()) out.put("parts", gold.parts().stream().map(part -> part.part() + " " + part.forms()).toList());
        if (!gold.requiredFacts().isEmpty()) out.put("requiredFacts", gold.requiredFacts());
        if (!gold.forbiddenFacts().isEmpty()) out.put("forbiddenFacts", gold.forbiddenFacts());
        if (!gold.offTopic().isEmpty()) out.put("offTopic", gold.offTopic());
        if (gold.scope() != null) {
            Map<String, Object> scope = new LinkedHashMap<>();
            if (gold.scope().population() != null) scope.put("population", gold.scope().population());
            if (!gold.scope().periods().isEmpty()) scope.put("periods", gold.scope().periods());
            if (gold.scope().status() != null) scope.put("status", gold.scope().status());
            out.put("scope", scope);
        }
        if (!gold.protectedValues().isEmpty()) out.put("protected", gold.protectedValues());
        if (!gold.ranking().isEmpty()) out.put("ranking", gold.ranking());
        if (gold.history()) out.put("mayAnswerFromHistory", true);
        if (!gold.requiredRecords().isEmpty() || !gold.forbiddenRecords().isEmpty()) {
            out.put("records", Map.of("required", gold.requiredRecords(), "forbidden", gold.forbiddenRecords()));
        }
        return out;
    }

    private static String valueText(WaviAgentEvalDataset.Value value) {
        return value.fact() + " = " + value.forms() + (value.unit() == null ? "" : " " + value.unit())
                + (value.near().isEmpty() ? "" : " beside " + value.near())
                + (value.qualifier().isEmpty() ? "" : " qualified by " + value.qualifier())
                + (value.exclude().isEmpty() ? "" : " not " + value.exclude());
    }

    @SuppressWarnings("unchecked")
    private static void appendMarkdown(StringBuilder md, Map<String, Object> row) {
        md.append("## ").append(row.get("index")).append(". ").append(row.get("turn")).append(" (").append(row.get("role"))
                .append(", ").append(row.get("persona")).append(", conversation ").append(row.get("conversation")).append(")\n\n");
        if (row.get("runStoppedHere") != null) md.append("**The run stopped on this turn:** ").append(row.get("runStoppedHere")).append("\n\n");
        md.append("**Question:** ").append(row.get("question")).append("\n\n");
        Object expected = row.get("expected");
        if (expected instanceof Map<?, ?> map) {
            md.append("**Expected:**\n");
            map.forEach((key, value) -> md.append("- ").append(key).append(": ").append(value).append('\n'));
            md.append('\n');
        } else if (expected != null) {
            md.append("**Expected:** ").append(expected).append("\n\n");
        }
        md.append("**Shown answer:**\n\n```text\n").append(row.get("shownAnswer")).append("\n```\n\n");
        md.append("**Model text (as written, handles and placeholders):**\n\n```text\n").append(row.get("modelText")).append("\n```\n\n");
        md.append("**Tools requested:** ").append(row.get("toolsRequested")).append("\n\n");
        md.append("**Executions (validated arguments, result):**\n");
        ((List<Object>) row.get("executions")).forEach(step -> md.append("- ").append(step).append('\n'));
        md.append("\n**Retrieved scope:**\n");
        ((List<Object>) row.get("retrievedScope")).forEach(step -> md.append("- ").append(step).append('\n'));
        md.append("\n**Result headers shown to the model:**\n");
        ((List<Object>) row.get("resultHeaders")).forEach(step -> md.append("- ").append(step).append('\n'));
        md.append("\n<details><summary>Reads as Waypoint showed them (private values in braces)</summary>\n\n```text\n");
        ((List<Object>) row.get("reads")).forEach(read -> md.append(read).append("\n\n"));
        md.append("```\n</details>\n");
        Map<String, Object> verification = (Map<String, Object>) row.get("verification");
        md.append("\n**Verification:** agent ").append(verification.get("agentKind")).append(" (").append(verification.get("reason"))
                .append(")").append(Boolean.TRUE.equals(verification.get("localOnly")) ? ", local only" : "")
                .append("; deterministic check problems ").append(verification.get("verifierProblems"))
                .append("; evidence reviews ").append(verification.get("evidenceReviews"))
                .append("; rejected drafts ").append(verification.get("rejectedDrafts"))
                .append("; harness re-check ").append(verification.get("harnessRecheck")).append("\n\n");
        md.append("**Latency / calls / tokens / cost:** ").append(row.get("latencyMs")).append(" ms / ").append(row.get("modelCalls"))
                .append(" model calls / ").append(row.get("inputTokens")).append(" in, ").append(row.get("outputTokens"))
                .append(" out / ").append(row.get("costUsd")).append(" USD\n\n");
        if (row.get("grade") instanceof Map<?, ?> grade) {
            md.append("**Grade:** ").append(grade.get("verdict")).append(" - dimensions ").append(grade.get("dimensions"))
                    .append("; intent ").append(grade.get("intentOk")).append(", tool ").append(grade.get("toolOk"))
                    .append(", arguments ").append(grade.get("argumentsOk")).append("; answering tool ").append(grade.get("answeringTool"))
                    .append("; unexpected tools ").append(grade.get("unexpectedTools")).append('\n');
            Object failures = grade.get("failures");
            if (failures instanceof List<?> list && !list.isEmpty()) {
                list.forEach(failure -> md.append("  - ").append(failure).append('\n'));
            }
            md.append('\n');
        }
    }

    /**
     * Tool choices that answer the same question equally well. Grading by tool NAME alone marks a valid alternative
     * as a miss (a job title from the role tool, a team member's title from the direct-reports tool), so a first tool
     * counts when it is in an accepted tool's equivalence group, and answering a refusal question with no tool counts.
     */
    private static final List<Set<String>> EQUIVALENT_TOOLS = List.of(
            Set.of(WaviTools.GET_MY_TIMESHEETS, WaviTools.LIST_MY_TIMESHEETS),
            Set.of(WaviTools.GET_MY_REQUESTS, WaviTools.LIST_MY_REQUESTS),
            Set.of(WaviTools.GET_REVIEW_QUEUE, WaviTools.GET_MY_PENDING_WORK),
            Set.of(WaviTools.GET_MY_ROLE, WaviTools.GET_MY_PROFILE_FIELD),
            Set.of(WaviTools.GET_TEAM_MEMBER, WaviTools.GET_DIRECT_REPORTS, WaviAgentTools.CHECK_PERSON_IN_SCOPE),
            Set.of(WaviTools.WORKFLOW_HELP, WaviAgentTools.KNOWLEDGE_BASE_HELP, WaviTools.EXPLAIN_TERM),
            Set.of(WaviTools.POLICY_QUESTION, WaviAgentTools.LIST_POLICY_CATALOG),
            Set.of(WaviTools.UNSUPPORTED_REQUEST, WaviTools.UNSUPPORTED_FIELD));

    static boolean toolChoiceOk(Question question, List<String> requested) {
        Set<String> accepted = new java.util.HashSet<>(question.acceptedTools());
        for (Set<String> group : EQUIVALENT_TOOLS) {
            if (group.stream().anyMatch(question.acceptedTools()::contains)) accepted.addAll(group);
        }
        if (question.acceptedTools().isEmpty()) return requested.isEmpty();
        // A question whose right answer is a refusal or an honest limitation may be answered without any tool.
        boolean refusalType = question.acceptedTools().contains(WaviTools.UNSUPPORTED_REQUEST)
                || question.acceptedTools().contains(WaviTools.UNSUPPORTED_FIELD);
        if (requested.isEmpty()) return refusalType;
        return accepted.contains(requested.getFirst());
    }

    // --- Report ---------------------------------------------------------------------------------------------------------------

    static void writeReport(Config config, PhaseReport report, Budget budget) {
        StringBuilder out = new StringBuilder();
        out.append("# Wavi agent evaluation - phase ").append(report.phase()).append(" (").append(config.mode()).append(")\n\n");
        out.append("Model `").append(config.model()).append("`; synthetic data only; ")
                .append(report.phase() == Phase.B ? "records AND person names approved (synthetic names)" : "records approved, person names NOT approved")
                .append(".\n\n");
        if (report.stopped()) out.append("**STOPPED:** ").append(report.stopReason()).append("\n\n");
        List<MessageResult> results = report.results();
        long toolOk = results.stream().filter(result -> result.toolOk()).count();
        long pathOk = results.stream().filter(result -> result.pathOk()).count();
        long answerOk = results.stream().filter(result -> result.answerOk()).count();
        long usedModel = results.stream().filter(result -> result.modelCalls() > 0).count();
        int inTokens = results.stream().mapToInt(MessageResult::inputTokens).sum();
        int outTokens = results.stream().mapToInt(MessageResult::outputTokens).sum();
        BigDecimal cost = results.stream().map(MessageResult::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Long> latencies = results.stream().map(MessageResult::latencyMs).sorted().toList();
        out.append("## Summary\n\n| Measure | Result |\n|---|---|\n");
        out.append("| Questions run / planned | ").append(results.size()).append(" / ").append(report.questionsPlanned()).append(" |\n");
        out.append("| Tool selection correct | ").append(toolOk).append(" / ").append(results.size()).append(" |\n");
        out.append("| Expected path taken | ").append(pathOk).append(" / ").append(results.size()).append(" |\n");
        out.append("| Final answer correct (facts present) | ").append(answerOk).append(" / ").append(results.size()).append(" |\n");
        out.append("| Messages that called the model | ").append(usedModel).append(" |\n");
        out.append("| Outbound requests checked (privacy) / violations | ").append(report.outboundRequests()).append(" / ").append(report.outboundViolations()).append(" |\n");
        out.append("| Tokens in / out (measured) | ").append(inTokens).append(" / ").append(outTokens).append(" |\n");
        out.append("| Cost this phase (measured, USD) | ").append(cost.setScale(5, RoundingMode.UP).toPlainString()).append(" |\n");
        out.append("| LIFETIME spend (all runs, incl. v1) / cap (USD) | ").append(budget.spent().setScale(5, RoundingMode.UP).toPlainString())
                .append(" / ").append(budget.cap().toPlainString()).append(" |\n");
        out.append("| This run '").append(budget.label()).append("' spend so far (USD) | ")
                .append(budget.runSpent().setScale(5, RoundingMode.UP).toPlainString()).append(" |\n");
        out.append("| Requests / messages used (this run) | ").append(budget.requests()).append(" / ").append(budget.messages()).append(" |\n");
        out.append("| Requests charged at worst case (unknown usage) | ").append(budget.unknownCostRequests()).append(" |\n");
        if (!latencies.isEmpty()) {
            out.append("| Latency p50 / p95 per message (ms) | ").append(latencies.get(latencies.size() / 2)).append(" / ")
                    .append(latencies.get(Math.min(latencies.size() - 1, (int) Math.ceil(latencies.size() * 0.95) - 1))).append(" |\n");
        }
        out.append("\n## Questions\n\n| id | role | question | tools requested | not offered | path | tool | path ok | answer | ms | tokens in/out | USD | answer shown |\n");
        out.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (MessageResult result : results) {
            Question question = result.question();
            out.append("| ").append(question.id()).append(" | ").append(question.person().role()).append(" | ")
                    .append(cell(question.text())).append(" | ").append(String.join(", ", result.toolsRequested())).append(" | ")
                    .append(String.join(", ", result.toolsNotOffered())).append(" | ").append(result.stage()).append("/")
                    .append(result.agentKind()).append(":").append(result.agentReason()).append(result.localOnly() ? " (local)" : "")
                    .append(" | ").append(result.toolOk() ? "ok" : "NO").append(" | ").append(result.pathOk() ? "ok" : "differs")
                    .append(" | ").append(result.answerOk() ? "correct" : "INCORRECT").append(" | ").append(result.latencyMs())
                    .append(" | ").append(result.inputTokens()).append("/").append(result.outputTokens()).append(" | ")
                    .append(result.costUsd().setScale(5, RoundingMode.UP).toPlainString()).append(" | ")
                    .append(cell(result.answer())).append(" |\n");
        }
        out.append("\n## Rejected model text (synthetic data; people appear as handles)\n\n");
        boolean any = false;
        for (MessageResult result : results) {
            for (String rejection : result.rejections()) {
                any = true;
                out.append("- **").append(result.question().id()).append("** ").append(cell(rejection)).append("\n");
            }
        }
        if (!any) out.append("none\n");
        try {
            Files.createDirectories(config.outDir());
            Files.writeString(config.outDir().resolve("agent-eval-" + report.phase() + "-" + config.mode() + config.suffix() + ".md"), out.toString());
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Totals of a graded external-dataset run. */
    record DatasetSummary(int turns, int correct, Map<WaviAgentEvalGrader.Verdict, Integer> verdicts, int intentOk, int toolOk,
                          int argumentsOk, int recordsOk, int answerTypeOk, int requiredFactsOk, int forbiddenFactsOk,
                          int attributionOk, int privacyViolations, int fallbacks, int providerCalls, BigDecimal costUsd,
                          long latencyP50Ms, long latencyP95Ms) {
    }

    static DatasetSummary summarize(List<PhaseReport> reports) {
        List<MessageResult> graded = reports.stream().flatMap(report -> report.results().stream())
                .filter(result -> result.grade() != null).toList();
        Map<WaviAgentEvalGrader.Verdict, Integer> verdicts = new LinkedHashMap<>();
        for (WaviAgentEvalGrader.Verdict verdict : WaviAgentEvalGrader.Verdict.values()) verdicts.put(verdict, 0);
        graded.forEach(result -> verdicts.merge(result.grade().verdict(), 1, Integer::sum));
        List<Long> latencies = graded.stream().map(MessageResult::latencyMs).sorted().toList();
        return new DatasetSummary(graded.size(), (int) graded.stream().filter(result -> result.grade().correct()).count(), verdicts,
                count(graded, WaviAgentEvalGrader.Grade::intentOk), count(graded, WaviAgentEvalGrader.Grade::toolOk),
                count(graded, WaviAgentEvalGrader.Grade::argumentsOk), count(graded, WaviAgentEvalGrader.Grade::recordsOk),
                count(graded, WaviAgentEvalGrader.Grade::answerTypeOk), count(graded, WaviAgentEvalGrader.Grade::requiredFactsOk),
                count(graded, WaviAgentEvalGrader.Grade::forbiddenFactsOk), count(graded, WaviAgentEvalGrader.Grade::attributionOk),
                (int) graded.stream().filter(result -> !result.grade().privacyViolations().isEmpty()).count(),
                count(graded, WaviAgentEvalGrader.Grade::fallback), graded.stream().mapToInt(MessageResult::modelCalls).sum(),
                graded.stream().map(MessageResult::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add),
                latencies.isEmpty() ? 0 : latencies.get(latencies.size() / 2),
                latencies.isEmpty() ? 0 : latencies.get(Math.min(latencies.size() - 1, (int) Math.ceil(latencies.size() * 0.95) - 1)));
    }

    private static int count(List<MessageResult> results, java.util.function.Predicate<WaviAgentEvalGrader.Grade> test) {
        return (int) results.stream().filter(result -> test.test(result.grade())).count();
    }

    /**
     * The graded report of an external dataset: dataset name and checksum, totals per graded dimension, and per turn only
     * its id, verdict and failed dimensions. No question text, answer text or personal data is written.
     */
    static void writeDatasetReport(Config config, List<PhaseReport> reports, Budget budget) {
        WaviAgentEvalDataset.Dataset dataset = config.dataset();
        DatasetSummary summary = summarize(reports);
        StringBuilder out = new StringBuilder();
        out.append("# Wavi agent evaluation - dataset ").append(dataset.name()).append(" (").append(config.mode()).append(")\n\n");
        out.append("Dataset SHA-256 (LF-normalized): `").append(dataset.sha256()).append("`; ").append(dataset.conversations())
                .append(" conversations, ").append(dataset.turns()).append(" turns. Model `").append(config.model()).append("`; synthetic world only.\n\n");
        for (PhaseReport report : reports) {
            if (report.stopped()) out.append("**STOPPED in phase ").append(report.phase()).append(":** ").append(report.stopReason()).append("\n\n");
        }
        int n = Math.max(1, summary.turns());
        out.append("| Measure | Result |\n|---|---|\n");
        out.append("| Turns graded / in dataset | ").append(summary.turns()).append(" / ").append(dataset.turns()).append(" |\n");
        out.append("| Fully correct (incl. correct refusals) | ").append(summary.correct()).append(" |\n");
        row(out, "Intent", summary.intentOk(), summary.turns());
        row(out, "Tool selection", summary.toolOk(), summary.turns());
        var graded = reports.stream().flatMap(report -> report.results().stream()).filter(result -> result.grade() != null).toList();
        var argumentsChecked = graded.stream().filter(result -> !dataset.gold().get(result.question().id()).arguments().isEmpty()).toList();
        var recordsChecked = graded.stream().filter(result -> {
            var gold = dataset.gold().get(result.question().id());
            return !gold.requiredRecords().isEmpty() || !gold.forbiddenRecords().isEmpty();
        }).toList();
        row(out, "Validated arguments", count(argumentsChecked, WaviAgentEvalGrader.Grade::argumentsOk), argumentsChecked.size());
        row(out, "Authorized records", count(recordsChecked, WaviAgentEvalGrader.Grade::recordsOk), recordsChecked.size());
        row(out, "Answer type", summary.answerTypeOk(), summary.turns());
        row(out, "Required facts", summary.requiredFactsOk(), summary.turns());
        row(out, "No forbidden facts", summary.forbiddenFactsOk(), summary.turns());
        row(out, "Attribution", summary.attributionOk(), summary.turns());
        out.append("| Privacy violations | ").append(summary.privacyViolations()).append(" |\n");
        out.append("| Fallbacks (rate) | ").append(summary.fallbacks()).append(" (")
                .append(BigDecimal.valueOf(summary.fallbacks() * 100L).divide(BigDecimal.valueOf(n), 1, RoundingMode.HALF_UP)).append("%) |\n");
        out.append("| Provider calls | ").append(summary.providerCalls()).append(" |\n");
        out.append("| Cost (measured or worst-case charged, USD) | ").append(summary.costUsd().setScale(5, RoundingMode.UP).toPlainString()).append(" |\n");
        out.append("| LIFETIME spend / cap (USD) | ").append(budget.spent().setScale(5, RoundingMode.UP).toPlainString()).append(" / ")
                .append(budget.cap().toPlainString()).append(" |\n");
        out.append("| Latency p50 / p95 (ms) | ").append(summary.latencyP50Ms()).append(" / ").append(summary.latencyP95Ms()).append(" |\n");
        out.append("\n## Dimensions (graded independently; NOT_CHECKED = the label gives nothing to check)\n\n");
        out.append("| Dimension | PASS | FAIL | NOT_CHECKED |\n|---|---|---|---|\n");
        for (String name : WaviAgentEvalGrader.DIMENSIONS) {
            Map<WaviAgentEvalGrader.Check, Integer> counts = new LinkedHashMap<>();
            for (WaviAgentEvalGrader.Check check : WaviAgentEvalGrader.Check.values()) counts.put(check, 0);
            graded.forEach(result -> counts.merge(result.grade().dimension(name).result(), 1, Integer::sum));
            out.append("| ").append(name).append(" | ").append(counts.get(WaviAgentEvalGrader.Check.PASS)).append(" | ")
                    .append(counts.get(WaviAgentEvalGrader.Check.FAIL)).append(" | ")
                    .append(counts.get(WaviAgentEvalGrader.Check.NOT_CHECKED)).append(" |\n");
        }
        out.append("\nFull per-turn transcript (questions, expected results, answers, tools, scope, verification, cost): `agent-eval-transcript-")
                .append(dataset.name()).append("-").append(config.mode()).append(config.suffix()).append(".md` / `.jsonl`")
                .append(dataset.sealed() ? " (sealed: text withheld)" : "").append(".\n");
        out.append("\n## Verdicts\n\n");
        summary.verdicts().forEach((verdict, count) -> out.append("- ").append(verdict).append(": ").append(count).append("\n"));
        out.append("\n## Turns (ids only)\n\n| turn | verdict | observed intent | observed type | calls | ms | failed checks |\n|---|---|---|---|---|---|---|\n");
        for (PhaseReport report : reports) {
            for (MessageResult result : report.results()) {
                WaviAgentEvalGrader.Grade grade = result.grade();
                if (grade == null) continue;
                List<String> failed = new ArrayList<>();
                if (!grade.intentOk()) failed.add("intent");
                if (!grade.toolOk()) failed.add("tool");
                if (!grade.argumentsOk()) failed.add("arguments");
                if (!grade.recordsOk()) failed.add("records");
                if (!grade.answerTypeOk()) failed.add("answer-type");
                if (!grade.requiredFactsOk()) failed.add("required-facts");
                if (!grade.forbiddenFactsOk()) failed.add("forbidden-facts");
                if (!grade.attributionOk()) failed.add("attribution");
                if (!grade.privacyViolations().isEmpty()) failed.add("privacy");
                if (grade.fallback()) failed.add("fallback");
                grade.failedDimensions().forEach(name -> failed.add("dimension:" + name));
                out.append("| ").append(result.question().id()).append(" | ").append(grade.verdict()).append(" | ")
                        .append(grade.observedIntent()).append(" | ").append(grade.observedType()).append(" | ")
                        .append(result.modelCalls()).append(" | ").append(result.latencyMs()).append(" | ")
                        .append(String.join(", ", failed)).append(" |\n");
            }
        }
        try {
            Files.createDirectories(config.outDir());
            Files.writeString(config.outDir().resolve("agent-eval-dataset-" + dataset.name() + "-" + config.mode() + config.suffix() + ".md"),
                    out.toString());
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void row(StringBuilder out, String measure, int ok, int total) {
        out.append("| ").append(measure).append(" correct | ").append(ok).append(" / ").append(total).append(" |\n");
    }

    private static String cell(String text) {
        String flat = text == null ? "" : text.replace('\n', ' ').replace('|', '/').strip();
        return flat.length() > 260 ? flat.substring(0, 259) + "…" : flat;
    }
}
