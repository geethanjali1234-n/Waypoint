package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The verifier takes which person, status, period and date a figure belongs to from the typed rows the record tools
 * return, not from how the rows were rendered as text.
 */
class WaviStructuredEvidenceTest {

    private static final LocalDate MON = LocalDate.of(2026, 11, 2);
    private static final LocalDate SUN = LocalDate.of(2026, 11, 8);

    private static WaviToolResult.Row sheet(String subject, String status, String hours, Map<String, LocalDate> dates,
                                            Map<String, BigDecimal> more) {
        Map<String, BigDecimal> figures = new java.util.LinkedHashMap<>(more);
        figures.put("hours", new BigDecimal(hours));
        return new WaviToolResult.Row(subject, status, MON, SUN, figures, dates);
    }

    private static List<WaviAnswerVerifier.Problem> check(String answer, String shown, List<WaviToolResult.Row> rows) {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(shown, true, rows);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    private static final String TWO_ROWS = """
            Timesheets you can see that match: 2.
            Records (newest first):
            - [P1] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
            - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 32 h""";

    @Test
    void aFigureStatedForTheWrongPersonIsRejectedFromTheTypedRows() {
        List<WaviToolResult.Row> rows = List.of(sheet("[P1]", "APPROVED", "40", Map.of(), Map.of()),
                sheet("[P2]", "SUBMITTED", "32", Map.of(), Map.of()));
        assertThat(check("[P2] logged 40 hours that week.", TWO_ROWS, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(check("[P1] logged 40 hours that week.", TWO_ROWS, rows)).isEmpty();
    }

    @Test
    void theTypedStatusGovernsNotTheRenderedText() {
        // The rendering says APPROVED, the record's typed status is SUBMITTED: the record's own field decides.
        List<WaviToolResult.Row> rows = List.of(sheet("[P1]", "SUBMITTED", "40", Map.of(), Map.of()),
                sheet("[P2]", "APPROVED", "32", Map.of(), Map.of()));
        assertThat(check("[P1] has 40 approved hours.", TWO_ROWS, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(check("[P1] has 40 submitted hours.", TWO_ROWS, rows)).isEmpty();
    }

    @Test
    void dailyHoursBelongToTheRecordsPerson() {
        String shown = """
                Timesheets you can see that match: 2.
                Records (newest first):
                - [P1] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h
                    daily: 2026-11-03 9 h
                - [P2] | 2026-11-02 to 2026-11-08 | SUBMITTED | 32 h""";
        LocalDate tue = LocalDate.of(2026, 11, 3);
        List<WaviToolResult.Row> rows = List.of(
                sheet("[P1]", "APPROVED", "40", Map.of("day 2026-11-03", tue), Map.of("hours 2026-11-03", new BigDecimal("9"))),
                sheet("[P2]", "SUBMITTED", "32", Map.of(), Map.of()));
        assertThat(check("[P2] worked 9 hours on 2026-11-03.", shown, rows))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(check("[P1] worked 9 hours on 2026-11-03.", shown, rows)).isEmpty();
    }

    @Test
    void theUsersOwnRowIsBothTheirHandleAndYou() {
        String shown = """
                People you can see in Waypoint that match: 1.
                - [P1] (you) | role EMPLOYEE | status ACTIVE | start date 2024-03-04""";
        List<WaviToolResult.Row> rows = List.of(new WaviToolResult.Row("[P1] (you)", "ACTIVE", null, null, Map.of(),
                Map.of("start date", LocalDate.of(2024, 3, 4))));
        assertThat(check("You started on 2024-03-04.", shown, rows)).isEmpty();
        assertThat(check("[P1] started on 2024-03-04.", shown, rows)).isEmpty();
    }

    @Test
    void withoutTypedRowsTheRenderedTextIsStillTheEvidence() {
        assertThat(check("[P1] logged 40 hours that week.", TWO_ROWS, List.of())).isEmpty();
        assertThat(check("[P2] logged 40 hours that week.", TWO_ROWS, List.of()))
                .extracting(WaviAnswerVerifier.Problem::kind).contains(WaviAnswerVerifier.Kind.ASSOCIATION);
    }

    @Test
    void aRowNeverPrintsItsValues() {
        WaviToolResult.Row row = sheet("Asha Rao", "APPROVED", "40", Map.of(), Map.of());
        assertThat(row.toString()).doesNotContain("Asha", "40");
    }
}
