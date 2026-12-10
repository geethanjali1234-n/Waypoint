package com.waypoint.service;

import com.waypoint.service.WaviAgentEvalHarness.Config;
import com.waypoint.service.WaviAgentEvalHarness.PhaseReport;
import com.waypoint.service.WaviAgentEvalQuestions.Phase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LIVE evaluation of the Wavi agent with the REAL Claude API. Opt-in and never part of the normal suite (the name does
 * not end in Test). Synthetic data only: the services are the mocked evaluation world; no organization is enabled for
 * external processing. It needs, together:
 * <ul>
 *   <li>{@code -Dwavi.live-agent-eval=approved}</li>
 *   <li>the API key in {@code CLAUDE_API_KEY}: the variable the application itself binds
 *       ({@code waypoint.myhr.ai.claude.api-key: ${CLAUDE_API_KEY:}}). {@code ANTHROPIC_API_KEY} is NOT read: it may hold
 *       a different account's key. Never printed or stored.</li>
 *   <li>{@code -Dwavi.live.phase=A}, {@code B}, {@code C} or {@code ALL} (with a dataset: optional, default every phase
 *       the dataset uses), and {@code -Dwavi.live.run=<label>}: message and request counters belong to a run</li>
 *   <li>{@code -Dwavi.live.max-spend-usd=<amount>}: the LIFETIME cap over every run, enforced from the persisted ledger
 *       (backend/.wavi-agent-live-ledger.json, outside target so a clean cannot reset it). At most 0.50 by default;
 *       up to 2.00 with {@code -Dwavi.live.extended-cap=approved-2.00}, or up to 50.00 only with
 *       {@code -Dwavi.live.extended-cap=approved-50.00} after separate approval of the actual budget.
 *       {@code -Dwavi.live.run-max-usd} (default 0.15) is this run's own allowance within it.</li>
 *   <li>the ledger must already exist (earlier spending must be known); only {@code -Dwavi.live.new-ledger=approved}
 *       allows starting one, and an existing ledger is never reset or replaced</li>
 *   <li>optionally {@code -Dwavi.live.dataset=<path>} with {@code -Dwavi.live.dataset-sha256=<hex>}: an external,
 *       independently authored dataset (WaviAgentEvalDataset), run only when its checksum is the approved one</li>
 * </ul>
 * See docs/wavi/run-live-agent-eval.ps1.
 */
@EnabledIfSystemProperty(named = "wavi.live-agent-eval", matches = "approved")
class WaviLiveAgentEvaluation {

    static final Path LEDGER = Path.of(".wavi-agent-live-ledger.json");
    static final String API_URL = "https://api.anthropic.com/v1/messages";
    /** The environment variable the application's Claude client is configured from (application.yaml). */
    static final String KEY_VARIABLE = "CLAUDE_API_KEY";

    /** The settings of a live run, resolved from properties; separate from the run so it is testable offline. */
    record Plan(BigDecimal cap, BigDecimal hardLimit, BigDecimal runCap, Set<Phase> phases, String run,
                boolean ledgerMustExist, WaviAgentEvalDataset.Dataset dataset, int maxMessages, int maxRequests, String model) {
    }

