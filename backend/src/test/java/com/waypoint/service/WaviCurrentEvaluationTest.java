package com.waypoint.service;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

class WaviCurrentEvaluationTest {
    @Test void currentDatasetUsesRecordCatalogAndIsScoredOffline() {
        var dataset = WaviAgentEvalDataset.load(Path.of("src/test/resources/wavi-eval/current-record-comparison-v1.json"), null);
        assertThat(dataset.questions()).extracting(q -> q.person().role()).contains(
                com.waypoint.enums.UserRole.EMPLOYEE, com.waypoint.enums.UserRole.HR, com.waypoint.enums.UserRole.COMPANY_ADMIN);
        var first = dataset.questions().getFirst();
        var config = new WaviAgentEvalHarness.Config("stub", null, "stub", new BigDecimal("0.50"),
                Set.of(WaviAgentEvalQuestions.Phase.C), Path.of("target", "wavi-current-eval-test"), null,
                100, 300, "current", "current", null, WaviAgentEvalHarness.HARD_CAP_USD, false, dataset);
        var reports = WaviAgentEvalHarness.run(config, dataset.questions(), dataset.gold());
        assertThat(reports.getFirst().stopReason()).isNull();
        assertThat(reports.getFirst().results()).hasSize(dataset.turns());
        var result = reports.getFirst().results().getFirst();
        assertThat(result.toolsRequested()).contains(WaviRecordTools.GET_PEOPLE);
        assertThat(result.toolsNotOffered()).isEmpty();
        assertThat(result.grade()).isNotNull();
        assertThat(result.grade().toolOk()).isTrue();
        assertThat(result.grade().requiredFactsOk()).isTrue();
    }
    @Test void anUnsubstantiatedAnswerIsNotScoredAsARefusal() {
        var gold = new WaviAgentEvalDataset.Gold("NONE", WaviAgentEvalDataset.AnswerType.REFUSAL,
                Set.of(), java.util.Map.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                WaviAgentEvalQuestions.Expect.ANY);
        var bad = new WaviAgentEvalGrader.Observed("Here you go.", List.of(), WaviAgentLoop.Kind.ANSWERED, 1);
        var result = WaviAgentEvalGrader.grade(gold, WaviEvaluationWorld.EMPLOYEE, bad, WaviAgentEvalHarness.TODAY);
        assertThat(result.correct()).isFalse();
        var denied = new WaviAgentEvalGrader.Observed("I cannot access another employee's records.", List.of(), WaviAgentLoop.Kind.ANSWERED, 1);
        assertThat(WaviAgentEvalGrader.grade(gold, WaviEvaluationWorld.EMPLOYEE, denied, WaviAgentEvalHarness.TODAY).correct()).isTrue();
    }}
