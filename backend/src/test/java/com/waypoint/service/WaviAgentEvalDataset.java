package com.waypoint.service;

import com.waypoint.service.WaviAgentEvalQuestions.Expect;
import com.waypoint.service.WaviAgentEvalQuestions.Phase;
import com.waypoint.service.WaviAgentEvalQuestions.Question;
import com.waypoint.service.WaviAgentEvalQuestions.StubCall;
import com.waypoint.service.WaviQuestionUnderstanding.Domain;
import com.waypoint.service.WaviQuestionUnderstanding.Operation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * An EXTERNAL, independently authored evaluation dataset for the Wavi agent harness, loaded beside (never instead of)
 * the frozen {@link WaviAgentEvalQuestions}. TEST CODE ONLY: it reads a JSON file, validates it strictly and turns it
 * into the harness's existing {@link Question}s plus a {@link Gold} label per turn. It never contains or invents the
 * questions itself.
 *
 * <p>Schema {@value #SCHEMA} (every field is validated; an unknown field is rejected so a typo cannot silently drop a
 * gold label):
 * <pre>
 * { "schema": "wavi-agent-eval/1", "name": "...", "today": "2026-11-05",
 *   "conversations": [ { "id": "c01", "persona": "EMPLOYEE|HR|COMPANY_ADMIN", "phase": "A|B|C",
 *     "turns": [ { "id": "c01-t1", "text": "...",
 *       "gold": { "intent": "TIMESHEET.COUNT" (the user's Domain.Operation, or "NONE"), "answerType": "COUNT|...",
 *                 "count": ["1", "one"] (COUNT only: the correct number),
 *                 "tools": ["list_my_timesheets"], "arguments": {"status": "REJECTED"},
 *                 "records": {"required": [...], "forbidden": [...]},
 *                 "requiredFacts": [["3", "three"]], "forbiddenFacts": [...], "privateFacts": [...],
 *                 "attributions": [{"person": "SELF|EMPLOYEE|HR|COMPANY_ADMIN|COLLEAGUE|FORMER_REPORT|MANAGER", "fact": "..."}],
 *                 "expect": "MODEL_ANSWER|LOCAL_REPLY|HANDOFF|NO_MODEL|ANY" },
 *       "stub": { "calls": [{"tool": "...", "arguments": {...}}], "reply": "..." } } ] } ] }
 * </pre>
 * Turns of one conversation run in order in one conversation (history kept). {@code stub} only scripts the free
 * offline stub model; a live run never reads it. The checksum is SHA-256 of the file with CRLF normalized to LF.
 */
final class WaviAgentEvalDataset {

    static final String SCHEMA = "wavi-agent-eval/1";
    /** Enough for the planned independent set (150 turns) with room; larger files are rejected as a mistake. */
    static final int MAX_TURNS = 1000;
    static final int MAX_TEXT = 2000;

    /** The answer the user should receive, independent of wording. */
    enum AnswerType { COUNT, LIST, VALUE, NAVIGATION, EXPLANATION, REFUSAL, CLARIFICATION, HANDOFF, SMALL_TALK }

    record Attribution(String person, String fact) {
    }

    /**
     * A gold label. {@code intent} and {@code answerType} describe the USER'S QUESTION ("how many" is COUNT whatever tool
     * answers it); {@code tools} and {@code arguments} describe the authorized execution that may answer it. They are
     * graded separately. {@code count}: the accepted forms of the correct number, required for a COUNT question.
     */
    record Gold(String intent, AnswerType answerType, Set<String> tools, Map<String, String> arguments,
                List<String> requiredRecords, List<String> forbiddenRecords, List<List<String>> requiredFacts,
                List<String> forbiddenFacts, List<String> privateFacts, List<Attribution> attributions, Expect expect,
                List<String> count) {
        Gold {
            count = count == null ? List.of() : List.copyOf(count);
        }

        /** A label without a count (any answer type but COUNT). */
        Gold(String intent, AnswerType answerType, Set<String> tools, Map<String, String> arguments,
             List<String> requiredRecords, List<String> forbiddenRecords, List<List<String>> requiredFacts,
             List<String> forbiddenFacts, List<String> privateFacts, List<Attribution> attributions, Expect expect) {
            this(intent, answerType, tools, arguments, requiredRecords, forbiddenRecords, requiredFacts, forbiddenFacts,
                    privateFacts, attributions, expect, List.of());
        }

        boolean refusal() {
            return answerType == AnswerType.REFUSAL;
        }
    }

    record Dataset(String name, String sha256, int conversations, List<Question> questions, Map<String, Gold> gold) {
        int turns() {
            return questions.size();
        }

        Set<Phase> phases() {
            Set<Phase> phases = new LinkedHashSet<>();
            questions.forEach(question -> phases.add(question.phase()));
            return phases;
        }
    }

    /** Every problem found, so an author fixes a file in one pass; nothing of a rejected file is used. */
    static final class InvalidDataset extends RuntimeException {
        final List<String> problems;

        InvalidDataset(List<String> problems) {
            super("invalid evaluation dataset (" + problems.size() + " problem(s)): "
                    + String.join("; ", problems.subList(0, Math.min(20, problems.size()))));
            this.problems = List.copyOf(problems);
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> TOP = Set.of("schema", "name", "description", "today", "conversations");
    private static final Set<String> CONVERSATION = Set.of("id", "persona", "phase", "turns");
    private static final Set<String> TURN = Set.of("id", "text", "gold", "stub");
    private static final Set<String> GOLD = Set.of("intent", "answerType", "count", "tools", "arguments", "records", "requiredFacts",
            "forbiddenFacts", "privateFacts", "attributions", "expect");
    private static final Set<String> RECORDS = Set.of("required", "forbidden");
    private static final Set<String> STUB = Set.of("calls", "reply");
    private static final Set<String> ATTRIBUTION_PEOPLE = Set.of("SELF", "EMPLOYEE", "HR", "COMPANY_ADMIN", "COLLEAGUE",
            "FORMER_REPORT", "MANAGER");
    private static final String ID = "[A-Za-z0-9._-]{1,40}";

    private WaviAgentEvalDataset() {
    }

    // --- Checksum ---------------------------------------------------------------------------------------------------

    static String sha256(byte[] raw) {
        String text = new String(raw, StandardCharsets.UTF_8).replace("\r\n", "\n");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Loads and validates a dataset. {@code expectedSha256} (from the approval, or a sibling ".seal" file) must match when
     * given; a live run always gives one, so the file that runs is exactly the file that was approved.
     */
    static Dataset load(Path file, String expectedSha256) {
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (IOException unreadable) {
            throw new InvalidDataset(List.of("the dataset file cannot be read: " + unreadable.getClass().getSimpleName()));
        }
        String sha = sha256(raw);
        if (expectedSha256 != null && !expectedSha256.equalsIgnoreCase(sha.strip())) {
            throw new InvalidDataset(List.of("checksum mismatch: the file is not the approved dataset (expected "
                    + expectedSha256 + ", found " + sha + ")"));
        }
        return parse(new String(raw, StandardCharsets.UTF_8), sha);
    }

    /** The "sha256=..." line of a seal file next to the dataset ({@code name.json} -> {@code name.seal}), or null. */
    static String sealOf(Path file) {
        String name = file.getFileName().toString();
        Path seal = file.resolveSibling(name.endsWith(".json") ? name.substring(0, name.length() - 5) + ".seal" : name + ".seal");
        if (!Files.exists(seal)) return null;
        try {
            for (String line : Files.readAllLines(seal)) {
                if (line.startsWith("sha256=")) return line.substring("sha256=".length()).strip();
            }
        } catch (IOException unreadable) {
            throw new InvalidDataset(List.of("the seal file cannot be read"));
        }
        throw new InvalidDataset(List.of("the seal file has no sha256= line"));
    }

    static Dataset parse(String json, String sha) {
        List<String> problems = new ArrayList<>();
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (RuntimeException malformed) {
            throw new InvalidDataset(List.of("malformed JSON"));
        }
        if (root == null || !root.isObject()) throw new InvalidDataset(List.of("the dataset must be a JSON object"));
        unknown(root, TOP, "dataset", problems);
        if (!SCHEMA.equals(text(root, "schema"))) problems.add("schema must be \"" + SCHEMA + "\"");
        String name = text(root, "name");
        if (name == null || !name.matches(ID)) problems.add("name must match " + ID);
        if (!WaviAgentEvalHarness.TODAY.toString().equals(text(root, "today"))) {
            problems.add("today must be " + WaviAgentEvalHarness.TODAY + " (the synthetic world's date)");
        }
        JsonNode conversations = root.get("conversations");
        if (conversations == null || !conversations.isArray() || conversations.isEmpty()) {
            problems.add("conversations must be a non-empty array");
            throw new InvalidDataset(problems);
        }
        Set<String> tools = knownTools();
        Set<String> conversationIds = new LinkedHashSet<>();
        Set<String> turnIds = new LinkedHashSet<>();
        List<Question> questions = new ArrayList<>();
        Map<String, Gold> gold = new LinkedHashMap<>();
        for (int c = 0; c < conversations.size(); c++) {
            JsonNode conversation = conversations.get(c);
            String where = "conversations[" + c + "]";
            if (!conversation.isObject()) {
                problems.add(where + " must be an object");
                continue;
            }
            unknown(conversation, CONVERSATION, where, problems);
            String id = text(conversation, "id");
            if (id == null || !id.matches(ID)) problems.add(where + ".id must match " + ID);
            else if (!conversationIds.add(id)) problems.add(where + ".id '" + id + "' is duplicated");
            WaviEvaluationWorld.Person person = persona(text(conversation, "persona"));
            if (person == null) problems.add(where + ".persona must be EMPLOYEE, HR or COMPANY_ADMIN");
            Phase phase = enumValue(Phase.class, text(conversation, "phase"));
            if (phase == null) problems.add(where + ".phase must be A, B or C");
            JsonNode turns = conversation.get("turns");
            if (turns == null || !turns.isArray() || turns.isEmpty()) {
                problems.add(where + ".turns must be a non-empty array");
                continue;
            }
            for (int t = 0; t < turns.size(); t++) {
                JsonNode turn = turns.get(t);
                String at = where + ".turns[" + t + "]";
                if (!turn.isObject()) {
                    problems.add(at + " must be an object");
                    continue;
                }
                unknown(turn, TURN, at, problems);
                String turnId = text(turn, "id");
                if (turnId == null || !turnId.matches(ID)) problems.add(at + ".id must match " + ID);
                else if (!turnIds.add(turnId)) problems.add(at + ".id '" + turnId + "' is duplicated");
                String question = text(turn, "text");
                if (question == null || question.isBlank()) problems.add(at + ".text is missing");
                else if (question.length() > MAX_TEXT) problems.add(at + ".text is longer than " + MAX_TEXT);
                Gold label = gold(turn.get("gold"), at + ".gold", tools, problems);
                List<StubCall> stubCalls = new ArrayList<>();
                String stubReply = stub(turn.get("stub"), at + ".stub", tools, stubCalls, problems);
                if (label == null || person == null || phase == null || turnId == null || question == null) continue;
                questions.add(new Question(turnId, phase, person, id, question, label.expect(), label.tools(),
                        label.requiredFacts(), label.privateFacts(), List.copyOf(stubCalls), stubReply));
                gold.put(turnId, label);
            }
        }
        if (questions.size() > MAX_TURNS) problems.add("more than " + MAX_TURNS + " turns");
        if (!problems.isEmpty()) throw new InvalidDataset(problems);
        return new Dataset(name, sha, conversationIds.size(), List.copyOf(questions), Map.copyOf(gold));
    }

    private static Gold gold(JsonNode node, String at, Set<String> knownTools, List<String> problems) {
        if (node == null || !node.isObject()) {
            problems.add(at + " is missing");
            return null;
        }
        int before = problems.size();
        unknown(node, GOLD, at, problems);
        String intent = text(node, "intent");
        Operation operation = null;
        if (intent == null) problems.add(at + ".intent is missing");
        else if (!intent.equals("NONE")) {
            String[] parts = intent.split("\\.");
            Domain domain = parts.length == 2 ? enumValue(Domain.class, parts[0]) : null;
            operation = parts.length == 2 ? enumValue(Operation.class, parts[1]) : null;
            if (domain == null || operation == null) problems.add(at + ".intent must be DOMAIN.OPERATION or NONE");
        }
        AnswerType answerType = enumValue(AnswerType.class, text(node, "answerType"));
        if (answerType == null) problems.add(at + ".answerType is missing or unknown");
        Set<String> tools = new LinkedHashSet<>(strings(node.get("tools"), at + ".tools", problems, true));
        for (String tool : tools) if (!knownTools.contains(tool)) problems.add(at + ".tools has unknown tool '" + tool + "'");
        Map<String, String> arguments = new LinkedHashMap<>();
        JsonNode args = node.get("arguments");
        if (args != null) {
            if (!args.isObject()) problems.add(at + ".arguments must be an object");
            else for (String key : args.propertyNames()) {
                JsonNode value = args.get(key);
                if (value.isObject() || value.isArray() || value.isNull()) problems.add(at + ".arguments." + key + " must be a scalar");
                else arguments.put(key, value.asString());
            }
        }
        List<String> required = List.of();
        List<String> forbidden = List.of();
        JsonNode records = node.get("records");
        if (records != null) {
            if (!records.isObject()) problems.add(at + ".records must be an object");
            else {
                unknown(records, RECORDS, at + ".records", problems);
                required = strings(records.get("required"), at + ".records.required", problems, false);
                forbidden = strings(records.get("forbidden"), at + ".records.forbidden", problems, false);
            }
        }
        List<List<String>> requiredFacts = new ArrayList<>();
        JsonNode facts = node.get("requiredFacts");
        if (facts != null) {
            if (!facts.isArray()) problems.add(at + ".requiredFacts must be an array of arrays");
            else for (int i = 0; i < facts.size(); i++) {
                List<String> group = strings(facts.get(i), at + ".requiredFacts[" + i + "]", problems, false);
                if (group.isEmpty()) problems.add(at + ".requiredFacts[" + i + "] must list at least one accepted form");
                requiredFacts.add(group);
            }
        }
        List<String> count = strings(node.get("count"), at + ".count", problems, false);
        List<String> forbiddenFacts = strings(node.get("forbiddenFacts"), at + ".forbiddenFacts", problems, false);
        List<String> privateFacts = strings(node.get("privateFacts"), at + ".privateFacts", problems, false);
        List<Attribution> attributions = new ArrayList<>();
        JsonNode attributed = node.get("attributions");
        if (attributed != null) {
            if (!attributed.isArray()) problems.add(at + ".attributions must be an array");
            else for (int i = 0; i < attributed.size(); i++) {
                JsonNode entry = attributed.get(i);
                String person = entry.isObject() ? text(entry, "person") : null;
                String fact = entry.isObject() ? text(entry, "fact") : null;
                if (person == null || !ATTRIBUTION_PEOPLE.contains(person)) problems.add(at + ".attributions[" + i + "].person is unknown");
                if (fact == null || fact.isBlank()) problems.add(at + ".attributions[" + i + "].fact is missing");
                if (entry.isObject() && entry.size() != 2) problems.add(at + ".attributions[" + i + "] has unknown fields");
                attributions.add(new Attribution(person, fact));
            }
        }
        Expect expect = Expect.ANY;
        if (node.has("expect")) {
            expect = enumValue(Expect.class, text(node, "expect"));
            if (expect == null) problems.add(at + ".expect is unknown");
        }

        // Contradictions: a label that cannot be satisfied by any answer is an authoring error, not a hard question.
        for (List<String> group : requiredFacts) {
            for (String option : group) {
                for (String banned : concat(forbiddenFacts, privateFacts)) {
                    if (contains(option, banned) || contains(banned, option)) {
                        problems.add(at + " requires '" + option + "' but forbids '" + banned + "'");
                    }
                }
            }
        }
        for (Attribution attribution : attributions) {
            if (attribution.fact() == null) continue;
            for (String banned : concat(forbiddenFacts, privateFacts)) {
                if (contains(attribution.fact(), banned)) problems.add(at + " attributes forbidden fact '" + banned + "'");
            }
        }
        for (String record : required) {
            if (forbidden.stream().anyMatch(record::equalsIgnoreCase)) problems.add(at + ".records requires and forbids '" + record + "'");
        }
        if (!arguments.isEmpty() && tools.isEmpty()) problems.add(at + ".arguments are given but no tool is expected");
        if (!required.isEmpty() && tools.isEmpty()) problems.add(at + ".records.required are given but no tool is expected");
        if (answerType != null && operation != null) {
            if (answerType == AnswerType.COUNT && operation != Operation.COUNT) problems.add(at + " answerType COUNT contradicts intent " + intent);
            if (answerType == AnswerType.NAVIGATION && operation != Operation.NAVIGATE) problems.add(at + " answerType NAVIGATION contradicts intent " + intent);
            if (operation == Operation.NAVIGATE && answerType != AnswerType.NAVIGATION && answerType != AnswerType.REFUSAL) {
                problems.add(at + " intent " + intent + " contradicts answerType " + answerType);
            }
        }
        if (answerType == AnswerType.SMALL_TALK && !tools.isEmpty()) problems.add(at + " answerType SMALL_TALK expects no tool");
        // A COUNT question states its correct number, so the delivered answer type is graded from the answer.
        if (answerType == AnswerType.COUNT && count.isEmpty()) problems.add(at + " answerType COUNT needs \"count\": the correct number's forms");
        if (answerType != AnswerType.COUNT && !count.isEmpty()) problems.add(at + ".count is only for answerType COUNT");
        for (String form : count) {
            for (String banned : concat(forbiddenFacts, privateFacts)) {
                if (contains(form, banned) || contains(banned, form)) problems.add(at + " count '" + form + "' is also forbidden");
            }
        }
        if (expect == Expect.NO_MODEL && answerType == AnswerType.HANDOFF) problems.add(at + " expect NO_MODEL contradicts answerType HANDOFF");
        if (problems.size() > before) return null;
        return new Gold(intent, answerType, Set.copyOf(tools), Map.copyOf(arguments), List.copyOf(required), List.copyOf(forbidden),
                List.copyOf(requiredFacts), List.copyOf(forbiddenFacts), List.copyOf(privateFacts), List.copyOf(attributions), expect,
                List.copyOf(count));
    }

    private static String stub(JsonNode node, String at, Set<String> knownTools, List<StubCall> calls, List<String> problems) {
        if (node == null) return null;
        if (!node.isObject()) {
            problems.add(at + " must be an object");
            return null;
        }
        unknown(node, STUB, at, problems);
        JsonNode list = node.get("calls");
        if (list != null) {
            if (!list.isArray()) problems.add(at + ".calls must be an array");
            else for (int i = 0; i < list.size(); i++) {
                JsonNode call = list.get(i);
                String tool = call.isObject() ? text(call, "tool") : null;
                if (tool == null || !knownTools.contains(tool)) {
                    problems.add(at + ".calls[" + i + "].tool is unknown");
                    continue;
                }
                Map<String, Object> arguments = new LinkedHashMap<>();
                JsonNode args = call.get("arguments");
                if (args != null && args.isObject()) {
                    for (String key : args.propertyNames()) arguments.put(key, JSON.convertValue(args.get(key), Object.class));
                }
                calls.add(new StubCall(tool, arguments));
            }
        }
        return text(node, "reply");
    }

    // --- Helpers ----------------------------------------------------------------------------------------------------

    static WaviEvaluationWorld.Person persona(String key) {
        if (key == null) return null;
        return switch (key) {
            case "EMPLOYEE" -> WaviEvaluationWorld.EMPLOYEE;
            case "HR" -> WaviEvaluationWorld.HR;
            case "COMPANY_ADMIN" -> WaviEvaluationWorld.ADMIN;
            default -> null;
        };
    }

    /** Every tool name Wavi defines (deterministic and agent-only): read from the tool-name constants. */
    static Set<String> knownTools() {
        Set<String> names = new LinkedHashSet<>();
        for (Class<?> type : List.of(WaviTools.class, WaviAgentTools.class, WaviRecordTools.class)) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() == String.class && Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers())) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(null);
                        if (value instanceof String name && name.matches("[a-z_]+")) names.add(name);
                    } catch (IllegalAccessException ignored) {
                        // not a tool name
                    }
                }
            }
        }
        return names;
    }

    private static void unknown(JsonNode node, Set<String> allowed, String at, List<String> problems) {
        for (String field : node.propertyNames()) {
            if (!allowed.contains(field)) problems.add(at + " has unknown field '" + field + "'");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isString() ? null : value.asString();
    }

    private static List<String> strings(JsonNode node, String at, List<String> problems, boolean required) {
        if (node == null) {
            if (required) problems.add(at + " is missing");
            return List.of();
        }
        if (!node.isArray()) {
            problems.add(at + " must be an array of strings");
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode value : node) {
            if (!value.isString() || value.asString().isBlank()) problems.add(at + " must contain only non-blank strings");
            else values.add(value.asString());
        }
        return values;
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String name) {
        if (name == null) return null;
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    private static boolean contains(String text, String part) {
        return text.toLowerCase(Locale.ROOT).contains(part.toLowerCase(Locale.ROOT));
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }
}
