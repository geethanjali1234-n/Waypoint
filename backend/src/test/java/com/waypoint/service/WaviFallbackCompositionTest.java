package com.waypoint.service;

import com.waypoint.service.WavySingleAiPathTest.ScriptedClaude;
import com.waypoint.service.WavySingleAiPathTest.Step;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When no answer can be verified, the user reads Waypoint's own records, so they must read as an answer: the records
 * the question was about, in words, once (manual testing, 24 Dec 2026: pipe-separated fields, the per-person hours of
 * a list of rejected timesheets instead of the timesheets, the same block twice from two pages of one search). A
 * partial answer never keeps a count that its shortened list contradicts ("5 resubmitted" above 3 rows).
 */
class WaviFallbackCompositionTest {

    private static final String REJECTED = """
            Timesheets you can see that match: 3; by status: REJECTED 3.
            REJECTED hours (hours recorded on rejected timesheets, each timesheet's own total; Hours Overview never counts rejected hours): 120 h. Every hour figure below is REJECTED hours measured this way.
            Per person:
            - Avery Cole: 40 h REJECTED (their Hours Overview over all statuses: 80 h = approved 80 h + submitted awaiting review 0 h), matching rows: 1 timesheet
            - Blake Patel: 40 h REJECTED (their Hours Overview over all statuses: 40 h = approved 40 h + submitted awaiting review 0 h), matching rows: 1 timesheet
            - Casey Lin: 40 h REJECTED (their Hours Overview over all statuses: 32 h = approved 32 h + submitted awaiting review 0 h), matching rows: 1 timesheet
            Records (newest first); a record whose "counted in Hours Overview" figure differs from its own hours supplies only that much to the totals above:
            - Avery Cole | 2026-11-30 to 2026-12-06 | REJECTED | 40 h | submitted 2026-12-06 | counted in Hours Overview: 0 h (rejected hours are not counted) | days after rejection: resubmitted - all 5 of its days were submitted again in the timesheet 2026-11-30 to 2026-12-06 which is APPROVED - that submission counts them in Hours Overview
            - Blake Patel | 2026-11-23 to 2026-11-29 | REJECTED | 40 h | submitted 2026-11-27 | counted in Hours Overview: 0 h (rejected hours are not counted) | days after rejection: not resubmitted - its days count 0 h in Hours Overview or the latest earlier approved entry for the same day until the person corrects and resubmits them
            - Casey Lin | 2026-11-16 to 2026-11-22 | REJECTED | 40 h | submitted 2026-11-20 | counted in Hours Overview: 0 h (rejected hours are not counted) | days after rejection: not resubmitted - its days count 0 h in Hours Overview or the latest earlier approved entry for the same day until the person corrects and resubmits them
            (Rows 1 to 3 of 3.)""";

    @Test
    void whenTheRecordsWereAskedForTheyAreListedNotTheFiguresAboveThemAndThePeopleAskedAboutComeFirst() {
        String brief = WaviAgentLoop.brief(REJECTED, 2_500, Set.of("blake patel", "casey lin"), true);
        List<String> rows = brief.lines().filter(line -> line.startsWith("- ")).toList();
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).startsWith("- Blake Patel | 2026-11-23 to 2026-11-29");
        assertThat(rows.get(1)).startsWith("- Casey Lin | 2026-11-16 to 2026-11-22");
        assertThat(rows.get(2)).startsWith("- Avery Cole | 2026-11-30 to 2026-12-06");
        assertThat(brief).doesNotContain("matching rows", "Rows 1 to 3").startsWith("Timesheets you can see that match: 3");
        // Without a request for the records, the result is shortened as before: its rows in their own order.
        String hours = WaviAgentLoop.brief(REJECTED, 2_500);
        assertThat(hours.lines().filter(line -> line.startsWith("- ")).findFirst().orElseThrow())
                .startsWith("- Avery Cole: 40 h rejected");
    }

    @Test
    void aRecordReadsAsWordsWithoutFieldSeparatorsOrTheNotesOnHowHoursOverviewCounts() {
        String brief = WaviAgentLoop.brief(REJECTED, 2_500, Set.of("blake patel"), true);
        List<String> readable = brief.lines().map(WaviAgentLoop::readable).toList();
        assertThat(readable).contains("rejected hours: 120 h.",
                "- Blake Patel: 2026-11-23 to 2026-11-29; rejected; 40 h; submitted 2026-11-27; days after rejection: not resubmitted",
                "- Avery Cole: 2026-11-30 to 2026-12-06; rejected; 40 h; submitted 2026-12-06; days after rejection: resubmitted - "
                        + "all 5 of its days were submitted again in the timesheet 2026-11-30 to 2026-12-06 which is approved");
        assertThat(String.join("\n", readable)).doesNotContain(" | ", "counted in Hours Overview", "corrects and resubmits");
        assertThat(WaviAgentLoop.readable("Payroll readiness | payroll month December 2026 | cutoff 2026-12-10 | cutoff passed 14 days ago."))
                .isEqualTo("Payroll readiness: payroll month December 2026; cutoff 2026-12-10; cutoff passed 14 days ago.");
        assertThat(WaviAgentLoop.readable("- Alex Morgan: 2 in total | rejected 2")).isEqualTo("- Alex Morgan: 2 in total; rejected 2");
        assertThat(WaviAgentLoop.readable("Timesheets you can see that match: 3; by status: rejected 3."))
                .isEqualTo("Timesheets you can see that match: 3; by status: rejected 3.");
    }

    @Test
    void aPartialAnswerSaysHowManyListedRecordsItLeftOutSoItsCountsStillAgree() {
        // The sentence and the first row are Waypoint's own figures; the second row is not, and the correction repeats
        // it. The number of rows left out is said, so nothing kept above the list is contradicted by it.
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_work_totals", Map.of()),
                Step.answer("3 submitted timesheets and 2 pending profile change requests are waiting in your organization.\n"
                        + "- 3 document requests need action\n- 9 offer letters need signing"));
        String answer = ask(world(WaviEvaluationWorld.ADMIN, claude), "what's waiting in my organization?");
        assertThat(answer).startsWith("3 submitted timesheets and 2 pending profile change requests are waiting")
                .contains("- 3 document requests need action")
                .doesNotContain("9 offer letters")
                .endsWith(WaviAgentLoop.rowsLeftOut(1));
        assertThat(WaviAgentLoop.rowsLeftOut(2)).startsWith("I left out 2 listed records because I couldn't confirm them");
    }

    @Test
    void theFallbackIsWrittenForAReaderAndSaysEachLineOnce() {
        // Two reads of the same records: the second adds nothing, and nothing is written with field separators.
        ScriptedClaude claude = new ScriptedClaude(Step.tool("get_work_totals", Map.of()), Step.tool("get_work_totals", Map.of()),
                Step.answer("You have 17 items waiting."));
        String answer = ask(world(WaviEvaluationWorld.ADMIN, claude), "how much is waiting for me?");
        assertThat(answer).startsWith(WaviAgentLoop.RECORDS_FALLBACK_INTRO).doesNotContain("17 items", " | ");
        List<String> lines = answer.lines().filter(line -> !line.isBlank()).toList();
        assertThat(lines).doesNotHaveDuplicates();
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ScriptedClaude claude) {
        var policyApproved = new WaviEvaluationWorld.Options();
        policyApproved.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, policyApproved);
        ExternalRecordProcessingAuthorization decision = (organization, role) -> WaviEvaluationWorld.ORG.equals(organization);
        world.service.useWavyAiAuthorization(decision);
        world.service.useAgentLoop(new WaviAgentLoop(CompliantModel.cite(claude), decision,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }
}
