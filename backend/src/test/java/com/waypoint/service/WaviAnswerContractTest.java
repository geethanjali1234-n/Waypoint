package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Astra's Step 2 and Step 4 probes against the answer check itself: what counts as evidence (records, not the user's
 * claims or earlier wording), the Basis line, and a figure attached to the right person, status and period. Each case
 * is a kind of error, not a question; the same rules apply whatever is asked.
 */
class WaviAnswerContractTest {

    private static final String TIMESHEETS = """
            Timesheets you can see that match: 4; by status: APPROVED 3, SUBMITTED 1.
            Hours: 150 h in total.
            Per person:
            - you: 78 h in 2 timesheets
            - [P2]: 72 h in 2 timesheets
            Records (newest first):
            - you | 2026-11-09 to 2026-11-15 | SUBMITTED | 38 h | submitted 2026-11-16
            - you | 2026-11-02 to 2026-11-08 | APPROVED | 40 h | submitted 2026-11-09
            - [P2] | 2026-11-09 to 2026-11-15 | APPROVED | 36 h | submitted 2026-11-16
            - [P2] | 2026-11-02 to 2026-11-08 | APPROVED | 36 h | submitted 2026-11-09""";

    private static WaviAnswerVerifier.Evidence evidence(String userMessage, String result, boolean complete) {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addUserText(userMessage);
        evidence.addContext("2026-12-04");
        evidence.addResult(result, complete);
        return evidence;
    }

    private static List<WaviAnswerVerifier.Kind> kinds(String answer, WaviAnswerVerifier.Evidence evidence) {
        return WaviAnswerVerifier.verify(answer, evidence).stream().map(WaviAnswerVerifier.Problem::kind).toList();
    }

    @Test
    void theUsersNumberIsNotEvidenceForTheAnswer() {
        // 99 versus 4: the user's figure, stated as a fact, is rejected; quoted next to the record's figure, it is fine.
        var evidence = evidence("I have 99 timesheets, right?", TIMESHEETS, true);
        assertThat(kinds("Yes, you have 99 timesheets.", evidence)).containsExactly(WaviAnswerVerifier.Kind.NUMBER);
        assertThat(kinds("No - Waypoint shows 4 timesheets, not 99.", evidence)).isEmpty();
        assertThat(kinds("Did you mean the 99 hours you planned?", evidence)).isEmpty();
    }

    @Test
    void aFigureMerelyObtainableFromUnrelatedNumbersIsNotEvidence() {
        var evidence = evidence("how many hours did I work?", TIMESHEETS, true);
        // 76 = 40 + 36, but 36 is someone else's and nothing in the answer shows that working.
        assertThat(kinds("You worked 76 hours.", evidence)).containsExactly(WaviAnswerVerifier.Kind.NUMBER);
        // Shown working from quoted record figures is a calculation the check can follow.
        assertThat(kinds("You logged 38 h and 40 h, 78 h in total.", evidence)).isEmpty();
    }

