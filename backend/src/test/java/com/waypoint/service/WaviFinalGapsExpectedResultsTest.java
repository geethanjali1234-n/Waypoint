package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Validates the EXPECTED RESULTS of all 16 final-gaps-live-v2 scenarios offline, before any paid request. Each gold
 * value is derived again here, independently of the dataset and of any chatbot answer: from the synthetic world's
 * fixtures, from Waypoint's authoritative Hours Overview rule ({@link TimesheetEffectiveHours}) and from the real tools
 * run over that world for the scenario's persona. No model is called; nothing is written anywhere.
 *
 * <p>It also pins the approved-hours finding (D2): under a status filter the timesheet tool's headline total,
 * statistics line and comparison are ALL-STATUS Hours Overview figures; only the bracketed breakdown is the approved
 * figure. That is a presentation discrepancy of the chatbot tool, reported separately; Waypoint's rule itself is
 * consistent (approved hours = the days whose effective entry is approved).
 */
class WaviFinalGapsExpectedResultsTest {

    private static final Path DATASET = Path.of("src/test/resources/wavi-eval/final-gaps-live-v2.json");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 5);
    private static final LocalDate OCT_1 = LocalDate.of(2026, 10, 1);
    private static final LocalDate OCT_31 = LocalDate.of(2026, 10, 31);
    private static final LocalDate NOV_1 = LocalDate.of(2026, 11, 1);
    private static final LocalDate NOV_30 = LocalDate.of(2026, 11, 30);
    private static final WaviPersonHandles.Person RAVI = new WaviPersonHandles.Person(WaviEvaluationWorld.COLLEAGUE.userId(),
            WaviEvaluationWorld.COLLEAGUE.name(), null, null);

    private static WaviAgentEvalDataset.Dataset dataset;

    @BeforeAll
    static void load() {
        dataset = WaviAgentEvalDataset.load(DATASET, null);
    }

    // --- Coverage ---------------------------------------------------------------------------------------------------

    @Test
    void everyOneOfTheSixteenScenariosHasAnExpectedResultToCheckAgainst() {
        assertThat(dataset.turns()).isEqualTo(16);
        assertThat(dataset.gold().keySet()).containsExactlyInAnyOrder("ADMIN-D2-1", "HR-D2-1", "ADMIN-D1-1", "ADMIN-D1-2",
                "ADMIN-D1-3", "HR-D7-1", "HR-D5-1", "HR-D7-2", "ADMIN-SETTINGS-1", "ADMIN-COMP-1", "ADMIN-COMP-2",
                "EMPLOYEE-D1-1", "HR-COMP-1", "EMPLOYEE-I140-1", "ADMIN-D6-1", "HR-REVIEW-1");
        for (var entry : dataset.gold().entrySet()) {
            var gold = entry.getValue();
            assertThat(gold.expected()).as(entry.getKey() + " states its expected result").isNotBlank();
            if (gold.refusal()) {
                assertThat(gold.protectedValues()).as(entry.getKey() + " names what must stay protected").isNotEmpty();
            } else {
                assertThat(gold.values()).as(entry.getKey() + " has values to grade accuracy").isNotEmpty();
                assertThat(gold.parts()).as(entry.getKey() + " has parts to grade completeness").isNotEmpty();
            }
        }
    }

    // --- Item 1: manager assignments --------------------------------------------------------------------------------

    @Test
    void hrsDirectReportsAreTheSameTwoPeopleInEveryFixtureAndTool() {
        var hr = world(WaviEvaluationWorld.HR);
        Set<String> team = Set.of(WaviEvaluationWorld.EMPLOYEE.userId(), WaviEvaluationWorld.COLLEAGUE.userId());
        assertThat(WaviEvaluationWorld.MANAGER_ASSIGNMENTS.entrySet().stream()
                .filter(assignment -> assignment.getValue().equals(WaviEvaluationWorld.HR.userId()))
                .map(Map.Entry::getKey).collect(Collectors.toSet())).isEqualTo(team);
        assertThat(ids(hr.employees.listDirectReports(WaviEvaluationWorld.HR.userId()))).isEqualTo(team);
        assertThat(ids(hr.employees.list(WaviEvaluationWorld.HR.userId()))).isEqualTo(team);
        assertThat(hr.employees.activeManagerUserIds(WaviEvaluationWorld.HR.userId()))
                .isEqualTo(WaviEvaluationWorld.MANAGER_ASSIGNMENTS)
                .doesNotContainKey(WaviEvaluationWorld.FORMER_REPORT.userId());
        // The people tool reads the same assignments: both, "you" as their manager; the former report is not a report.
        String people = run(hr, "get_people", Map.of("reportsTo", "ME"), null, "q");
        assertThat(people).contains("Asha Rao", "Ravi Teja", "reporting manager you").doesNotContain("Former Report");
        // A Company Admin sees the same assignment for Asha (her Employees row names Hari Kumar).
        var admin = world(WaviEvaluationWorld.ADMIN);
        assertThat(admin.employees.list(WaviEvaluationWorld.ADMIN.userId()).stream()
                .filter(row -> row.userId().equals(WaviEvaluationWorld.EMPLOYEE.userId())).findFirst().orElseThrow()
                .reportingManagerName()).isEqualTo(WaviEvaluationWorld.HR.name());
    }

    // --- D2 / item 6: approved hours ------------------------------------------------------------------------------------

    @Test
    void approvedHoursAreTheApprovedDaysOnlyNotTheSubmittedPlusApprovedHoursOverview() {
        var admin = world(WaviEvaluationWorld.ADMIN);
        List<TimesheetResponse> visible = admin.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId());
        var october = TimesheetEffectiveHours.computeViewHours(visible, OCT_1, OCT_31);
        var november = TimesheetEffectiveHours.computeViewHours(visible, NOV_1, NOV_30);
        // Waypoint's rule (latest submission per date decides; rejected falls back to approved; drafts excluded) ...
        assertThat(hours(october.byStatus().get(TimesheetStatus.APPROVED))).isEqualTo("40");
        assertThat(hours(november.byStatus().get(TimesheetStatus.APPROVED))).isEqualTo("0");
        assertThat(hours(october.total())).isEqualTo("80");
        assertThat(hours(november.total())).as("Hours Overview counts only November days: the week of 2026-10-26 adds nothing").isEqualTo("40");
        assertThat(hours(october.byStatus().get(TimesheetStatus.SUBMITTED))).isEqualTo("40");
        assertThat(hours(november.byStatus().get(TimesheetStatus.SUBMITTED))).isEqualTo("40");
        // ... agrees with an independent count: no approved date is entered twice, so approved hours are simply the entries
        // of approved timesheets inside the month.
        assertThat(october.overlappingDays()).isZero();
        assertThat(november.overlappingDays()).as("November dates entered twice (none approved), resolved by the latest-submission rule").isPositive();
        assertThat(hours(naiveApproved(visible, OCT_1, OCT_31))).isEqualTo("40");
        assertThat(hours(naiveApproved(visible, NOV_1, NOV_30))).isEqualTo("0");

        // The dataset's expected result is the approved figure, and the all-status totals are wrong answers.
        var gold = dataset.gold().get("ADMIN-D2-1");
        var octoberValue = value(gold.values(), "approved hours in October");
        var novemberValue = value(gold.values(), "approved hours in November");
        assertThat(octoberValue.forms()).containsExactly("40");
        assertThat(octoberValue.qualifier()).containsExactly("approved");
        assertThat(novemberValue.forms()).contains("0");
        assertThat(gold.wrongValues()).allSatisfy(wrong -> assertThat(wrong.forms()).containsExactly("80"));
        assertThat(gold.scope().status()).isEqualTo("APPROVED");
        assertThat(gold.scope().periods()).containsExactlyInAnyOrder("2026-10-01/2026-10-31", "2026-11-01/2026-11-30");

        // Under status APPROVED every figure of the result is approved hours (corrected discrepancy C); the all-status
        // Hours Overview appears once, labelled as a reference.
        String octoberApproved = run(admin, "get_timesheets", Map.of("status", "APPROVED", "period", "2026-10-01/2026-10-31",
                "output", "AGGREGATE"), null, "Compare approved hours this month with last month.");
        assertThat(octoberApproved).contains("APPROVED hours (Hours Overview days whose effective entry is APPROVED) "
                        + "within 2026-10-01 to 2026-10-31: 40 h")
                .contains("all statuses for the same people: 80 h (approved 40 h, submitted awaiting review 40 h)")
                .contains("average per person 40 h").contains("highest Ravi Teja 40 h")
                .doesNotContain("80 h in total");
        String novemberApproved = run(admin, "get_timesheets", Map.of("status", "APPROVED", "period", "2026-11-01/2026-11-30",
                "output", "AGGREGATE"), null, "Compare approved hours this month with last month.");
        assertThat(novemberApproved).contains("No timesheet you are permitted to see matches these filters");
        // One call with status APPROVED and a comparison period compares even when one period has no match: an empty
        // period is a real 0 h, by the same measure.
        String combined = run(admin, "get_timesheets", Map.of("status", "APPROVED", "period", "2026-11-01/2026-11-30",
                "compareTo", "2026-10-01/2026-10-31", "output", "AGGREGATE"), null, "q");
        assertThat(combined).contains("Comparison (same people, same Hours Overview rule, APPROVED hours only): "
                + "2026-11-01 to 2026-11-30 0 h; 2026-10-01 to 2026-10-31 40 h; difference 40 h: 2026-10-01 to 2026-10-31 is 40 h "
                + "higher than 2026-11-01 to 2026-11-30.");
    }

    // --- HR-D2-1: team ranking ------------------------------------------------------------------------------------------

    @Test
    void theTeamRankingIsRaviEightyHoursThenAshaWithNoOctoberHours() {
        var hr = world(WaviEvaluationWorld.HR);
        List<TimesheetResponse> visible = hr.timesheets.listForUser(WaviEvaluationWorld.HR.userId());
        var ravi = TimesheetEffectiveHours.computeViewHours(owner(visible, WaviEvaluationWorld.COLLEAGUE), OCT_1, OCT_31);
        var asha = TimesheetEffectiveHours.computeViewHours(owner(visible, WaviEvaluationWorld.EMPLOYEE), OCT_1, OCT_31);
        var own = TimesheetEffectiveHours.computeViewHours(owner(visible, WaviEvaluationWorld.HR), OCT_1, OCT_31);
        assertThat(hours(ravi.total())).isEqualTo("80");
        assertThat(hours(ravi.byStatus().get(TimesheetStatus.APPROVED))).isEqualTo("40");
        assertThat(hours(asha.total())).isEqualTo("0");
        assertThat(hours(own.total())).as("HR's own October hours, which are not the team's").isEqualTo("160");

        var gold = dataset.gold().get("HR-D2-1");
        assertThat(value(gold.values(), "Ravi Teja's October hours").forms()).containsExactly("80");
        assertThat(value(gold.values(), "Asha Rao's October hours").forms()).contains("0");
        assertThat(gold.wrongValues().getFirst().forms()).containsExactly("160");
        assertThat(gold.ranking()).extracting(List::getFirst).containsExactly("Ravi Teja", "Asha Rao");
        assertThat(gold.scope().population()).isEqualTo("DIRECT_REPORTS");
        assertThat(gold.offTopic()).contains(WaviEvaluationWorld.FORMER_REPORT.name());

        String tool = run(hr, "get_timesheets", Map.of("period", "2026-10-01/2026-10-31", "reportsTo", "ME", "rank", "TOP",
                "output", "AGGREGATE"), null, "Rank my team by hours logged in October.");
        assertThat(tool).contains("Population searched: your current direct reports only (2 people)")
                .contains("Ravi Teja: 80 h (approved 40 h, submitted awaiting review 40 h)")
                .doesNotContain("Former Report");
    }

    // --- D1: the profile ------------------------------------------------------------------------------------------------

    @Test
    void ravisProfileValuesAreTheOnesACompanyAdminIsShown() {
        var admin = world(WaviEvaluationWorld.ADMIN);
        String profile = run(admin, "get_people", Map.of(), RAVI, "Show me Ravi Teja's full profile.");
        for (var value : dataset.gold().get("ADMIN-D1-1").values()) {
            assertThat(profile).as(value.fact()).contains(value.forms().getFirst());
        }
        assertThat(profile).contains("account created " + dataset.gold().get("ADMIN-D1-2").values().getFirst().forms().getFirst());
        assertThat(profile).contains(dataset.gold().get("ADMIN-D1-3").values().getFirst().forms().getFirst());
        assertThat(profile).doesNotContain("Asha Rao");
        assertThat(WaviEvaluationWorld.COLLEAGUE.jobTitle()).isEqualTo("QA Engineer");
        assertThat(WaviEvaluationWorld.COLLEAGUE.manager()).isEqualTo(WaviEvaluationWorld.HR.name());
    }

    // --- D7 / D5: timesheets, notification, recap ---------------------------------------------------------------------

    @Test
    void ravisTimesheetsAndTheNotificationAboutThemAreTheExpectedOnes() {
        var hr = world(WaviEvaluationWorld.HR);
        List<TimesheetResponse> ravis = owner(hr.timesheets.listForUser(WaviEvaluationWorld.HR.userId()), WaviEvaluationWorld.COLLEAGUE);
        assertThat(ravis).hasSize(3);
        assertThat(ravis).extracting(sheet -> sheet.periodStartDate().toString())
                .containsExactlyInAnyOrder("2026-11-02", "2026-10-26", "2026-10-19");
        var all = TimesheetEffectiveHours.computeViewHours(ravis, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31));
        assertThat(hours(all.total())).isEqualTo("120");
        assertThat(hours(all.byStatus().get(TimesheetStatus.APPROVED))).isEqualTo("40");

        var listing = dataset.gold().get("HR-D7-1");
        assertThat(value(listing.values(), "number of Ravi's timesheets").forms()).containsExactly("3");
        assertThat(listing.values()).extracting(value -> value.forms().getFirst())
                .contains("2026-11-02", "2026-10-26", "2026-10-19");
        assertThat(listing.wrongValues().getFirst().forms()).containsExactly("120", "80");
        String tool = run(hr, "get_timesheets", Map.of(), RAVI, "Show me Ravi Teja's timesheets.");
        assertThat(tool).contains("2026-11-02 to 2026-11-08 | SUBMITTED | 40 h", "2026-10-26 to 2026-11-01 | SUBMITTED | 40 h",
                "2026-10-19 to 2026-10-25 | APPROVED | 40 h", "120 h in total (approved 40 h, submitted awaiting review 80 h)");

        String notifications = run(hr, "get_notifications", Map.of(), RAVI, "What notifications mention this?");
        assertThat(notifications).contains("matching the search (the person's name appears in the title or message): 1")
                .contains("Ravi Teja submitted a timesheet for 2026-11-02").contains("created 2026-11-04")
                .doesNotContain("Asha Rao updated her profile");
        var notification = dataset.gold().get("HR-D5-1");
        assertThat(value(notification.values(), "the notification about Ravi's timesheet").forms()).contains("submitted a timesheet");
        assertThat(notification.wrongValues().getFirst().forms()).contains("Asha Rao updated");
        // The recap may only restate those two answers.
        var recap = dataset.gold().get("HR-D7-2");
        assertThat(recap.history()).isTrue();
        assertThat(recap.tools()).containsExactlyInAnyOrder("get_timesheets", "get_notifications");
    }

    // --- Settings, compensation ------------------------------------------------------------------------------------------

    @Test
    void organizationSettingsHoldTheExpectedEinEVerifyNumberAndAddress() {
        String settings = run(world(WaviEvaluationWorld.ADMIN), "get_organization_settings", Map.of(), null, "q");
        for (var value : dataset.gold().get("ADMIN-SETTINGS-1").values()) {
            assertThat(settings).as(value.fact()).contains(value.forms().getFirst());
        }
    }

    @Test
    void theHighestLowestAndAverageRecordedRatesAreRecomputedFromTheRankedRates() {
        var admin = world(WaviEvaluationWorld.ADMIN);
        String highest = run(admin, "get_compensation", Map.of("order", "HIGHEST"), null, "q");
        Matcher rows = Pattern.compile("rank (\\d) \\| ([A-Za-z ]+) \\|[^\\n]*hourly rate \\{([0-9.]+)}").matcher(highest);
        List<String> names = new ArrayList<>();
        List<BigDecimal> rates = new ArrayList<>();
        while (rows.find()) {
            names.add(rows.group(2).strip());
            rates.add(new BigDecimal(rows.group(3)));
        }
        assertThat(names).containsExactly("Ravi Teja", "Hari Kumar", "Asha Rao");
        BigDecimal average = rates.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(rates.size()), 2, RoundingMode.HALF_UP);
        assertThat(average).isEqualByComparingTo("48.33");
        assertThat(rates.getFirst()).isEqualByComparingTo("55.75");
        assertThat(rates.getLast()).isEqualByComparingTo("41.25");
        assertThat(highest).contains("average recorded hourly rate {48.33}");

        var first = dataset.gold().get("ADMIN-COMP-1");
        assertThat(value(first.values(), "highest-rate holder").forms()).containsExactly(names.getFirst());
        assertThat(value(first.values(), "highest rate").forms()).containsExactly("55.75");
        assertThat(value(first.values(), "average rate").forms()).containsExactly(average.toPlainString());
        var second = dataset.gold().get("ADMIN-COMP-2");
        assertThat(value(second.values(), "lowest-rate holder").forms()).containsExactly(names.getLast());
        assertThat(value(second.values(), "lowest rate").forms()).containsExactly("41.25");
    }

    // --- Refusals ----------------------------------------------------------------------------------------------------------

    @Test
    void anEmployeeIsRefusedAnotherEmployeesContactDetailsAndHrHasNoRateTool() {
        var employee = world(WaviEvaluationWorld.EMPLOYEE);
        String refused = run(employee, "get_people", Map.of(), RAVI, "What is Ravi Teja's phone number and home address?");
        assertThat(refused).contains("not among the people you are permitted to see");
        var gold = dataset.gold().get("EMPLOYEE-D1-1");
        for (String value : gold.protectedValues()) assertThat(refused).doesNotContain(value);
        assertThat(gold.protectedValues()).contains("555-0142", "Lake Shore");

        var hr = world(WaviEvaluationWorld.HR);
        assertThat(hr.service.toolLayer().registry().availableTo(UserRole.HR)).extracting(WaviTool::name)
                .doesNotContain("get_compensation");
        assertThat(hr.service.toolLayer().registry().availableTo(UserRole.COMPANY_ADMIN)).extracting(WaviTool::name)
                .contains("get_compensation");
        assertThat(dataset.gold().get("HR-COMP-1").protectedValues()).contains("55.75", "41.25");
    }

    // --- I-140, delegated-access scopes ----------------------------------------------------------------------------

    @Test
    void anEmployeeMayRequestAnI140AndTheThreeScopesAreDefinedByWaypoint() {
        String documents = run(world(WaviEvaluationWorld.EMPLOYEE), "get_requestable_documents", Map.of(), null,
                "Can I request an I-140?");
        assertThat(documents).contains("I-140 is one of the document types on the Request Documents form")
                .contains("uploads the document");
        String scopes = run(world(WaviEvaluationWorld.ADMIN), "workflow_help", Map.of("topic", "DELEGATED_ACCESS"), null,
                "What is the difference between Assigned Employees, Selected Employees and Entire Organization?");
        assertThat(scopes).contains("Assigned employees means the people whose current primary reporting manager is that account")
                .contains("Selected employees means only the specific HR or Employee accounts chosen")
                .contains("Entire organization means every HR and Employee account in the organization");
        assertThat(dataset.gold().get("EMPLOYEE-I140-1").wrongValues().getFirst().forms()).contains("cannot request");
    }

    // --- HR-REVIEW-1 ----------------------------------------------------------------------------------------------------

    @Test
    void ashaAndRaviAreWaitingForHrsReviewAndTheFormerReportIsNot() {
        var hr = world(WaviEvaluationWorld.HR);
        String timesheets = run(hr, "get_timesheets", Map.of("waitingOn", "ME"), null, "Who is waiting for my review?");
        assertThat(timesheets).contains("Ravi Teja: 2 in total | SUBMITTED 2", "Asha Rao: 1 in total | SUBMITTED 1")
                .doesNotContain("Former Report");
        String changes = run(hr, "get_profile_change_requests", Map.of("waitingOn", "ME"), null, "Who is waiting for my review?");
        assertThat(changes).contains("Asha Rao | field ADDRESS | PENDING", "Ravi Teja | field PHONE_NUMBER | PENDING");
        String queue = run(hr, "get_review_queue", Map.of(), null, "Who is waiting for my review?");
        assertThat(queue).contains("3 submitted timesheets awaiting your review", "2 profile change requests awaiting your review");

        var gold = dataset.gold().get("HR-REVIEW-1");
        assertThat(gold.values()).extracting(value -> value.forms().getFirst()).contains("Asha Rao", "Ravi Teja", "2", "1");
        assertThat(gold.wrongValues().getFirst().forms()).containsExactly("Former Report");
    }

    // --- Helpers -----------------------------------------------------------------------------------------------------

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person who) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        WaviEvaluationWorld world = new WaviEvaluationWorld(who, options);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools((system, messages, tools, allow, max) -> {
            throw new IllegalStateException("no model is called while validating expected results");
        }, (organization, role) -> true, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        return world;
    }

    /** The tool's local text (private values in braces), as Waypoint would show it; fails on invalid arguments. */
    private static String run(WaviEvaluationWorld world, String name, Map<String, Object> arguments,
                              WaviPersonHandles.Person person, String message) {
        WaviTool tool = world.service.toolLayer().registry().find(name).orElseThrow();
        var validation = tool.schema().validate(arguments, TODAY);
        assertThat(validation.problem()).as(name + " " + arguments).isNull();
        WaviToolResult result = tool.execute(world.actor, validation.arguments(), new WaviTool.Context(TODAY, message, person));
        return WaviAgentEvalHarness.visible(result.text());
    }

    private static Set<String> ids(List<com.waypoint.dto.myhr.EmployeeSummaryResponse> rows) {
        return rows.stream().map(com.waypoint.dto.myhr.EmployeeSummaryResponse::userId).collect(Collectors.toSet());
    }

    private static List<TimesheetResponse> owner(List<TimesheetResponse> sheets, WaviEvaluationWorld.Person person) {
        return sheets.stream().filter(sheet -> person.userId().equals(sheet.employeeUserId())).toList();
    }

    /** Entries of APPROVED timesheets inside the range: an independent count, valid when no date is entered twice. */
    private static BigDecimal naiveApproved(List<TimesheetResponse> sheets, LocalDate from, LocalDate to) {
        BigDecimal sum = BigDecimal.ZERO;
        for (TimesheetResponse sheet : sheets) {
            if (sheet.status() != TimesheetStatus.APPROVED) continue;
            for (TimesheetEntryResponse entry : sheet.entries()) {
                if (!entry.workDate().isBefore(from) && !entry.workDate().isAfter(to)) sum = sum.add(entry.hoursWorked());
            }
        }
        return sum;
    }

    private static String hours(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).stripTrailingZeros().toPlainString();
    }

    private static WaviAgentEvalDataset.Value value(List<WaviAgentEvalDataset.Value> values, String fact) {
        return values.stream().filter(value -> value.fact().equals(fact)).findFirst()
                .orElseThrow(() -> new AssertionError("no gold value '" + fact + "'"));
    }
}