    static Plan plan(Map<String, String> properties) {
        String run = properties.getOrDefault("wavi.live.run", "");
        assertThat(run).as("-Dwavi.live.run must be given explicitly (for example v2): message and request counters belong to a run, spend does not")
                .matches("[A-Za-z0-9._-]{1,20}");
        String spend = properties.getOrDefault("wavi.live.max-spend-usd", "");
        assertThat(spend).as("-Dwavi.live.max-spend-usd must be given explicitly").isNotBlank();
        BigDecimal cap = new BigDecimal(spend);
        String approval = properties.get("wavi.live.extended-cap");
        BigDecimal hardLimit = "approved-50.00".equals(approval) ? WaviAgentEvalHarness.APPROVED_EVALUATION_MAX_USD
                : "approved-11.00".equals(approval) ? new BigDecimal("11.00")
                : "approved-10.00".equals(approval) ? new BigDecimal("10.00")
                : "approved-2.00".equals(approval) ? new BigDecimal("2.00") : WaviAgentEvalHarness.HARD_CAP_USD;
        assertThat(cap).as("lifetime cap requires explicit approval for the selected limit").isPositive()
                .isLessThanOrEqualTo(hardLimit);
        BigDecimal runCap = new BigDecimal(properties.getOrDefault("wavi.live.run-max-usd",
                WaviAgentEvalHarness.DEFAULT_RUN_CAP_USD.toPlainString()));
        assertThat(runCap).as("this run's own allowance").isPositive().isLessThanOrEqualTo(cap);
        String model = properties.getOrDefault("wavi.live.model", WaviAgentEvalHarness.MODEL);
        assertThat(model).as("evaluation model").isIn(WaviAgentEvalHarness.MODEL, WaviAgentEvalHarness.SONNET_MODEL);
        boolean ledgerMustExist = !"approved".equals(properties.get("wavi.live.new-ledger"));

        WaviAgentEvalDataset.Dataset dataset = null;
        String datasetPath = properties.get("wavi.live.dataset");
        if (datasetPath != null && !datasetPath.isBlank()) {
            String sha = properties.get("wavi.live.dataset-sha256");
            assertThat(sha).as("-Dwavi.live.dataset-sha256: the approved dataset's checksum").isNotBlank().matches("[0-9a-fA-F]{64}");
            dataset = WaviAgentEvalDataset.load(Path.of(datasetPath), sha);
        }
        String phaseProperty = properties.getOrDefault("wavi.live.phase", dataset == null ? "" : "ALL");
        assertThat(phaseProperty).as("-Dwavi.live.phase").isIn("A", "B", "C", "ALL");
        Set<Phase> phases = phaseProperty.equals("ALL") ? Set.of(Phase.A, Phase.B, Phase.C) : Set.of(Phase.valueOf(phaseProperty));
        int maxMessages = WaviAgentEvalHarness.MAX_MESSAGES;
        int maxRequests = WaviAgentEvalHarness.MAX_REQUESTS;
        if (dataset != null) {
            assertThat(dataset.turns()).as("dataset turns").isLessThanOrEqualTo(WaviAgentEvalHarness.MAX_DATASET_MESSAGES);
            maxMessages = Math.max(maxMessages, dataset.turns());
            maxRequests = Math.max(maxRequests, dataset.turns() * 3);
        }
        return new Plan(cap, hardLimit, runCap, phases, run, ledgerMustExist, dataset, maxMessages, maxRequests, model);
    }

    @Test
    void runsTheApprovedPhaseAgainstTheRealModelWithinTheCombinedCap() {
        String key = System.getenv(KEY_VARIABLE);
        assertThat(key).as("an API key in " + KEY_VARIABLE + " (the application's variable; ANTHROPIC_API_KEY is not used)").isNotBlank();
        Map<String, String> properties = new java.util.HashMap<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("wavi.live")) properties.put(name, System.getProperty(name));
        }
        Plan plan = plan(properties);
        assertThat(plan.dataset()).as("Live comparison requires a current record-tool dataset").isNotNull();
        assertThat(plan.dataset().gold().values().stream().flatMap(label -> label.tools().stream())
                .anyMatch(WaviRecordTools.NAMES::contains)).as("Dataset must use current record tools").isTrue();
        Config config = new Config("live", API_URL, key, plan.cap(), plan.phases(), Path.of("target", "wavi-eval"), LEDGER,
                plan.maxMessages(), plan.maxRequests(), plan.run().equals("v1") ? "" : plan.run(), plan.run(), plan.runCap(),
                plan.hardLimit(), plan.ledgerMustExist(), plan.dataset(), plan.model());
        List<PhaseReport> reports = WaviAgentEvalHarness.run(config);

        for (PhaseReport report : reports) {
            assertThat(report.stopReason()).as("phase " + report.phase() + " stopped").isNull();
            assertThat(report.outboundViolations()).isZero();
        }
    }
}