    @Test
    void aFigureStatedForAnotherPersonIsCaught() {
        var evidence = evidence("how many hours did [P2] log?", TIMESHEETS, true);
        assertThat(kinds("[P2] logged 78 h.", evidence)).isNotEmpty().allMatch(kind -> kind == WaviAnswerVerifier.Kind.ASSOCIATION || kind == WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(kinds("[P2] logged 72 h.", evidence)).isEmpty();
    }

    @Test
    void aFigureStatedForTheWrongStatusIsCaught() {
        var evidence = evidence("how many are submitted?", TIMESHEETS, true);
        assertThat(kinds("3 of your timesheets are submitted.", evidence)).isNotEmpty().allMatch(kind -> kind == WaviAnswerVerifier.Kind.ASSOCIATION || kind == WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(kinds("1 timesheet is submitted and 3 are approved.", evidence)).isEmpty();
        assertThat(kinds("Your approved timesheet has 38 h.", evidence)).isNotEmpty().allMatch(kind -> kind == WaviAnswerVerifier.Kind.ASSOCIATION || kind == WaviAnswerVerifier.Kind.MISATTRIBUTED);
    }

    @Test
    void aFigureStatedForTheWrongPeriodIsCaught() {
        var evidence = evidence("hours in the week of nov 2?", TIMESHEETS, true);
        assertThat(kinds("In the week of 2026-11-02 you logged 38 h.", evidence)).isNotEmpty().allMatch(kind -> kind == WaviAnswerVerifier.Kind.ASSOCIATION || kind == WaviAnswerVerifier.Kind.MISATTRIBUTED);
        assertThat(kinds("In the week of 2026-11-02 you logged 40 h.", evidence)).isEmpty();
    }

    @Test
    void anIncompleteListIsNeverAddedUpOrCountedAsAll() {
        String partial = """
                Timesheets you can see that match: 30.
                Hours: 1140 h in total.
                - you | 2026-11-09 to 2026-11-15 | APPROVED | 38 h
                - you | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
                (Rows 1 to 2 of 30, page 1 of 15. The counts and totals above cover all 30 records; the rows listed here do not.)""";
        var evidence = evidence("how many hours in total?", partial, false);
        assertThat(kinds("You logged 38 h and 40 h, 78 h in total.", evidence)).containsExactly(WaviAnswerVerifier.Kind.INCOMPLETE);
        assertThat(kinds("You logged 1140 h in total across 30 timesheets.", evidence)).isEmpty();
    }

    @Test
    void theBasisLineIsReadAndRemovedWhateverItsFormatting() {
        var basis = WaviAgentLoop.Basis.of("**Basis:** R3, R5\nYou have 4 timesheets.");
        assertThat(basis.present()).isTrue();
        assertThat(basis.ids()).containsExactly("R3", "R5");
        assertThat(basis.body()).isEqualTo("You have 4 timesheets.");
        var none = WaviAgentLoop.Basis.of("Basis: none\nHello!");
        assertThat(none.none()).isTrue();
        assertThat(none.body()).isEqualTo("Hello!");
        assertThat(WaviAgentLoop.Basis.of("I don't have access to that.").present()).isFalse();
    }

    @Test
    void aReferenceMeansOneSubjectsOneFieldForTheWholeConversation() {
        var table = new WaviPersonHandles.Registry(java.time.Duration.ofHours(3), 10).table("hr-a1", "session-1", 0);
        java.util.Map<String, String> first = new java.util.LinkedHashMap<>();
        String turn1 = WaviDataMinimizer.withValuePlaceholders("- Ravi Teja | personal email "
                + WaviDataMinimizer.privateValue("alpha@home.example"), first, table::valuePlaceholder);
        java.util.Map<String, String> second = new java.util.LinkedHashMap<>();
        String turn2 = WaviDataMinimizer.withValuePlaceholders("- Priya Nair | personal email "
                + WaviDataMinimizer.privateValue("beta@home.example") + "\n- Ravi Teja | personal email "
                + WaviDataMinimizer.privateValue("alpha@home.example"), second, table::valuePlaceholder);
        String ravi = first.keySet().iterator().next();
        assertThat(turn1).isEqualTo("- Ravi Teja | personal email " + ravi);
        assertThat(turn2).endsWith("- Ravi Teja | personal email " + ravi);
        assertThat(second).containsEntry(ravi, "alpha@home.example").hasSize(2);
        assertThat(second.entrySet()).anyMatch(entry -> !entry.getKey().equals(ravi) && entry.getValue().equals("beta@home.example"));
        // A changed value is a new reference: the old one never names the new value.
        java.util.Map<String, String> third = new java.util.LinkedHashMap<>();
        WaviDataMinimizer.withValuePlaceholders("- Ravi Teja | personal email " + WaviDataMinimizer.privateValue("gamma@home.example"),
                third, table::valuePlaceholder);
        assertThat(third).doesNotContainKey(ravi);
        assertThat(Map.copyOf(third).values()).containsExactly("gamma@home.example");
    }
}
