package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Proposes a written answer to Wavy's real agent loop with only the model's part scripted: the given tool calls are
 * made, then the given text is the answer. No model is called. The tools' results come from the testing database
 * ({@link WavyAnswerReplayProbeTest}) or from results recorded there ({@link WavyRecordedAnswersTest}, no database).
 */
final class WavyAnswerReplay {

    /** A tool call as the model made it; the person it is about is given by full name. */
    record Call(String tool, Map<String, Object> arguments) {
    }

    /**
     * One written answer to replay, with the verdict after reading it against the records: {@code right}, {@code wrong},
     * {@code incomplete}, or {@code server} for a fallback Waypoint wrote itself.
     *
     * @param conversation turns of one conversation share it; earlier turns are replayed first
     * @param earlier      the answer rests on earlier answers of the conversation, not on a lookup
     */
    record Case(String id, String run, String source, String conversation, int turn, String login, String question,
                List<Call> calls, String answer, String verdict, String note, boolean earlier) {
    }

    private record CaseFile(String note, List<Case> cases) {
    }

    /** The cases of every {@code answers*.json} file in the folder, in name order. */
    static List<Case> cases(Path folder) {
        List<Case> all = new ArrayList<>();
        java.io.File[] files = folder.toFile().listFiles((dir, name) -> name.startsWith("answers") && name.endsWith(".json"));
        for (java.io.File file : files == null ? new java.io.File[0] : java.util.Arrays.stream(files).sorted().toList().toArray(java.io.File[]::new)) {
            all.addAll(JsonMapper.builder().build().readValue(file, CaseFile.class).cases());
        }
        return all;
    }

    /** Replays a case after the earlier turns of its conversation, as they were shown. */
    static Result replay(Case item, List<Case> all, Reader reader, WaviToolLayer layer, LocalDate today) {
        WavyAnswerReplay conversation = new WavyAnswerReplay(reader, layer, today);
        for (Case before : all) {
            if (before.turn() < item.turn() && before.conversation().equals(item.conversation()) && before.run().equals(item.run())
                    && !before.source().startsWith("draft")) {
                conversation.ask(before.question(), before.calls(), before.answer(), before.earlier());
            }
        }
        return conversation.ask(item.question(), item.calls(), item.answer(), item.earlier());
    }

    /** Who asks, and who they may see, as the service gives it to the loop. */
    record Reader(String login, UserRole role, String userId, String organizationId, List<WaviPersonHandles.Person> people,
                  List<String> organizationNames, String delegatedAccessNote, List<String> capabilities) {
        VerifiedMyHrActor actor() {
            return TestActors.actor(userId, organizationId, role);
        }
    }

    /** One lookup with what the tool layer returned for it. */
    record Lookup(String key, WaviToolLayer.Outcome outcome) {
    }

    /** Everything a replay needs without a database: readers and the results of every lookup, on one day. */
    record Recording(LocalDate day, List<Reader> readers, List<Lookup> lookups) {
        static Recording read(Path file) {
            return JsonMapper.builder().build().readValue(file.toFile(), Recording.class);
        }

        void write(Path file) {
            JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValue(file.toFile(), this);
        }
    }

    /** What Wavy did with the proposed answer: its findings, what the paid evidence review would have been asked, and the reply. */
    record Result(List<WaviAgentLoop.Rejection> refusals, List<String> reviews, WaviAgentLoop.Outcome outcome, String toolText) {
        String verdict() {
            return !refusals.isEmpty() ? "REFUSED" : !reviews.isEmpty() ? "REVIEWED" : "ACCEPTED";
        }

        /** The refusal's findings, or the values the evidence review was asked to look at first. */
        String findings() {
            if (!refusals.isEmpty()) return refusals.getFirst().problems().toString();
            return reviews.stream().flatMap(String::lines).filter(line -> line.startsWith("Values to check"))
                    .map(line -> '{' + line.substring(line.indexOf(':') + 2) + '}').findFirst().orElse("");
        }
    }

    /**
     * A tool layer that runs each lookup once and then answers it from memory, so every case sees the same result and the
     * database is read once. Without a {@code source} only recorded lookups are answered; any other one is listed in
     * {@link #missing}.
     */
    static final class Remembering extends WaviToolLayer {
        private final WaviToolLayer source;
        final Map<String, Outcome> outcomes = new LinkedHashMap<>();
        final Set<String> missing = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

        Remembering(WaviToolLayer source) {
            super(source.registry(), source::capabilitiesOf);
            this.source = source;
        }

        Remembering(WaviToolRegistry registry, Recording recording) {
            super(registry, actor -> recording.readers().stream().filter(reader -> reader.userId().equals(actor.userId()))
                    .flatMap(reader -> reader.capabilities().stream()).map(OrganizationAccessService.Permission::valueOf)
                    .collect(Collectors.toSet()));
            this.source = null;
            recording.lookups().forEach(lookup -> outcomes.put(lookup.key(), lookup.outcome()));
        }

        static String key(String userId, String tool, Map<String, Object> arguments, String personUserId) {
            return userId + " " + tool + " " + new TreeMap<>(arguments) + (personUserId == null ? "" : " @" + personUserId);
        }

        @Override
        Outcome execute(WaviRouterDecision decision, VerifiedMyHrActor actor, LocalDate today, String message,
                        WaviPersonHandles.Person person) {
            String key = key(actor.userId(), decision.tool(), decision.arguments(), person == null ? null : person.userId());
            Outcome known = outcomes.get(key);
            if (known != null) return known;
            if (source == null) {
                missing.add(key);
                throw new IllegalStateException("not recorded");
            }
            Outcome read = source.execute(decision, actor, today, message, person);
            outcomes.put(key, read);
            return read;
        }
    }

