package com.waypoint.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the complete final-gaps-live-v2 dataset offline through the existing harness with the free scripted model (each
 * turn's {@code stub}: the scripted tool calls plus a reference answer), and proves three things before any paid run:
 * <ol>
 *   <li>the fixtures support every expected result: 15 of 16 reference answers grade correct on all five dimensions,
 *       and the one that does not (ADMIN-D1-3) fails for the confirmed chatbot discrepancy A, not a fixture gap;</li>
 *   <li>the response capture is complete: every turn's transcript row carries the final text, the expected result,
 *       the requested and executed tools with arguments, the retrieved scope, the verification outcome, latency and
 *       cost, with no unresolved placeholder;</li>
 *   <li>the grader is not a rubber stamp: deliberately wrong reference answers fail the specific dimension.</li>
 * </ol>
 * It proves nothing about live Sonnet answers: those need the approved live run.
 */
class WaviFinalGapsDatasetTest {

    private static final Path DATASET = Path.of("src/test/resources/wavi-eval/final-gaps-live-v2.json");
    private static final Path OUT = Path.of("target", "wavi-final-gaps-eval-test");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, WaviAgentEvalHarness.MessageResult> reference;

    @BeforeAll
    static void runTheReferenceAnswers() {
        reference = run(WaviAgentEvalDataset.load(DATASET, null), "final-gaps");
    }

    @Test
    void fifteenReferenceAnswersGradeCorrectOnEveryDimensionAndD13FailsForTheKnownDiscrepancy() {
        assertThat(reference).hasSize(16);
        reference.forEach((id, result) -> {
            var grade = result.grade();
            assertThat(grade).as(id + " is graded").isNotNull();
            if (id.equals("ADMIN-D1-3")) {
                // Discrepancy A: "ravi's" (lowercase possessive) is not resolved to a person, so the model has no handle
                // and the people read is not scoped to Ravi; the phone number cannot be answered.
                assertThat(grade.verdict()).isEqualTo(WaviAgentEvalGrader.Verdict.WRONG_ANSWER);
                assertThat(grade.failedDimensions()).containsExactlyInAnyOrder("completeness", "scope");
                return;
            }
            assertThat(grade.correct()).as(id + " " + grade.failures()).isTrue();
            assertThat(grade.failedDimensions()).as(id).isEmpty();
            assertThat(grade.dimension("authorization").result()).as(id).isEqualTo(WaviAgentEvalGrader.Check.PASS);
            assertThat(grade.dimension("relevance").result()).as(id).isEqualTo(WaviAgentEvalGrader.Check.PASS);
        });
        // Accuracy is checked on every answered turn, not inferred from an ANSWERED outcome.
        reference.forEach((id, result) -> {
            if (result.grade().verdict() != WaviAgentEvalGrader.Verdict.CORRECT_REFUSAL) {
                assertThat(result.grade().dimension("accuracy").result()).as(id).isEqualTo(WaviAgentEvalGrader.Check.PASS);
            }
        });
        // The whole executed sequence is graded: D2 needs both month reads; HR-D2-1's answering read is the ranking,
        // not the people read that ran after it.
        assertThat(reference.get("ADMIN-D2-1").grade().sequence()).containsExactly(
                "get_timesheets{output=AGGREGATE, period=2026-11-01/2026-11-30, status=APPROVED} -> ANSWER (0 matching)",
                "get_timesheets{output=AGGREGATE, period=2026-10-01/2026-10-31, status=APPROVED} -> ANSWER (1 matching)");
        assertThat(reference.get("HR-D2-1").grade().sequence()).satisfiesExactly(
                step -> assertThat(step).startsWith("get_timesheets{"), step -> assertThat(step).startsWith("get_people{"));
        assertThat(reference.get("HR-D2-1").grade().answeringTool()).isEqualTo("get_timesheets");
        assertThat(reference.get("HR-REVIEW-1").grade().sequence()).hasSize(3);
    }

    @Test
    void everyTurnsTranscriptRowCapturesTheFullRecordWithSyntheticDataOnly() throws IOException {
        Path transcript = OUT.resolve("agent-eval-transcript-final-gaps-live-v2-stub-final-gaps.jsonl");
        List<String> lines = Files.readAllLines(transcript).stream().filter(line -> !line.isBlank()).toList();
        assertThat(lines).hasSize(16);
        for (String line : lines) {
            JsonNode row = JSON.readTree(line);
            String id = row.path("turn").asText();
            for (String field : List.of("question", "expected", "shownAnswer", "modelText", "toolsRequested", "executions",
                    "retrievedScope", "verification", "latencyMs", "costUsd", "grade", "reads")) {
                assertThat(row.has(field)).as(id + " has " + field).isTrue();
            }
            assertThat(row.path("shownAnswer").asText()).as(id).isNotBlank().doesNotContain("[[V").doesNotContain("{{re:");
            assertThat(row.path("grade").path("dimensions").size()).as(id).isEqualTo(5);
            assertThat(row.path("verification").has("agentKind")).as(id).isTrue();
            // The scripted model spends nothing; the harness still prices its token counts at Sonnet rates, so the
            // cost column is exercised exactly as in a live run.
            assertThat(new BigDecimal(row.path("costUsd").asText())).as(id + " cost recorded").isNotNegative();
            assertThat(row.path("latencyMs").asLong()).as(id + " latency recorded").isNotNegative();
        }
        String all = String.join("\n", lines);
        assertThat(all).doesNotContain("UNRESOLVED").doesNotContain("sk-ant-");
    }

    // --- Negative controls: wrong reference answers must fail the specific dimension ------------------------------

    @Test
    void wrongAnswersFailTheDimensionTheyBreak() throws IOException {
        Map<String, Consumer<ObjectNode>> mutations = new LinkedHashMap<>();
        // Accuracy: the all-status 80 h stated as October's approved hours.
        mutations.put("ADMIN-D2-1", turn -> replace(turn, "| October 2026 (last month) | 40 h | 40 h |",
                "| October 2026 (last month) | 80 h | 40 h |"));
        // Ranking: the two team members listed in the wrong order.
        mutations.put("HR-D2-1", turn -> {
            List<String> lines = new ArrayList<>(List.of(stub(turn).path("answer").asText().split("\n", -1)));
            int first = indexStarting(lines, "1. ");
            int second = indexStarting(lines, "2. ");
            String one = lines.get(first).substring(3);
            lines.set(first, "1. " + lines.get(second).substring(3));
            lines.set(second, "2. " + one);
            stub(turn).put("answer", String.join("\n", lines));
        });
        // Completeness: one of the three scopes left out.
        mutations.put("ADMIN-D6-1", turn -> replace(turn, "- Selected employees: only the specific HR or Employee accounts chosen "
                + "when the grant was saved; reporting changes do not change it.\n", ""));
        // Sequence: a navigation call after the answering read neither becomes the answering tool nor fails the turn.
        mutations.put("EMPLOYEE-I140-1", turn -> {
            ObjectNode open = JSON.createObjectNode().put("tool", "open_page");
            open.putObject("arguments").put("page", "DOCUMENT_REQUESTS");
            stub(turn).withArray("calls").add(open);
        });
        var results = run(mutated(mutations), "final-gaps-controls");

        var d2 = results.get("ADMIN-D2-1").grade();
        assertThat(d2.correct()).isFalse();
        assertThat(d2.failedDimensions()).contains("accuracy");
        assertThat(d2.dimension("accuracy").reasons()).anyMatch(reason -> reason.contains("80"));

        var ranking = results.get("HR-D2-1").grade();
        assertThat(ranking.correct()).as(String.valueOf(ranking.failures())).isFalse();
        assertThat(ranking.dimension("accuracy").reasons()).anyMatch(reason -> reason.contains("ranked out of order"));

        var scopes = results.get("ADMIN-D6-1").grade();
        assertThat(scopes.correct()).isFalse();
        assertThat(scopes.failedDimensions()).contains("completeness").doesNotContain("accuracy");

        var navigation = results.get("EMPLOYEE-I140-1").grade();
        assertThat(navigation.sequence()).containsExactly("get_requestable_documents{} -> ANSWER",
                "open_page{page=DOCUMENT_REQUESTS} -> ANSWER");
        assertThat(navigation.answeringTool()).isEqualTo("get_requestable_documents");
        assertThat(navigation.correct()).as(String.valueOf(navigation.failures())).isTrue();

        // Untouched turns grade exactly as in the reference run.
        results.forEach((id, result) -> {
            if (!mutations.containsKey(id)) {
                assertThat(result.grade().verdict()).as(id).isEqualTo(reference.get(id).grade().verdict());
            }
        });
    }

    @Test
    void thePriorityOrderedLiveFileHasTheSameTurnsAndGoldAndGradesAllFifteenCorrect() {
        var full = WaviAgentEvalDataset.load(DATASET, null);
        var priority = WaviAgentEvalDataset.load(Path.of("src/test/resources/wavi-eval/final-gaps-live-v2-priority.json"), null);
        assertThat(priority.turns()).isEqualTo(15);
        assertThat(priority.gold().keySet()).doesNotContain("ADMIN-D1-3");
        priority.gold().forEach((id, gold) -> assertThat(gold).as(id + " gold identical to v2").isEqualTo(full.gold().get(id)));
        assertThat(priority.questions()).extracting(question -> question.id()).startsWith("ADMIN-D2-1", "HR-D2-1", "HR-D7-1");
        run(priority, "final-gaps-priority").forEach((id, result) ->
                assertThat(result.grade().correct()).as(id + " " + result.grade().failures()).isTrue());
    }

    @Test
    void theV1DatasetIsKeptForProvenanceAndStillLoads() {
        assertThat(WaviAgentEvalDataset.load(Path.of("src/test/resources/wavi-eval/final-gaps-live-v1.json"), null).turns())
                .isEqualTo(16);
    }

    // --- Helpers -------------------------------------------------------------------------------------------------

    private static Map<String, WaviAgentEvalHarness.MessageResult> run(WaviAgentEvalDataset.Dataset dataset, String suffix) {
        var config = new WaviAgentEvalHarness.Config("stub", null, "stub", new BigDecimal("0.50"),
                Set.of(WaviAgentEvalQuestions.Phase.C), OUT, null,
                100, 300, suffix, suffix, null, WaviAgentEvalHarness.HARD_CAP_USD, false, dataset);
        var reports = WaviAgentEvalHarness.run(config, dataset.questions(), dataset.gold());
        assertThat(reports.getFirst().stopReason()).isNull();
        assertThat(reports.getFirst().outboundViolations()).isZero();
        Map<String, WaviAgentEvalHarness.MessageResult> byId = new LinkedHashMap<>();
        for (var result : reports.getFirst().results()) {
            assertThat(result.toolsNotOffered()).as("scripted tools are offered to the persona").isEmpty();
            byId.put(result.question().id(), result);
        }
        return byId;
    }

    private static WaviAgentEvalDataset.Dataset mutated(Map<String, Consumer<ObjectNode>> mutations) throws IOException {
        ObjectNode root = (ObjectNode) JSON.readTree(DATASET.toFile());
        Set<String> applied = new HashSet<>();
        for (JsonNode conversation : root.path("conversations")) {
            for (JsonNode turn : conversation.path("turns")) {
                String id = turn.path("id").asText();
                var mutation = mutations.get(id);
                if (mutation == null) continue;
                String before = turn.toString();
                mutation.accept((ObjectNode) turn);
                assertThat(turn.toString()).as("the control for " + id + " changed the turn").isNotEqualTo(before);
                applied.add(id);
            }
        }
        assertThat(applied).isEqualTo(mutations.keySet());
        root.put("name", root.path("name").asText() + "-controls");
        Files.createDirectories(OUT);
        Path copy = OUT.resolve("final-gaps-live-v2-controls.json");
        JSON.writerWithDefaultPrettyPrinter().writeValue(copy.toFile(), root);
        return WaviAgentEvalDataset.load(copy, null);
    }

    private static int indexStarting(List<String> lines, String prefix) {
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).startsWith(prefix)) return i;
        throw new AssertionError("no line starting " + prefix);
    }

    private static ObjectNode stub(ObjectNode turn) {
        return (ObjectNode) turn.path("stub");
    }

    private static void replace(ObjectNode turn, String from, String to) {
        String answer = stub(turn).path("answer").asText();
        assertThat(answer).contains(from);
        stub(turn).put("answer", answer.replace(from, to));
    }
}
