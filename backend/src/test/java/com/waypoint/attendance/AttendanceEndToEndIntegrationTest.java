package com.waypoint.attendance;

import com.waypoint.config.DatabaseInitializer;
import com.waypoint.config.AttendanceIndexConfig;
import com.waypoint.entity.*;
import com.waypoint.enums.*;
import com.waypoint.repository.*;
import com.waypoint.security.JwtService;
import com.waypoint.service.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.data.mongodb.auto-index-creation=false",
        "MAIL_HOST=localhost", "MAIL_USERNAME=test", "MAIL_PASSWORD=test",
        "R2_ENABLED=false", "waypoint.documents.r2.enabled=false",
        "waypoint.documents.local.root=target/attendance-integration-store",
        "waypoint.startup.database-initializer.enabled=false",
        "waypoint.startup.resume-storage-migration.enabled=false",
        "waypoint.startup.file-storage-migration.enabled=false",
        "waypoint.startup.object-storage-migration.enabled=false",
        "waypoint.startup.event-location-migration.enabled=false",
        "waypoint.startup.job-location-migration.enabled=false",
        "waypoint.attendance.overdue-minutes=720",
        "JWT_SECRET=attendance-integration-secret-that-is-long-enough"
})
@AutoConfigureMockMvc
@TestMethodOrder(OrderAnnotation.class)
class AttendanceEndToEndIntegrationTest { // Real MongoDB-backed Spring integration coverage.
    private static final String DB = "waypoint_attendance_it_" + System.currentTimeMillis();

    @DynamicPropertySource
    static void mongo(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", () -> "mongodb://127.0.0.1:27017/" + DB);
        registry.add("spring.mongodb.database", () -> DB);
    }

    @MockitoBean DatabaseInitializer databaseInitializer;
    @MockitoBean(name = "documentRequestIndexInitializer") ApplicationRunner documentRequestIndexInitializer;
    @MockitoBean ResumeStorageMigrationService resumeStorageMigrationService;
    @MockitoBean EventLocationMigrationService eventLocationMigrationService;
    @MockitoBean JobLocationMigrationService jobLocationMigrationService;
    @MockitoBean FileStorageMigrationService fileStorageMigrationService;

    @Autowired MockMvc mvc;
    @Autowired MongoTemplate mongo;
    @Autowired JwtService jwt;
    @Autowired UserRepository users;
    @Autowired OrganizationRepository organizations;
    @Autowired EmployeeProfileRepository profiles;
    @Autowired AttendanceCampusRepository campuses;
    @Autowired AttendanceRepresentativeAssignmentRepository assignments;
    @Autowired AttendanceSessionRepository sessions;
    @Autowired AttendanceCorrectionAuditRepository corrections;
    @Autowired EmployeeBiometricEnrollmentRepository enrollments;
    @Autowired EmployeeBiometricEnrollmentAuditRepository enrollmentAudit;
    @Autowired FaceVerificationAttemptRepository faceAttempts;
    @Autowired AttendanceIndexConfig attendanceIndexConfig;

    private String org1;
    private String org2;
    private User admin;
    private User representative;
    private User employee;
    private User otherOrgEmployee;
    private String campusId;
    private String assignmentId;
    private String openSessionId;

