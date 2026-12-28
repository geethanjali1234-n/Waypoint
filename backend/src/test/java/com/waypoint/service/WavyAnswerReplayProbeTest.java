package com.waypoint.service;

import com.waypoint.config.DatabaseInitializer;
import com.waypoint.entity.Organization;
import com.waypoint.entity.User;
import com.waypoint.enums.UserRole;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opt-in and READ-ONLY: records what Wavy's real tools return from {@code waypoint_rag_test} for the answers in
 * {@code WAYPOINT_WAVY_RECORDED_DIR}, each lookup once, so {@link WavyRecordedAnswersTest} can replay them without a
 * database. Run it again after a change to a tool's text. No model is called, and nothing is written to the database.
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
@EnabledIfEnvironmentVariable(named = "WAYPOINT_WAVY_RECORDED_DIR", matches = ".+")
class WavyAnswerReplayProbeTest {

    @MockitoBean private DatabaseInitializer databaseInitializer;
    @MockitoBean private ResumeStorageMigrationService resumeStorageMigrationService;
    @MockitoBean private EventLocationMigrationService eventLocationMigrationService;
    @MockitoBean private JobLocationMigrationService jobLocationMigrationService;
    @MockitoBean private FileStorageMigrationService fileStorageMigrationService;
    @MockitoBean private MyHrCredentialDelivery credentialDelivery;

    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private MyHrChatService chatService;
    @Autowired private UserRepository userRepository;

    @Test
    void recordsWhatTheToolsReturnForEveryAnswer() {
        if (!"waypoint_rag_test".equals(mongoTemplate.getDb().getName())) {
            throw new IllegalStateException("ABORT: the recording reads waypoint_rag_test only");
        }
        List<Organization> orgs = mongoTemplate.find(new Query(Criteria.where("organizationCode").is("WRAGT")), Organization.class);
        if (orgs.size() != 1) throw new IllegalStateException("ABORT: expected the one WRAGT testing organization");
        String org = orgs.getFirst().getId();
        Map<String, User> byLogin = new LinkedHashMap<>();
        for (User user : userRepository.findByOrganizationIdAndRoleIn(org, List.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE))) {
            byLogin.put(user.getLoginId(), user);
        }
        Path folder = Path.of(System.getenv("WAYPOINT_WAVY_RECORDED_DIR"));
        List<WavyAnswerReplay.Case> cases = WavyAnswerReplay.cases(folder);
        if (cases.isEmpty()) throw new IllegalStateException("ABORT: no recorded answers in " + folder);
        LocalDate today = LocalDate.now();
        // The agent's tools are registered once the service has an agent; its model is never called.
        chatService.useAgentLoop(WaviAgentLoop.withRecordTools((system, messages, tools, allowTools, max) -> {
            throw new IllegalStateException("the recording never calls a model");
        }, ExternalRecordProcessingAuthorization.DENY_ALL, WaviAgentLoop.Settings.defaults(true), java.time.Clock.systemUTC()));
        WavyAnswerReplay.Remembering layer = new WavyAnswerReplay.Remembering(chatService.toolLayer());
        Map<String, WavyAnswerReplay.Reader> readers = new LinkedHashMap<>();
        for (WavyAnswerReplay.Case item : cases) {
            WavyAnswerReplay.Reader reader = readers.computeIfAbsent(item.login(), login -> reader(byLogin.get(login), org));
            WavyAnswerReplay.replay(item, cases, reader, layer, today);
        }
        Path file = folder.resolve("recording.json");
        new WavyAnswerReplay.Recording(today, List.copyOf(readers.values()), layer.outcomes.entrySet().stream()
                .map(entry -> new WavyAnswerReplay.Lookup(entry.getKey(), entry.getValue())).toList()).write(file);
        System.out.println("WAVY_PROBE_REPORT " + file + " lookups=" + layer.outcomes.size() + " cases=" + cases.size());
    }

    private WavyAnswerReplay.Reader reader(User user, String org) {
        VerifiedMyHrActor actor = TestActors.actor(user.getId(), org, user.getRole());
        return new WavyAnswerReplay.Reader(user.getLoginId(), user.getRole(), user.getId(), org,
                ReflectionTestUtils.invokeMethod(chatService, "agentPeople", actor),
                ReflectionTestUtils.invokeMethod(chatService, "organizationNamesForMasking", actor),
                ReflectionTestUtils.invokeMethod(chatService, "delegatedAccessNote", actor),
                chatService.toolLayer().capabilitiesOf(actor).stream().map(Enum::name).sorted().toList());
    }
}
