package com.waypoint.service;

import com.waypoint.dto.myhr.AuthorizedSignatureResponse;
import com.waypoint.dto.myhr.EmployeeDetailResponse;
import com.waypoint.dto.myhr.EmployeeDirectReportItem;
import com.waypoint.dto.myhr.GoogleConnectionStatusResponse;
import com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus;
import com.waypoint.dto.myhr.OrganizationSettingsResponse;
import com.waypoint.dto.myhr.ReportingAssignmentHistoryItem;
import com.waypoint.dto.myhr.ReportingManagerRef;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.service.google.GoogleConnectionService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.waypoint.service.WaviConsolidatedRegressionTest.say;
import static com.waypoint.service.WaviConsolidatedRegressionTest.use;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What Wavy can retrieve, checked against what the application's own services return for the same user - not only
 * that a tool exists:
 * <ul>
 *   <li>Organization Settings: the page's Authorized Signature and Google email connection sections.</li>
 *   <li>Employees page detail record: reporting history, the person's own direct reports, account creation.</li>
 *   <li>Delegated timesheet review: the queue count, its list and the timesheet records agree on one effective scope.</li>
 *   <li>Verification: a date's day, month or year never supports a count.</li>
 *   <li>Privacy: public form names stay readable; government ID shapes are filled in locally, never sent.</li>
 * </ul>
 */
class WaviApplicationCompletenessTest {

    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;

    private record Sent(List<List<Map<String, Object>>> requests, String reply, List<String> rejections) {
        String toolResults() {
            StringBuilder results = new StringBuilder();
            for (Map<String, Object> message : requests.get(requests.size() - 1)) {
                if (message.get("content") instanceof List<?> blocks) {
                    for (Object block : blocks) {
                        if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                            results.append(map.get("content")).append('\n');
                        }
                    }
                }
            }
            return results.toString();
        }