    @BeforeEach
    void cleanAndSeed() {
        mongo.getDb().drop();
        org1 = organizations.save(Organization.builder().organizationCode("AIT1").organizationName("Attendance Test One").organizationEmail("ait1@example.test").status(OrganizationStatus.ACTIVE).build()).getId();
        org2 = organizations.save(Organization.builder().organizationCode("AIT2").organizationName("Attendance Test Two").organizationEmail("ait2@example.test").status(OrganizationStatus.ACTIVE).build()).getId();
        admin = user("admin-it", "admin@ait1.test", org1, UserRole.COMPANY_ADMIN);
        representative = user("rep-it", "rep@ait1.test", org1, UserRole.EMPLOYEE);
        employee = user("employee-it", "employee@ait1.test", org1, UserRole.EMPLOYEE);
        otherOrgEmployee = user("employee-other-it", "employee@ait2.test", org2, UserRole.EMPLOYEE);
        profiles.save(profile(representative, "E-REP", "Representative Test"));
        profiles.save(profile(employee, "E-001", "Employee Test"));
        profiles.save(profile(otherOrgEmployee, "E-OTHER", "Other Org Employee"));
        try { attendanceIndexConfig.run(null); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @AfterAll
    static void cleanupDatabase(@Autowired MongoTemplate template) {
        template.getDb().drop();
    }

    @Test @Order(1)
    void authenticatedWorkflowPersistsAndReportsAttendance() throws Exception {
        campusId = createCampus(adminToken());
        assignmentId = createAssignment(adminToken(), representative.getId(), "TCS", "Austin");
        assertThat(campusId).isNotBlank(); assertThat(assignmentId).isNotBlank();
        assertThat(assignments.findById(assignmentId)).isPresent();

        get("/api/myhr/attendance/representatives/me", representativeToken()).andExpect(status().isOk());
        get("/api/myhr/attendance/employees/search?q=Employee", representativeToken()).andExpect(status().isOk()).andReturn();
        MvcResult tapIn = post("/api/myhr/attendance/events/tap-in", representativeToken(), "{" +
                "\"employeeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andReturn();
        assertThat(tapIn.getResponse().getStatus()).isEqualTo(201);
        openSessionId = sessions.findByOrganizationIdAndEmployeeUserIdAndStatus(org1, employee.getId(), AttendanceSessionStatus.OPEN).orElseThrow().getId();
        AttendanceSession opened = sessions.findById(openSessionId).orElseThrow();
        assertThat(opened.getCampusTimezone()).isEqualTo("America/Chicago");
        assertThat(opened.getAttendanceDate()).isEqualTo(LocalDate.now(ZoneId.of("America/Chicago")));
        post("/api/myhr/attendance/events/" + openSessionId + "/tap-out", representativeToken(), null).andExpect(status().isOk());
        AttendanceSession closed = sessions.findById(openSessionId).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(AttendanceSessionStatus.COMPLETED);
        assertThat(closed.getDurationMinutes()).isNotNull();
        get("/api/myhr/attendance/events?startDate=2026-01-01&endDate=2027-01-01", adminToken()).andExpect(status().isOk());
        get("/api/myhr/attendance/summary?startDate=2026-01-01&endDate=2027-01-01", adminToken()).andExpect(status().isOk());
    }

    @Test @Order(2)
    void manualTapOutPersistsImmutableCorrectionAudit() throws Exception {
        campusId = createCampus(adminToken()); createAssignment(adminToken(), representative.getId(), "TCS", "Austin");
        post("/api/myhr/attendance/events/tap-in", representativeToken(), "{\"employeeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andExpect(status().isCreated());
        openSessionId = sessions.findByOrganizationIdAndEmployeeUserIdAndStatus(org1, employee.getId(), AttendanceSessionStatus.OPEN).orElseThrow().getId();
        Instant manualTapOutAt = sessions.findById(openSessionId).orElseThrow().getTapInAt().plusSeconds(1);
        Thread.sleep(1500);
        post("/api/myhr/attendance/events/" + openSessionId + "/manual-tap-out", adminToken(), "{\"tapOutAt\":\"" + manualTapOutAt + "\",\"reason\":\"Forgot to tap out\"}").andExpect(status().isOk());
        AttendanceSession session = sessions.findById(openSessionId).orElseThrow();
        assertThat(session.getStatus()).isEqualTo(AttendanceSessionStatus.MANUALLY_CLOSED);
        assertThat(corrections.findAll()).hasSize(1);
        assertThat(corrections.findAll().get(0).getReason()).isEqualTo("Forgot to tap out");
    }

    @Test @Order(3)
    void securityAndDuplicateRequestsAreRejected() throws Exception {
        createCampus(adminToken()); createAssignment(adminToken(), representative.getId(), "TCS", "Austin");
        post("/api/myhr/attendance/representatives", employeeToken(), "{\"representativeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andExpect(status().isForbidden());
        post("/api/myhr/attendance/events/tap-in", employeeToken(), "{\"employeeUserId\":\"" + representative.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andExpect(status().isBadRequest());
        post("/api/myhr/attendance/events/tap-in", representativeToken(), "{\"employeeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"Wipro\",\"campusName\":\"Austin\"}").andExpect(status().isForbidden());
        post("/api/myhr/attendance/events/tap-in", representativeToken(), "{\"employeeUserId\":\"" + otherOrgEmployee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andExpect(status().isForbidden());
    }

    @Test @Order(4)
    void indexesExistAndConcurrentTapInsAllowOneOpenSession() throws Exception {
        createCampus(adminToken()); createAssignment(adminToken(), representative.getId(), "TCS", "Austin");
        post("/api/myhr/attendance/events/tap-in", representativeToken(), "{\"employeeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andExpect(status().isCreated());
        Set<String> names = mongo.getCollection("attendance_sessions").listIndexes().map(d -> d.getString("name")).into(new HashSet<>());
        assertThat(names).contains("attendance_one_open_session_per_employee", "attendance_reporting_scope");
        sessions.deleteAll();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Integer>> results = pool.invokeAll(List.of(() -> tapInStatus(), () -> tapInStatus())); pool.shutdown();
        List<Integer> statuses = results.stream().map(f -> { try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); } }).toList();
        assertThat(statuses).contains(201); assertThat(statuses.stream().filter(s -> s == 400).count()).isEqualTo(1);
        assertThat(sessions.findByOrganizationIdAndEmployeeUserIdAndStatus(org1, employee.getId(), AttendanceSessionStatus.OPEN)).isPresent();
    }

    @Test @Order(5)
    void authenticatedEnrollmentConsentWithdrawalPersistsImmutableAuditHistory() throws Exception {
        String start = "{\"employeeUserId\":\"" + employee.getId() + "\",\"consentPolicyVersion\":\"policy-v1\",\"retentionPolicyReference\":\"retention-v1\"}";
        post("/api/myhr/attendance/enrollments", adminToken(), start).andExpect(status().isOk());
        var enrollment = enrollments.findByOrganizationIdAndEmployeeUserIdOrderByCreatedAtDesc(org1, employee.getId()).get(0);
        assertThat(enrollment.getEnrollmentStatus()).isEqualTo("PENDING_CONSENT");
        assertThat(enrollmentAudit.findByOrganizationIdAndEmployeeUserIdOrderByTimestampDesc(org1, employee.getId())).hasSize(1);

        post("/api/myhr/attendance/enrollments/consent", employeeToken(), "{\"enrollmentId\":\"" + enrollment.getId() + "\",\"action\":\"ACCEPT\",\"policyVersion\":\"policy-v1\"}").andExpect(status().isOk());
        enrollment = enrollments.findById(enrollment.getId()).orElseThrow();
        assertThat(enrollment.getEnrollmentStatus()).isEqualTo("READY_FOR_CAPTURE");
        assertThat(enrollment.getConsentStatus()).isEqualTo("CONSENTED");

        post("/api/myhr/attendance/enrollments/" + enrollment.getId() + "/withdraw", employeeToken(), null).andExpect(status().isOk());
        enrollment = enrollments.findById(enrollment.getId()).orElseThrow();
        assertThat(enrollment.getEnrollmentStatus()).isEqualTo("REVOKED");
        assertThat(enrollment.getConsentStatus()).isEqualTo("WITHDRAWN");
        assertThat(enrollmentAudit.findByOrganizationIdAndEmployeeUserIdOrderByTimestampDesc(org1, employee.getId())).hasSize(3);

        post("/api/myhr/attendance/enrollments", employeeToken(), start).andExpect(status().isForbidden());
        post("/api/myhr/attendance/enrollments", adminToken(), "{\"employeeUserId\":\"" + otherOrgEmployee.getId() + "\",\"consentPolicyVersion\":\"policy-v1\",\"retentionPolicyReference\":\"retention-v1\"}").andExpect(status().isForbidden());
        post("/api/myhr/attendance/enrollments/consent", adminToken(), "{\"enrollmentId\":\"" + enrollment.getId() + "\",\"action\":\"ACCEPT\",\"policyVersion\":\"policy-v1\"}").andExpect(status().isForbidden());
    }

    @Test @Order(6)
    void concurrentCancellationAllowsOnlyOneTerminalTransition() throws Exception {
        Instant now = Instant.now();
        FaceVerificationAttempt attempt = faceAttempts.save(FaceVerificationAttempt.builder().organizationId(org1).representativeUserId(representative.getId()).employeeUserId(employee.getId()).vendorName("TCS").campusName("Austin").status("PENDING").reasonCode("PROVIDER_NOT_CONFIGURED").createdAt(now).updatedAt(now).expiresAt(now.plusSeconds(60)).build());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Integer>> results = pool.invokeAll(List.of(() -> cancelStatus(attempt.getId()), () -> cancelStatus(attempt.getId())));
        pool.shutdown();
        assertThat(results.stream().map(f -> { try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); } }).toList()).allMatch(s -> s == 200);
        assertThat(faceAttempts.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    }

    private int cancelStatus(String id) throws Exception { return post("/api/myhr/attendance/face-verification/attempts/" + id + "/cancel", representativeToken(), null).andReturn().getResponse().getStatus(); }

    private int tapInStatus() throws Exception { return post("/api/myhr/attendance/events/tap-in", representativeToken(), "{\"employeeUserId\":\"" + employee.getId() + "\",\"vendorName\":\"TCS\",\"campusName\":\"Austin\"}").andReturn().getResponse().getStatus(); }
    private String createCampus(String token) throws Exception { post("/api/myhr/attendance/campuses", token, "{\"name\":\"Austin\",\"timezone\":\"America/Chicago\"}").andExpect(status().isCreated()); return campuses.findByOrganizationIdAndNameIgnoreCase(org1, "Austin").orElseThrow().getId(); }
    private String createAssignment(String token, String rep, String vendor, String campus) throws Exception { post("/api/myhr/attendance/representatives", token, "{\"representativeUserId\":\"" + rep + "\",\"vendorName\":\"" + vendor + "\",\"campusName\":\"" + campus + "\"}").andExpect(status().isCreated()); return assignments.findByRepresentativeUserIdAndOrganizationIdAndActiveTrue(rep, org1).get(0).getId(); }
    private ResultActions get(String url, String token) throws Exception { return mvc.perform(MockMvcRequestBuilders.get(url).header("Authorization", "Bearer " + token)); }
    private ResultActions post(String url, String token, String body) throws Exception { var req = MockMvcRequestBuilders.post(url).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON); if (body != null) req.content(body); return mvc.perform(req); }
    private String adminToken() { return jwt.generateToken(admin.getId(), admin.getEmail(), admin.getRole().name()); }
    private String representativeToken() { return jwt.generateToken(representative.getId(), representative.getEmail(), representative.getRole().name()); }
    private String employeeToken() { return jwt.generateToken(employee.getId(), employee.getEmail(), employee.getRole().name()); }
    private User user(String id,String email,String org,UserRole role){ return users.save(User.builder().id(id).email(email).loginId(id).organizationId(org).role(role).accountStatus(AccountStatus.ACTIVE).isEmailVerified(true).mustChangePassword(false).build()); }
    private EmployeeProfile profile(User user,String employeeId,String name){ return EmployeeProfile.builder().userId(user.getId()).organizationId(user.getOrganizationId()).employeeId(employeeId).name(name).firstName(name).build(); }
}
