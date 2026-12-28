package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Facts the tools used to leave unsaid, so the model filled the gap its own way (manual testing, 24 Dec 2026): a range
 * no timesheet starts in had no per-person figures, ties were hidden behind one name, a comparison of many people gave
 * no per-person changes, "all Work" was silence, coverage gave counts without dates and a passed cutoff was a negative
 * number. Every figure here is computed by the server; the model only reads it.
 */
class WaviToolFactsTest {
    private static final VerifiedMyHrActor ADMIN = TestActors.companyAdmin("admin-1", "org-1");
    private static final WaviTool.Context DEC_9 = new WaviTool.Context(LocalDate.of(2026, 12, 9));

    @Test
    void personGroupsCoverARangeThatNoTimesheetStartsIn() {
        // Weekly timesheets start on Monday Nov 30, so none starts in Dec 1-6; their Dec 1-6 days still count.
        WaviRecordTools.Sources sources = sources(List.of(
                week("ts-a", "emp-a", "Avery Cole", LocalDate.of(2026, 11, 30), 8, 8, 8, 8, 8),
                week("ts-b", "emp-b", "Blake Patel", LocalDate.of(2026, 11, 30), 8, 7, 7, 7, 7)));
        String text = run(sources, WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-12-01/2026-12-06", "output", "AGGREGATE", "groupBy", "PERSON"));
        assertThat(text)
                .contains("Grouped by person (no timesheet starts in the period, so these are the days inside it of "
                        + "timesheets that started before it;")
                .contains("- Avery Cole: 32 h")
                .contains("- Blake Patel: 28 h")
                .contains("Hours Overview within 2026-12-01 to 2026-12-06: 60 h in total");
    }

    @Test
    void tiesAreNamedInTheStatisticsAndAtARankingsCutOff() {
        WaviRecordTools.Sources sources = sources(List.of(
                week("ts-a", "emp-a", "Avery Cole", LocalDate.of(2026, 11, 2), 8, 8, 8, 8),
                week("ts-b", "emp-b", "Blake Patel", LocalDate.of(2026, 11, 2), 8, 8, 8, 8),
                week("ts-c", "emp-c", "Casey Lin", LocalDate.of(2026, 11, 2), 7, 7, 7, 7)));
        String statistics = run(sources, WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE"));
        assertThat(statistics).contains("highest Avery Cole and Blake Patel, 32 h each (tied); lowest Casey Lin 28 h.");

        String top = run(sources, WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE", "rank", "TOP", "limit", 1));
        assertThat(top).contains("Ranking, TOP 1 of 3 people")
                .contains("Also at 32 h, tied with the last person listed: Blake Patel.");
    }

    @Test
    void aComparisonOfManyPeopleListsEachPersonsChangeAndWhereTheDifferenceComesFrom() {
        List<TimesheetResponse> sheets = new ArrayList<>();
        String[] names = {"Avery Cole", "Blake Patel", "Casey Lin", "Devi Rao", "Eli Park", "Fern Ito", "Gus Moe"};
        for (int i = 0; i < names.length; i++) {
            sheets.add(week("oct-" + i, "emp-" + i, names[i], LocalDate.of(2026, 10, 5), 8, 8, 8, 8, 8));
            if (i != 0) sheets.add(week("nov-" + i, "emp-" + i, names[i], LocalDate.of(2026, 11, 2), i == 1 ? 10 : 8, 8, 8, 8, 8));
        }
        String text = run(sources(sheets), WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-10-01/2026-10-31", "compareTo", "2026-11-01/2026-11-30", "output", "AGGREGATE"));
        assertThat(text)
                .contains("Where the difference comes from (7 people): 1 person has more hours in 2026-10-01 to 2026-10-31 "
                        + "(40 h more together), 1 has fewer (2 h fewer together), 5 the same.")
                .contains("Per person change (7 of 7, largest first):")
                .contains("- Avery Cole: 40 h in 2026-10-01 to 2026-10-31 vs 0 h in 2026-11-01 to 2026-11-30, 40 h higher in "
                        + "2026-10-01 to 2026-10-31")
                .contains("- Blake Patel: 40 h in 2026-10-01 to 2026-10-31 vs 42 h in 2026-11-01 to 2026-11-30, 2 h lower in "
                        + "2026-10-01 to 2026-10-31");
        // Largest change first.
        assertThat(text.indexOf("- Avery Cole: 40 h in")).isLessThan(text.indexOf("- Blake Patel: 40 h in"));
    }

    @Test
    void allWorkIsStatedForOnePersonAndForEveryoneElseBesideOtherTypes() {
        WaviRecordTools.Sources one = sources(List.of(week("ts-a", "emp-a", "Avery Cole", LocalDate.of(2026, 11, 2), 8, 8)));
        assertThat(run(one, WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-01/2026-11-30")))
                .contains("By entry type: every counted day is a Work entry (Work 16 h on 2 days); no leave, comp off, "
                        + "holiday or non-working day hours.");

        TimesheetResponse leave = sheet("ts-b", "emp-b", "Blake Patel", LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8),
                TimesheetStatus.APPROVED, LocalDateTime.of(2026, 11, 9, 9, 0), List.of(
                        entry(LocalDate.of(2026, 11, 2), 8, TimesheetEntryType.WORK),
                        entry(LocalDate.of(2026, 11, 3), 8, TimesheetEntryType.SICK_LEAVE)));
        WaviRecordTools.Sources two = sources(List.of(week("ts-a", "emp-a", "Avery Cole", LocalDate.of(2026, 11, 2), 8, 8), leave));
        assertThat(run(two, WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-01/2026-11-30")))
                .contains("Sick leave 8 h on 1 day across 1 person: Blake Patel 8 h (2026-11-03).")
                .contains("Everyone else here has only Work entries: Avery Cole.")
                .contains("Avery Cole: 16 h (approved 0 h, submitted awaiting review 16 h), 2 days with hours, all Work entries");
    }

    @Test
    void aPassedCutoffIsSaidInWords() {
        assertThat(WaviRecordTools.cutoffTiming(-13)).isEqualTo(" | cutoff passed 13 days ago");
        assertThat(WaviRecordTools.cutoffTiming(-1)).isEqualTo(" | cutoff passed 1 day ago");
        assertThat(WaviRecordTools.cutoffTiming(0)).isEqualTo(" | cutoff is today");
        assertThat(WaviRecordTools.cutoffTiming(5)).isEqualTo(" | days until cutoff 5");
        assertThat(WaviRecordTools.cutoffTiming(null)).isEmpty();
    }

    @Test
    void coverageNamesTheMissingDatesByPayrollReadinessRulesWhenTheyMatchItsCounts() {
        LocalDate from = LocalDate.of(2026, 12, 1);
        LocalDate to = LocalDate.of(2026, 12, 11);
        // Avery: Dec 1-4 submitted, so Dec 7-9 are missing up to today (Dec 9).
        TimesheetResponse avery = week("ts-a", "emp-a", "Avery Cole", LocalDate.of(2026, 11, 30), 0, 8, 8, 8, 8);
        // Blake: the same, but a later DRAFT for Dec 4 decides that date, as on Payroll Readiness: Dec 4 is missing too.
        TimesheetResponse blake = week("ts-b", "emp-b", "Blake Patel", LocalDate.of(2026, 11, 30), 0, 8, 8, 8, 8);
        TimesheetResponse blakeDraft = sheet("ts-b2", "emp-b", "Blake Patel", LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 4),
                TimesheetStatus.DRAFT, LocalDateTime.of(2026, 12, 8, 9, 0), List.of(entry(LocalDate.of(2026, 12, 4), 6,
                        TimesheetEntryType.WORK)));
        // Devi: dates saved one day early (each entry's weekday is the next day's), corrected by the service's own offset.
        List<TimesheetEntryResponse> early = new ArrayList<>();
        for (int day = 0; day < 4; day++) {
            LocalDate stored = LocalDate.of(2026, 11, 30).plusDays(day);
            early.add(new TimesheetEntryResponse(stored, stored.plusDays(1).getDayOfWeek().name(), new BigDecimal(8),
                    TimesheetEntryType.WORK, null));
        }
        TimesheetResponse devi = sheet("ts-d", "emp-d", "Devi Rao", LocalDate.of(2026, 11, 29), LocalDate.of(2026, 12, 5),
                TimesheetStatus.APPROVED, LocalDateTime.of(2026, 12, 6, 9, 0), early);
        // Casey: the service counts 2 missing days, but the visible timesheets give 7: no dates are guessed for them.
        WaviRecordTools.Sources sources = sources(List.of(avery, blake, blakeDraft, devi));
        when(sources.timesheetCoverage(ADMIN, from, to)).thenReturn(List.of(
                coverage("emp-a", "Avery Cole", 9, 7, 3),
                coverage("emp-b", "Blake Patel", 9, 7, 4),
                coverage("emp-d", "Devi Rao", 9, 7, 3),
                coverage("emp-c", "Casey Lin", 9, 7, 2)));
        String text = run(sources, WaviRecordTools.GET_TIMESHEET_COVERAGE, Map.of("period", "2026-12-01/2026-12-11"));
        assertThat(text)
                .contains("Missing dates (required dates up to today with no SUBMITTED or APPROVED time, by the same rule):")
                .contains("- Avery Cole and Devi Rao: Mon 2026-12-07, Tue 2026-12-08, Wed 2026-12-09\n")
                .contains("- Blake Patel: Fri 2026-12-04, Mon 2026-12-07, Tue 2026-12-08, Wed 2026-12-09\n")
                .contains("Missing dates are not listed for Casey Lin (only the count above)");
    }

    @Test
    void namesAreListedNaturally() {
        assertThat(WaviRecordTools.namesList(List.of("A"), 6)).isEqualTo("A");
        assertThat(WaviRecordTools.namesList(List.of("A", "B"), 6)).isEqualTo("A and B");
        assertThat(WaviRecordTools.namesList(List.of("A", "B", "C"), 6)).isEqualTo("A, B and C");
        assertThat(WaviRecordTools.namesList(List.of("A", "B", "C", "D"), 2)).isEqualTo("A, B and 2 more");
    }

    // -------------------------------------------------------------------------------------------------------------

    private static WaviRecordTools.Sources sources(List<TimesheetResponse> sheets) {
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheets(ADMIN)).thenReturn(sheets);
        when(sources.people(ADMIN)).thenReturn(sheets.stream().map(TimesheetResponse::employeeUserId).distinct()
                .map(id -> new com.waypoint.dto.myhr.EmployeeSummaryResponse(id, null, null, null, null, null, null, null,
                        null, null, null)).toList());
        return sources;
    }

    private static String run(WaviRecordTools.Sources sources, String name, Map<String, Object> raw) {
        WaviTool tool = WaviRecordTools.catalog(sources).stream().filter(candidate -> candidate.name().equals(name))
                .findFirst().orElseThrow();
        WaviToolArguments.Validation validation = tool.schema().validate(raw, DEC_9.today());
        assertThat(validation.problem()).as("arguments %s", raw).isNull();
        return WaviDataMinimizer.named(tool.execute(ADMIN, validation.arguments(), DEC_9).text());
    }

    /** A submitted Monday-Sunday timesheet with these hours from Monday on, all Work. */
    private static TimesheetResponse week(String id, String userId, String name, LocalDate monday, int... hours) {
        List<TimesheetEntryResponse> entries = new ArrayList<>();
        for (int day = 0; day < hours.length; day++) {
            if (hours[day] > 0) entries.add(entry(monday.plusDays(day), hours[day], TimesheetEntryType.WORK));
        }
        return sheet(id, userId, name, monday, monday.plusDays(6), TimesheetStatus.SUBMITTED,
                monday.plusDays(7).atTime(9, 0), entries);
    }

    private static TimesheetEntryResponse entry(LocalDate date, int hours, TimesheetEntryType type) {
        return new TimesheetEntryResponse(date, date.getDayOfWeek().name(), new BigDecimal(hours), type, null);
    }

    private static TimesheetResponse sheet(String id, String userId, String name, LocalDate start, LocalDate end,
                                           TimesheetStatus status, LocalDateTime updatedAt, List<TimesheetEntryResponse> entries) {
        BigDecimal total = entries.stream().map(TimesheetEntryResponse::hoursWorked).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new TimesheetResponse(id, userId, "WPT-" + userId, name, UserRole.EMPLOYEE, "hr-1", "hr1", "Jordan Reid",
                start, end, entries, total, List.of(), status, updatedAt, updatedAt, updatedAt, null, null, null, null);
    }

    private static PayrollReadinessService.RangeCoverage coverage(String userId, String name, int required, int due,
                                                                  int missing) {
        return new PayrollReadinessService.RangeCoverage(userId, name, "Jordan Reid", LocalDate.of(2026, 1, 5),
                List.of(TimesheetStatus.SUBMITTED), 1, required, due - missing, 0, due - missing, false, false, due, missing);
    }
}
