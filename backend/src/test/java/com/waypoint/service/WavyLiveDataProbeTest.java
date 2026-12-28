package com.waypoint.service;

import com.waypoint.config.DatabaseInitializer;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.Organization;
import com.waypoint.entity.User;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opt-in, READ-ONLY probe of what Wavy's tools return for real accounts in {@code waypoint_rag_test}, beside the same
 * figures computed independently with the Timesheets page's own rules. No model is called (the agent loop's model is a
 * stub that fails if used), no chat is held (nothing is stored), and only list/read tools run. The report is written
 * outside the repository ({@code WAYPOINT_WAVY_PROBE_REPORT_DIR}).
 */
@SpringBootTest(properties = {
        "JWT_SECRET=test-only-waypoint-jwt-secret-that-is-long-enough",
        "MAIL_ENABLED=false",
        "MYHR_DEV_CREDENTIALS_ENABLED=false",
        "MYHR_DEV_CREDENTIALS_OPEN_TERMINAL=false",
        "MYHR_DEV_PROVISIONING_ENABLED=false",
        "PAYROLL_READINESS_AUTOMATIC_REMINDERS_ENABLED=false",
        "DOCUMENT_REQUEST_REMINDERS_ENABLED=false",
        "DATABASE_INITIALIZER_ENABLED=false",
        "waypoint.startup.document-request-index-initializer.enabled=false",
        "MONGODB_AUTO_INDEX_CREATION=false",
        "GOOGLE_EMAIL_ENABLED=false"
})
@EnabledIfEnvironmentVariable(named = "WAYPOINT_WAVY_PROBE", matches = "(?i:true)")
@EnabledIfEnvironmentVariable(named = "MONGODB_DATABASE", matches = "waypoint_rag_test")
@EnabledIfEnvironmentVariable(named = "MONGODB_URI", matches = ".+")
@EnabledIfEnvironmentVariable(named = "WAYPOINT_WAVY_PROBE_REPORT_DIR", matches = ".+")
class WavyLiveDataProbeTest {

    @MockitoBean private DatabaseInitializer databaseInitializer;
    @MockitoBean private ResumeStorageMigrationService resumeStorageMigrationService;
    @MockitoBean private EventLocationMigrationService eventLocationMigrationService;
    @MockitoBean private JobLocationMigrationService jobLocationMigrationService;
    @MockitoBean private FileStorageMigrationService fileStorageMigrationService;
    @MockitoBean private MyHrCredentialDelivery credentialDelivery;

    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private MyHrChatService chatService;
    @Autowired private TimesheetService timesheetService;
    @Autowired private UserRepository userRepository;
    @Autowired private EmployeeProfileRepository profileRepository;
    @Autowired private OrganizationAccessService organizationAccessService;

    private final StringBuilder report = new StringBuilder();