        /** Everything sent to the model in the turn. */
        String sent() {
            return String.valueOf(requests);
        }
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person who) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        return new WaviEvaluationWorld(who, options);
    }

    /** One turn: the scripted tool calls, then answer (a function of the tool results, for placeholders). */
    private static Sent run(WaviEvaluationWorld world, String question, List<Map.Entry<String, Map<String, Object>>> calls,
                            java.util.function.Function<String, String> answer) {
        List<List<Map<String, Object>>> requests = new ArrayList<>();
        CompliantModel.ReviewStub model = (system, messages, tools, allowTools, max) -> {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return say(CompliantModel.reviewVerdict(String.valueOf(messages)));
            }
            requests.add(List.copyOf(messages));
            int n = requests.size();
            if (n <= calls.size()) return use("t" + n, calls.get(n - 1).getKey(), calls.get(n - 1).getValue());
            return say(answer.apply(new Sent(requests, null, List.of()).toolResults()));
        };
        var loop = new WaviAgentLoop(CompliantModel.cite(model), ALLOW, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC());
        List<String> rejections = new ArrayList<>();
        loop.observeRejections(rejection -> rejections.add(String.valueOf(rejection.problems())));
        world.service.useAgentLoop(loop);
        String reply = world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
        return new Sent(requests, reply, rejections);
    }

    private static Sent run(WaviEvaluationWorld world, String question, String tool, Map<String, Object> input, String answer) {
        return run(world, question, List.of(Map.entry(tool, input)), results -> answer);
    }

    private static String placeholderAfter(String text, String label) {
        Matcher matcher = Pattern.compile(Pattern.quote(label) + " (\\[\\[V\\d+\\]\\])").matcher(text);
        assertThat(matcher.find()).as(label + " in " + text).isTrue();
        return matcher.group(1);
    }

    // --- Organization Settings ---------------------------------------------------------------------------------------

    private static final String GOOGLE_ACCOUNT = "hr-mail@northbridge.example";
    private static final String SIGNATORY = "Anil Shah";

    private static WaviEvaluationWorld adminWithSettings(boolean sectionsReadable) {
        var world = world(WaviEvaluationWorld.ADMIN);
        OrganizationSettingsService settings = mock(OrganizationSettingsService.class);
        when(settings.getForActor(WaviEvaluationWorld.ADMIN.userId())).thenReturn(new OrganizationSettingsResponse(
                WaviEvaluationWorld.ORG, "NORTH", "office@northbridge.example", "Northbridge Labs", null, null, null,
                null, null, null, "Software", null, null, null, "Anil Shah", null, null, null, null, null, null));
        ReflectionTestUtils.setField(world.service, "organizationSettingsService", settings);
        AuthorizedSignatureService signatures = mock(AuthorizedSignatureService.class);
        GoogleConnectionService google = mock(GoogleConnectionService.class);
        if (sectionsReadable) {
            when(signatures.get(WaviEvaluationWorld.ADMIN.userId())).thenReturn(new AuthorizedSignatureResponse(SIGNATORY,
                    "Chief Executive Officer", LocalDate.of(2026, 10, 1), true, WaviEvaluationWorld.ADMIN.userId(),
                    "Anil Shah", true, true, true, "https://files.example/signature.png"));
            when(google.status(WaviEvaluationWorld.ADMIN.userId())).thenReturn(new GoogleConnectionStatusResponse(true,
                    "CONNECTED", GOOGLE_ACCOUNT, "northbridge.example", LocalDateTime.of(2026, 11, 4, 9, 30),
                    LocalDateTime.of(2026, 12, 1, 16, 0), null));
        } else {
            when(signatures.get(WaviEvaluationWorld.ADMIN.userId())).thenThrow(new IllegalStateException("down"));
            when(google.status(WaviEvaluationWorld.ADMIN.userId())).thenThrow(new IllegalStateException("down"));
        }
        ReflectionTestUtils.setField(world.service, "authorizedSignatureService", signatures);
        ReflectionTestUtils.setField(world.service, "googleConnectionService", google);
        return world;
    }

    @Test
    void organizationSettingsIncludeTheAuthorizedSignatureAndGoogleConnection() {
        Sent sent = run(adminWithSettings(true), "Who is our authorized signatory and is Google email connected?",
                List.of(Map.entry(WaviRecordTools.GET_ORGANIZATION_SETTINGS, Map.of())),
                results -> "The authorized signatory is " + placeholderAfter(results, "signatory") + " (Chief Executive "
                        + "Officer), active and in effect since Oct 1, 2026. Google email is CONNECTED with "
                        + placeholderAfter(results, "connected account") + ".");
        String results = sent.toolResults();
        assertThat(results).contains("Authorized Signature", "signatory title Chief Executive Officer", "active",
                "in effect for signing", "My HR Profile of you (uploaded)", "Google email connection", "status CONNECTED",
                "last email sent 2026-12-01");
        // The signatory's name and the Google account are values Waypoint fills in; the signature file is never read out.
        assertThat(sent.sent()).doesNotContain(GOOGLE_ACCOUNT).doesNotContain("signature.png");
        assertThat(sent.rejections()).isEmpty();
        assertThat(sent.reply()).contains(GOOGLE_ACCOUNT).contains(SIGNATORY).contains("Chief Executive Officer");
    }

    @Test
    void aSettingsSectionThatCannotBeReadIsNotReportedAsNotSetUp() {
        Sent sent = run(adminWithSettings(false), "Is Google email connected?",
                WaviRecordTools.GET_ORGANIZATION_SETTINGS, Map.of(), "Done.");
        assertThat(sent.toolResults()).contains("Authorized Signature: could not be read right now",
                "Google email connection: could not be read right now").doesNotContain("NOT_CONNECTED");
        // A wrong status is not supported by the unread section.
        Sent wrong = run(adminWithSettings(false), "Is Google email connected?",
                WaviRecordTools.GET_ORGANIZATION_SETTINGS, Map.of(), "Google email is connected since Nov 4, 2026.");
        assertThat(wrong.reply()).doesNotContain("Nov 4");
    }

    @Test
    void onlyACompanyAdminReadsOrganizationSettings() {
        for (WaviEvaluationWorld.Person who : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE)) {
            var world = world(who);
            AuthorizedSignatureService signatures = mock(AuthorizedSignatureService.class);
            ReflectionTestUtils.setField(world.service, "authorizedSignatureService", signatures);
            Sent sent = run(world, "Who is our authorized signatory?", WaviRecordTools.GET_ORGANIZATION_SETTINGS,
                    Map.of(), "Done.");
            assertThat(sent.toolResults()).as(who.name()).doesNotContain("Authorized Signature |");
            org.mockito.Mockito.verifyNoInteractions(signatures);
        }
    }

    // --- Employee profile detail ------------------------------------------------------------------------------------

    @Test
    void aPersonsFullEmployeeRecordIsRetrievedWhenAskedAbout() {
        var world = world(WaviEvaluationWorld.HR);
        WaviEvaluationWorld.Person ravi = WaviEvaluationWorld.COLLEAGUE;
        when(world.employees.getDetail(WaviEvaluationWorld.HR.userId(), ravi.userId())).thenReturn(new EmployeeDetailResponse(
                ravi.userId(), ravi.employeeId(), ravi.name(), "Ravi", "Teja", "EMPLOYEE", null, null, null,
                ravi.jobTitle(), null, LocalDate.of(2025, 3, 3), null, null, null, null, AccountStatus.ACTIVE,
                LocalDateTime.of(2025, 2, 20, 10, 0),
                new ReportingManagerRef(WaviEvaluationWorld.HR.userId(), WaviEvaluationWorld.HR.employeeId(),
                        WaviEvaluationWorld.HR.name(), "HR", LocalDate.of(2025, 9, 1), "Anil Shah"),
                List.of(new ReportingAssignmentHistoryItem(WaviEvaluationWorld.HR.name(), LocalDate.of(2025, 9, 1), null, true),
                        new ReportingAssignmentHistoryItem("Meera Iyer", LocalDate.of(2025, 3, 3), LocalDate.of(2025, 8, 31), false)),
                List.of(new EmployeeDirectReportItem("emp-x1", "WPT-1077", "Kiran Das", "Intern", AccountStatus.ACTIVE)), null));
        Sent sent = run(world, "Tell me about Ravi Teja", WaviRecordTools.GET_PEOPLE, Map.of("person", "P1"),
                "[P1] has reported to you since Sep 1, 2025; before that the reporting line ran from Mar 3 to Aug 31, 2025. "
                        + "[P1] has 1 direct report.");
        String results = sent.toolResults();
        assertThat(results).contains("reporting since 2025-09-01", "reporting history (2)", "from 2025-03-03 to 2025-08-31",
                "(current)", "their direct reports: 1", "account created 2025-02-20");
        // People the user cannot otherwise see are values Waypoint fills in, never sent by name.
        assertThat(sent.sent()).doesNotContain("Meera Iyer").doesNotContain("Kiran Das");
        assertThat(sent.rejections()).isEmpty();
        Sent list = run(world(WaviEvaluationWorld.HR), "Who are my reports?", WaviRecordTools.GET_PEOPLE, Map.of(), "Done.");
        // Without a person, the list stays the page's list: no per-person detail read.
        assertThat(list.toolResults()).doesNotContain("reporting history");
    }

    // --- Delegated review scope ---------------------------------------------------------------------------------------

    /**
     * HR with a delegated timesheet review grant over someone who is not their direct report, plus view-only access to
     * another person's timesheet. TimesheetService's approve/reject rule includes the granted one, not the view-only one.
     */
    private static WaviEvaluationWorld hrWithDelegatedReview() {
        var world = world(WaviEvaluationWorld.HR);
        OrganizationAccessService access = mock(OrganizationAccessService.class);
        when(access.capabilities(WaviEvaluationWorld.HR.userId())).thenReturn(Set.of(
                OrganizationAccessService.Permission.TIMESHEET_REVIEW, OrganizationAccessService.Permission.TIMESHEET_VIEW));
        ReflectionTestUtils.setField(world.service, "organizationAccessService", access);
        var granted = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.FORMER_REPORT, WaviEvaluationWorld.HR,
                new MyHrTimesheetPeriodStatus(LocalDate.parse("2026-10-26"), LocalDate.parse("2026-11-01"),
                        TimesheetStatus.SUBMITTED, LocalDateTime.of(2026, 11, 2, 9, 0)));
        var viewOnly = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.ADMIN, null,
                new MyHrTimesheetPeriodStatus(LocalDate.parse("2026-11-02"), LocalDate.parse("2026-11-08"),
                        TimesheetStatus.SUBMITTED, LocalDateTime.of(2026, 11, 9, 9, 0)));
        when(world.records.allDelegatedTimesheets(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(
                new TimesheetService.DelegatedTimesheet(granted, true), new TimesheetService.DelegatedTimesheet(viewOnly, false)));
        Set<String> reviewable = new LinkedHashSet<>(world.records.reviewableSubmittedIds(WaviEvaluationWorld.HR.userId()));
        reviewable.add(granted.id());
        when(world.records.reviewableSubmittedIds(WaviEvaluationWorld.HR.userId())).thenReturn(reviewable);
        return world;
    }

    private static final Pattern FIRST_COUNT = Pattern.compile("(\\d+)");

    private static int countIn(String line) {
        Matcher matcher = FIRST_COUNT.matcher(line);
        assertThat(matcher.find()).as(line).isTrue();
        return Integer.parseInt(matcher.group(1));
    }

    @Test
    void delegatedReviewHasOneEffectiveScopeAcrossCountListAndRecords() {
        String count = run(hrWithDelegatedReview(), "How many timesheets are waiting for me?", WaviTools.GET_REVIEW_QUEUE,
                Map.of("queue", "TIMESHEETS"), "Done.").toolResults();
        assertThat(count).contains("awaiting your review (including 1 via delegated access)");
        int counted = countIn(count.substring(count.indexOf("You have")));

        String listed = run(hrWithDelegatedReview(), "Whose timesheets are waiting for me?", WaviTools.GET_REVIEW_QUEUE,
                Map.of("queue", "TIMESHEETS", "detail", "LIST"), "Done.").toolResults();
        long items = listed.lines().filter(line -> line.strip().startsWith("- ") || line.strip().matches("^\\d+\\. .*")).count();
        assertThat(items).as(listed).isEqualTo(counted);
        assertThat(listed.lines().filter(line -> line.contains("(delegated access)")).count()).isEqualTo(1);

        String records = run(hrWithDelegatedReview(), "Which submitted timesheets need my decision?", WaviRecordTools.GET_TIMESHEETS,
                Map.of("status", "SUBMITTED", "waitingOn", "ME", "output", "AGGREGATE"), "Done.").toolResults();
        assertThat(countIn(records.substring(records.indexOf("Timesheets you can see that match:")))).isEqualTo(counted);
        // View-only access is never review work: the Company Admin's timesheet is not counted (3 direct + 1 granted).
        assertThat(counted).isEqualTo(4);
    }

    @Test
    void withoutAReviewGrantNothingDelegatedIsCounted() {
        var world = world(WaviEvaluationWorld.HR);
        OrganizationAccessService access = mock(OrganizationAccessService.class);
        when(access.capabilities(WaviEvaluationWorld.HR.userId())).thenReturn(Set.of(OrganizationAccessService.Permission.TIMESHEET_VIEW));
        ReflectionTestUtils.setField(world.service, "organizationAccessService", access);
        var viewOnly = WaviEvaluationWorld.timesheet(WaviEvaluationWorld.FORMER_REPORT, WaviEvaluationWorld.HR,
                new MyHrTimesheetPeriodStatus(LocalDate.parse("2026-10-26"), LocalDate.parse("2026-11-01"),
                        TimesheetStatus.SUBMITTED, LocalDateTime.of(2026, 11, 2, 9, 0)));
        when(world.records.allDelegatedTimesheets(WaviEvaluationWorld.HR.userId()))
                .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(viewOnly, false)));
        String count = run(world, "How many timesheets are waiting for me?", WaviTools.GET_REVIEW_QUEUE,
                Map.of("queue", "TIMESHEETS"), "Done.").toolResults();
        assertThat(count).contains("You have 3 submitted timesheets awaiting your review.").doesNotContain("delegated");
    }

    // --- Verification: calendar figures are not business figures ------------------------------------------------------

    private static WaviAnswerVerifier.Evidence queueEvidence() {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addContext("2026-11-15");
        evidence.addPeriods("2026-11-01/2026-11-30");
        evidence.addResult("You have 3 submitted timesheets awaiting your review.\n"
                + "- [P1] - Nov 2, 2026 to Nov 8, 2026, submitted Nov 9, 2026", true, List.of());
        return evidence;
    }

    @Test
    void aDatesDayMonthOrYearNeverSupportsACount() {
        var evidence = queueEvidence();
        for (String wrong : List.of("You have 11 submitted timesheets awaiting your review.",
                "You have 15 submitted timesheets awaiting your review.", "You have 30 timesheets waiting.",
                "2026 timesheets are waiting for you.", "8 timesheets are waiting for you.")) {
            assertThat(WaviAnswerVerifier.verify(wrong, evidence)).as(wrong).isNotEmpty();
        }
        for (String right : List.of("You have 3 submitted timesheets awaiting your review.",
                "[P1]'s timesheet covers Nov 2 to Nov 8 and was submitted on the 9th.",
                "Today is Nov 15; this period runs from Nov 1 to Nov 30, 2026.",
                "3 timesheets are waiting in November 2026.", "In 2026 you have 3 waiting.")) {
            assertThat(WaviAnswerVerifier.verify(right, evidence)).as(right).isEmpty();
        }
    }

    // --- Privacy: business terminology vs identifiers ----------------------------------------------------------------

    @Test
    void publicFormNamesStayReadableAndIdentifiersDoNot() {
        for (String term : List.of("Upload the DS-2019 and I-20", "ETA-9089 and I-140 for PERM", "Form I-983 training plan",
                "W-2, W-4 and SS-5", "H-1B petition, I-797 notice", "ISO-9001 audit", "Form 8843", "I983 status")) {
            assertThat(WaviDataMinimizer.minimize(term)).as(term).isEqualTo(term);
            assertThat(WaviDataMinimizer.sensitiveShape(term)).as(term).isNull();
        }
        for (String identifier : List.of("WPT-1002", "123-45-6789", "IOE1234567890", "A123456789", "N0012345678")) {
            String text = "Reference " + identifier + " on file";
            assertThat(WaviDataMinimizer.minimize(text)).as(identifier).doesNotContain(identifier)
                    .contains(WaviDataMinimizer.IDENTIFIER);
            assertThat(WaviDataMinimizer.sensitiveShape(text)).as(identifier).isNotNull();
        }
        // A date is never taken for a government ID.
        assertThat(WaviDataMinimizer.minimize("Due 2026-12-15")).isEqualTo("Due 2026-12-15");
    }

    @Test
    void anIdentifierInARecordIsFilledInLocallyNotSent() {
        Map<String, String> vault = new LinkedHashMap<>();
        String held = WaviDataMinimizer.withValuePlaceholders(
                "- I-983 | receipt IOE1234567890 | SSN 123-45-6789 | form DS-2019", vault);
        assertThat(held).contains("I-983", "DS-2019").doesNotContain("IOE1234567890").doesNotContain("123-45-6789");
        assertThat(WaviDataMinimizer.sensitiveShape(WaviDataMinimizer.minimize(held))).isNull();
        String answer = "Your I-983 receipt number is " + vault.entrySet().stream()
                .filter(entry -> entry.getValue().equals("IOE1234567890")).findFirst().orElseThrow().getKey() + ".";
        assertThat(WaviDataMinimizer.fillValuePlaceholders(answer, vault))
                .isEqualTo("Your I-983 receipt number is IOE1234567890.");
    }
}