    private static final Pattern RESULT = Pattern.compile("Result (R\\d+) - status");
    private static final Pattern EARLIER = Pattern.compile("\\[Reference (R\\d+) - status EARLIER");

    private final Reader reader;
    private final WaviToolLayer layer;
    private final LocalDate today;
    private final WaviAgentLoop loop;
    private final List<MyHrChatHistoryMessage> history = new ArrayList<>();
    private final List<WaviAgentLoop.Rejection> refusals = new ArrayList<>();
    private final List<String> reviews = new ArrayList<>();
    private List<Call> calls = List.of();
    private String answer = "";
    private boolean citesEarlier;
    private String toolText = "";

    /** One conversation: the answer shown for a turn is the history of the next, as in the browser. */
    WavyAnswerReplay(Reader reader, WaviToolLayer layer, LocalDate today) {
        this.reader = reader;
        this.layer = layer;
        this.today = today;
        this.loop = WaviAgentLoop.withRecordTools((system, messages, tools, allowTools, max) -> script(system, messages),
                permitAll(), WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.observeRejections(refusals::add);
    }

    WaviAgentLoop loop() {
        return loop;
    }

    /** @param earlier whether the answer rests on the verified answers earlier in the conversation instead of a lookup */
    Result ask(String question, List<Call> toolCalls, String proposed, boolean earlier) {
        calls = toolCalls;
        answer = proposed;
        citesEarlier = earlier;
        refusals.clear();
        reviews.clear();
        toolText = "";
        WaviAgentLoop.Scope scope = new WaviAgentLoop.Scope("replay", reader::people, reader::organizationNames, null,
                reply -> false, reader::delegatedAccessNote);
        WaviAgentLoop.Outcome outcome = loop.run(reader.actor(), question, List.copyOf(history), null, today, layer, scope);
        history.add(new MyHrChatHistoryMessage("user", question));
        history.add(new MyHrChatHistoryMessage("assistant", outcome.text() == null ? "-" : outcome.text()));
        return new Result(List.copyOf(refusals), List.copyOf(reviews), outcome, toolText);
    }

    private ClaudeChatClient.ToolTurn script(String system, List<Map<String, Object>> messages) {
        if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
            String asked = String.valueOf(messages.getFirst().get("content"));
            reviews.add(asked);
            return turn(asked.contains("which cites no result") ? "CONVERSATION" : "RECORD_SUPPORTED", List.of());
        }
        StringBuilder results = new StringBuilder();
        List<String> cited = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            if (message.get("content") instanceof String text) {
                for (Matcher id = EARLIER.matcher(text); citesEarlier && id.find(); ) cited.add(id.group(1));
            } else if (message.get("content") instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (!(block instanceof Map<?, ?> map) || !"tool_result".equals(map.get("type"))) continue;
                    results.append(map.get("content")).append('\n');
                    for (Matcher id = RESULT.matcher(String.valueOf(map.get("content"))); id.find(); ) cited.add(id.group(1));
                }
            }
        }
        toolText = results.toString();
        if (results.isEmpty() && !calls.isEmpty()) return turn(null, calls.stream().map(this::request).toList());
        return turn("Basis: " + (cited.isEmpty() ? "none" : String.join(", ", cited)) + "\n" + asModelWrote(answer), List.of());
    }

    private ClaudeChatClient.ToolCall request(Call call) {
        Map<String, Object> input = new LinkedHashMap<>(call.arguments());
        // A person the user may see is named by handle; any other name stays the model's own words.
        if (input.get("person") instanceof String name) input.put("person", hider().hide(name).replaceAll("[\\[\\]]", ""));
        return new ClaudeChatClient.ToolCall("call-" + calls.indexOf(call), call.tool(), input);
    }

    /** Names as handles and private values as their references: the model never saw either. */
    private String asModelWrote(String shown) {
        String text = shown;
        Map<String, String> references = new TreeMap<>(java.util.Comparator.comparingInt(String::length).reversed()
                .thenComparing(java.util.Comparator.naturalOrder()));
        @SuppressWarnings("unchecked")
        Map<String, String> issued = (Map<String, String>) ReflectionTestUtils.getField(table(), "valueReferences");
        issued.forEach((key, reference) -> references.put(key.substring(key.indexOf('\0') + 1), reference));
        for (Map.Entry<String, String> value : references.entrySet()) {
            if (value.getKey().length() > 3) text = text.replace(value.getKey(), value.getValue());
        }
        return hider().hide(text);
    }

    private WaviPersonHandles hider() {
        return new WaviPersonHandles(table(), reader.people(), reader.organizationNames());
    }

    private WaviPersonHandles.Table table() {
        WaviPersonHandles.Registry registry = (WaviPersonHandles.Registry) ReflectionTestUtils.getField(loop, "handleRegistry");
        return registry.table(reader.userId(), "replay", System.currentTimeMillis());
    }

    /** Nothing leaves this process: the "model" is the script above. */
    static ExternalRecordProcessingAuthorization permitAll() {
        return Mockito.mock(ExternalRecordProcessingAuthorization.class, call ->
                call.getMethod().getReturnType() == boolean.class ? Boolean.TRUE : Mockito.RETURNS_DEFAULTS.answer(call));
    }

    private static ClaudeChatClient.ToolTurn turn(String text, List<ClaudeChatClient.ToolCall> calls) {
        List<Map<String, Object>> content = new ArrayList<>();
        if (text != null) content.add(Map.of("type", "text", "text", text));
        for (ClaudeChatClient.ToolCall call : calls) {
            content.add(Map.of("type", "tool_use", "id", call.id(), "name", call.name(), "input", call.input()));
        }
        return new ClaudeChatClient.ToolTurn(text, calls, content, ClaudeChatClient.RouteUsage.NONE, "replay-script");
    }
}