    @Test
    void readsWhatWavyToolsReturnBesideThePagesOwnFigures() throws Exception {
        if (!"waypoint_rag_test".equals(mongoTemplate.getDb().getName())) {
            throw new IllegalStateException("ABORT: the probe reads waypoint_rag_test only");
        }
        List<Organization> orgs = mongoTemplate.find(new Query(Criteria.where("organizationCode").is("WRAGT")), Organization.class);
        if (orgs.size() != 1) throw new IllegalStateException("ABORT: expected the one WRAGT testing organization");
        String org = orgs.getFirst().getId();
        // The model is never called: a stub that fails if anything asks it.
        chatService.useAgentLoop(WaviAgentLoop.withRecordTools((system, messages, tools, allowTools, max) -> {
            throw new IllegalStateException("the probe never calls a model");
        }, ExternalRecordProcessingAuthorization.DENY_ALL, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));

        Map<String, User> users = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (User user : userRepository.findByOrganizationIdAndRoleIn(org, List.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE))) {
            users.put(user.getId(), user);
            EmployeeProfile profile = profileRepository.findByUserId(user.getId()).orElse(null);
            names.put(user.getId(), profile == null ? "Company Admin (" + user.getLoginId() + ")"
                    : (profile.getFirstName() + " " + profile.getLastName()).trim());
        }
        LocalDate today = LocalDate.now();
        for (User user : users.values()) {
            String name = names.get(user.getId());
            // An employee with any Delegated Access grant: what they see and may review through it.
            boolean delegate = user.getRole() == UserRole.EMPLOYEE && hasGrant(user.getId());
            boolean probe = user.getRole() == UserRole.COMPANY_ADMIN || "TEST HR".equalsIgnoreCase(name)
                    || name.toLowerCase().startsWith("daniel") || name.equalsIgnoreCase("alex morgan") || delegate;
            if (!probe) continue;
            VerifiedMyHrActor actor = TestActors.actor(user.getId(), org, user.getRole());
            section("=== " + user.getRole() + " " + name + " ===");
            pageFigures(actor, names);
            run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "output", "AGGREGATE"));
            run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "status", "REJECTED", "output", "AGGREGATE"));
            run(actor, today, "get_timesheets", Map.of("week", "2026-12-01"));
            run(actor, today, "get_timesheets", Map.of("period", "2026-12-01/2026-12-07", "output", "AGGREGATE"));
            // Week by week, month against month, and each day with its weekday and entry type.
            run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "groupBy", "WEEK", "output", "AGGREGATE"));
            run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "compareTo", "2026-10-01/2026-10-31",
                    "output", "AGGREGATE"));
            if (user.getRole() == UserRole.EMPLOYEE) {
                run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "detail", "DAILY"));
            }
            // Payroll by the month whose work it covers, and one status's hours beside the all-status Hours Overview.
            if (user.getRole() != UserRole.EMPLOYEE) run(actor, today, "get_payroll", Map.of("workMonth", "2026-11"));
            run(actor, today, "get_timesheets", Map.of("period", "2026-11-01/2026-11-30", "status", "SUBMITTED"));
            if (delegate) {
                section("(delegated access: " + organizationAccessService.capabilities(user.getId()) + ")");
                run(actor, today, "get_review_queue", Map.of("queue", "TIMESHEETS", "detail", "LIST"));
                run(actor, today, "get_timesheets", Map.of("status", "SUBMITTED", "waitingOn", "ME"));
            }
            run(actor, today, "get_work_totals", Map.of());
            if (user.getRole() != UserRole.EMPLOYEE) run(actor, today, "get_review_queue", Map.of("detail", "LIST"));
            run(actor, today, "get_document_requests", Map.of("status", "OPEN"));
            run(actor, today, "get_people", Map.of());
            if (user.getRole() == UserRole.COMPANY_ADMIN) run(actor, today, "get_workforce_report", Map.of());
        }
        run(TestActors.actor(users.keySet().iterator().next(), org, users.values().iterator().next().getRole()), today,
                "explain_term", Map.of("term", "HOURS_OVERVIEW"));
        Path dir = Path.of(System.getenv("WAYPOINT_WAVY_PROBE_REPORT_DIR"));
        Files.createDirectories(dir);
        Path out = dir.resolve("wavy-probe-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".txt");
        Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
        System.out.println("WAVY_PROBE_REPORT " + out);
    }

    /** The Timesheets page's own figures: team view (non-drafts; a non-admin's own excluded), start date in range. */
    private void pageFigures(VerifiedMyHrActor actor, Map<String, String> names) {
        List<TimesheetResponse> all = timesheetService.listForUser(actor.userId());
        List<TimesheetResponse> team = all.stream().filter(sheet -> sheet.status() != TimesheetStatus.DRAFT)
                .filter(sheet -> actor.role() == UserRole.COMPANY_ADMIN || !actor.userId().equals(sheet.employeeUserId()))
                .toList();
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        List<TimesheetResponse> november = team.stream().filter(sheet -> sheet.periodStartDate() != null
                && !sheet.periodStartDate().isBefore(from) && !sheet.periodStartDate().isAfter(to)).toList();
        Map<TimesheetStatus, BigDecimal> byStatus = new LinkedHashMap<>();
        Map<TimesheetStatus, Integer> countByStatus = new LinkedHashMap<>();
        for (TimesheetResponse sheet : november) {
            byStatus.merge(sheet.status(), sheet.totalHours() == null ? BigDecimal.ZERO : sheet.totalHours(), BigDecimal::add);
            countByStatus.merge(sheet.status(), 1, Integer::sum);
        }
        section("PAGE (team view, start date in 2026-11-01..2026-11-30): " + november.size() + " timesheets; by status "
                + countByStatus + "; hours on those rows by status " + byStatus
                + "; own records visible: " + all.stream().filter(s -> actor.userId().equals(s.employeeUserId())).count());
        List<String> week = new ArrayList<>();
        for (TimesheetResponse sheet : all) {
            if (LocalDate.of(2026, 11, 30).equals(sheet.periodStartDate())) {
                week.add(names.getOrDefault(sheet.employeeUserId(), sheet.employeeName()) + " " + sheet.periodStartDate() + ".."
                        + sheet.periodEndDate() + " " + sheet.status() + " " + sheet.totalHours() + " h");
            }
        }
        section("PAGE (records for the week 2026-11-30..2026-12-06): " + week);
    }

    private void run(VerifiedMyHrActor actor, LocalDate today, String tool, Map<String, Object> input) {
        WaviToolLayer layer = chatService.toolLayer();
        WaviTool found = layer.registry().find(tool).orElse(null);
        if (found == null) {
            section("--- " + tool + " " + input + ": not registered");
            return;
        }
        WaviRouterDecision.Intent intent = switch (found.dataClass()) {
            case PERSONAL, ORG_AGGREGATE -> WaviRouterDecision.Intent.RECORD_LOOKUP;
            case POLICY -> WaviRouterDecision.Intent.POLICY;
            case PUBLIC_APP -> WaviRouterDecision.Intent.EXPLAIN;
        };
        WaviRouterDecision decision = new WaviRouterDecision(intent, tool, input, WaviRouterDecision.Confidence.HIGH,
                List.of(), null, WaviRouterDecision.Source.CLAUDE);
        try {
            WaviToolLayer.Outcome outcome = layer.execute(decision, actor, today, "probe");
            section("--- " + tool + " " + input + " executed=" + outcome.executed());
            section(outcome.result() == null ? "(no result)" : WaviDataMinimizer.named(outcome.result().text()));
        } catch (RuntimeException failure) {
            section("--- " + tool + " " + input + " FAILED " + failure.getClass().getSimpleName());
        }
    }

    /** Whether an account holds any Delegated Access grant; an account Waypoint refuses (inactive) holds none usable. */
    private boolean hasGrant(String userId) {
        try {
            return !organizationAccessService.capabilities(userId).isEmpty();
        } catch (RuntimeException refused) {
            return false;
        }
    }

    private void section(String text) {
        report.append(text).append('\n');
    }
}
