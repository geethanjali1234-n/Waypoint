package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrEmployeeHoursReportResponse;
import com.waypoint.dto.myhr.MyHrTimesheetEntryRow;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.waypoint.service.WaviConsolidatedRegressionTest.say;
import static com.waypoint.service.WaviConsolidatedRegressionTest.use;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OFFLINE regression tests for the remaining capability gaps: recorded compensation (Company Admin only), the Reports
 * page's Employee Hours report, server-side aggregation without record rows, mixed permitted/restricted knowledge-base
 * passages, notification titles as private values, and build integrity (no class compiled with errors).
 */
class WaviRemainingCapabilitiesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);
    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;

    private static WaviTool tool(WaviRecordTools.Sources sources, String name) {
        return WaviRecordTools.catalog(sources).stream().filter(candidate -> candidate.name().equals(name)).findFirst()
                .orElseThrow();
    }

    private static WaviToolResult run(WaviTool tool, VerifiedMyHrActor actor, Map<String, Object> input,
                                      WaviPersonHandles.Person person) {
        var validation = tool.schema().validate(input, TODAY);
        assertThat(validation.problem()).isNull();
        return tool.execute(actor, validation.arguments(), new WaviTool.Context(TODAY, "", person));
    }

    private static VerifiedMyHrActor actor(WaviEvaluationWorld.Person role) {
        return new WaviEvaluationWorld(role, new WaviEvaluationWorld.Options()).actor;
    }

    // ===== Recorded compensation ========================================================================================

    @Test
    void companyAdminsSeeRecordedHourlyRatesAsValuesWaypointFillsInAndNothingIsEstimated() {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.recordedCompensation(any())).thenReturn(List.of(
                new WavyRecordReader.RecordedCompensation("u-1", "E-001", "Asha Rao", new BigDecimal("42.50")),
                new WavyRecordReader.RecordedCompensation("u-2", "E-002", "Ravi Teja", new BigDecimal("37.50")),
                new WavyRecordReader.RecordedCompensation("u-3", "E-003", "Lee Park", null)));
        WaviTool compensation = tool(sources, WaviRecordTools.GET_COMPENSATION);
        String text = run(compensation, actor(WaviEvaluationWorld.ADMIN), Map.of(), null).text();

        assertThat(text).contains("3 profiles, 2 with a recorded hourly rate")
                .contains(WaviDataMinimizer.privateValue("42.5")).contains(WaviDataMinimizer.privateValue("40"))
                .contains("hourly rate not recorded").contains("No payroll payments or estimated earnings are recorded");
        // What leaves for the model has no rate and no average.
        String shared = WaviDataMinimizer.withValuePlaceholders(text, new HashMap<>());
        assertThat(shared).doesNotContain("42.5").doesNotContain("37.5").doesNotContain("40");
        // Company Admin only: HR and Employee never get the tool, whatever Delegated Access they hold.
        assertThat(compensation.allowedRoles()).containsExactly(UserRole.COMPANY_ADMIN);
        assertThat(WaviExternalDisclosure.classify(WaviRecordTools.GET_COMPENSATION, Map.of(), UserRole.COMPANY_ADMIN))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
    }

    @Test
    void compensationNarrowedToOnePersonListsOnlyThem() {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.recordedCompensation(any())).thenReturn(List.of(
                new WavyRecordReader.RecordedCompensation("u-1", "E-001", "Asha Rao", new BigDecimal("42.50")),
                new WavyRecordReader.RecordedCompensation("u-2", "E-002", "Ravi Teja", new BigDecimal("37.50"))));
        String text = run(tool(sources, WaviRecordTools.GET_COMPENSATION), actor(WaviEvaluationWorld.ADMIN), Map.of(),
                new WaviPersonHandles.Person("u-2", "Ravi Teja")).text();
        assertThat(text).contains("1 profile, 1 with a recorded hourly rate")
                .contains(WaviDataMinimizer.privateValue("37.5")).doesNotContain("42.5");
    }

    @Test
    void theRecordedCompensationServiceRequiresACompanyAdmin() throws Exception {
        var method = WavyRecordReader.class.getMethod("recordedCompensation", String.class);
        assertThat(method.getReturnType()).isEqualTo(List.class);
        // The authorization is the service's own role check (Company Admin only, no delegated grant); see its source.
        String source = Files.readString(Path.of("src/main/java/com/waypoint/service/WavyRecordReader.java"));
        int start = source.indexOf("public List<RecordedCompensation> recordedCompensation(");
        assertThat(source.substring(start, start + 300)).contains("Set.of(UserRole.COMPANY_ADMIN), false");
    }

    // ===== Employee Hours report ========================================================================================

    @Test
    void theEmployeeHoursReportStatesItsOwnDefinitionAndCountsOnlyWhatTheReportCounts() {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.employeeHoursReport(any(), eq("E-002"), eq(LocalDate.of(2026, 11, 1)), eq(LocalDate.of(2026, 11, 30))))
                .thenReturn(new MyHrEmployeeHoursReportResponse("E-002", "Ravi Teja", LocalDate.of(2026, 11, 1),
                        LocalDate.of(2026, 11, 30), new BigDecimal("80"), List.of(
                        new MyHrTimesheetEntryRow(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8),
                                new BigDecimal("40"), TimesheetStatus.APPROVED, true),
                        new MyHrTimesheetEntryRow(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 15),
                                new BigDecimal("40"), TimesheetStatus.SUBMITTED, true),
                        new MyHrTimesheetEntryRow(LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 22),
                                new BigDecimal("12"), TimesheetStatus.DRAFT, false))));
        WaviTool report = tool(sources, WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT);
        String text = run(report, actor(WaviEvaluationWorld.HR), Map.of("period", "2026-11-01/2026-11-30"),
                new WaviPersonHandles.Person("u-2", "Ravi Teja", "E-002", null)).text();
        assertThat(text).contains("report total hours").contains("80").contains("not Hours Overview")
                .contains("| counted").contains("| not counted");
        assertThat(report.allowedRoles()).containsExactlyInAnyOrder(UserRole.HR, UserRole.COMPANY_ADMIN);

        // Without a person, Wavy asks whose report is meant rather than guessing.
        WaviToolResult unnamed = run(report, actor(WaviEvaluationWorld.HR), Map.of("period", "2026-11-01/2026-11-30"), null);
        assertThat(unnamed.text()).contains("Whose Employee Hours report");
    }

    // ===== Aggregation over the complete authorized population =========================================================

    private static String toolResultFor(Map<String, Object> input) {
        WaviConsolidatedRegressionTest.Script model = new WaviConsolidatedRegressionTest.Script(call -> call == 1
                ? use("t1", WaviRecordTools.GET_TIMESHEETS, input) : say("Done."));
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), ALLOW,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        world.service.chat(world.actor, "how many hours did my team log?", List.of(), StampedHistory.SESSION);
        assertThat(model.requests).hasSizeGreaterThanOrEqualTo(2);
        return String.valueOf(model.requests.get(1));
    }

    @Test
    void aggregateOutputComputesOverEveryMatchingRecordAndListsNoRows() {
        String result = toolResultFor(Map.of("output", "AGGREGATE"));
        assertThat(result).contains("Individual records are not listed (aggregate output)").doesNotContain("Per person:");
    }

    @Test
    void aRankingNamesTheTopPeopleButIsComputedOverAllOfThem() {
        String result = toolResultFor(Map.of("output", "AGGREGATE", "rank", "TOP", "limit", 1));
        assertThat(result).contains("Ranking, TOP 1 of").contains("computed over all of them");
    }

    // ===== Knowledge base: mixed permitted and restricted passages ======================================================

    @Test
    void aRestrictedPassageIsAnnouncedButNeverSentWhileThePermittedOneIs() {
        WaviConsolidatedRegressionTest.Script model = new WaviConsolidatedRegressionTest.Script(call -> call == 1
                ? use("p1", WaviTools.POLICY_QUESTION, Map.of("query", "severance and annual leave"))
                : say("Done."));
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(model), ALLOW,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        world.service.chat(world.actor, "what do severance and annual leave look like?", List.of(), StampedHistory.SESSION);
        String sent = String.valueOf(model.requests.get(1));
        assertThat(sent).contains("Annual Leave Policy").contains("RESTRICTED: 1 other matching approved passage")
                .doesNotContain("capped at 26 weeks").doesNotContain("2 weeks of base pay");
    }

    // ===== Build integrity ==============================================================================================

    /** A class an IDE compiled with errors throws "Unresolved compilation" at runtime; it must never pass as built. */
    @Test
    void noCompiledClassContainsAnUnresolvedCompilationProblem() throws Exception {
        String marker = String.join(" ", List.of("Unresolved", "compilation")); // never a constant in this class file
        for (Path root : List.of(Path.of("target", "classes"), Path.of("target", "test-classes"))) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> classes = Files.walk(root)) {
                List<Path> broken = classes.filter(path -> path.toString().endsWith(".class")).filter(path -> {
                    try {
                        return new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1)
                                .contains(marker);
                    } catch (java.io.IOException unreadable) {
                        return true;
                    }
                }).toList();
                assertThat(broken).as("classes compiled with errors under " + root).isEmpty();
            }
        }
    }
}
