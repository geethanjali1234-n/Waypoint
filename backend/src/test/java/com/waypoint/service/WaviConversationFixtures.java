package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.when;

/**
 * Synthetic records for the multi-turn conversation regressions ({@code wavi-eval/conversations-*.json}). Every name
 * and record is invented. The evaluation clock is 2026-11-05 ({@link WaviEvaluationWorld#NOW}).
 *
 * <p>Each service returns what its real counterpart returns for that caller: an Employee's timesheet list holds only
 * their own records; HR and Company Admin lists also hold the records they review. Wavi's own filters must still keep
 * each role inside its scope - the fixture deliberately includes records outside it.
 */
final class WaviConversationFixtures {

    private WaviConversationFixtures() { }

    static void install(WaviEvaluationWorld world, String name) {
        if (!"v1".equals(name)) throw new IllegalArgumentException("unknown conversation fixture: " + name);
        String employee = WaviEvaluationWorld.EMPLOYEE.userId();
        String hr = WaviEvaluationWorld.HR.userId();
        String admin = WaviEvaluationWorld.ADMIN.userId();

        // --- Timesheets ------------------------------------------------------------------------------------------
        List<TimesheetResponse> employeeOwn = ownTimesheets(employee, WaviEvaluationWorld.EMPLOYEE.name(), hr);
        List<TimesheetResponse> hrOwn = ownTimesheets(hr, WaviEvaluationWorld.HR.name(), admin);
        List<TimesheetResponse> reviewed = List.of(
                // HR's direct reports, assigned to HR: approved 20 days ago, approved 2 days ago, pending 16 days.
                sheet("T-N1", "dir-n1", "Nina Park", hr, LocalDate.of(2026, 10, 5), TimesheetStatus.APPROVED,
                        LocalDate.of(2026, 10, 13).atTime(9, 0), hr, LocalDate.of(2026, 10, 16).atTime(15, 0)),
                sheet("T-N2", "dir-n2", "Omar Haddad", hr, LocalDate.of(2026, 10, 26), TimesheetStatus.APPROVED,
                        LocalDate.of(2026, 11, 2).atTime(9, 0), hr, LocalDate.of(2026, 11, 3).atTime(15, 0)),
                sheet("T-N4", "dir-n4", "Raj Malik", hr, LocalDate.of(2026, 10, 12), TimesheetStatus.SUBMITTED,
                        LocalDate.of(2026, 10, 20).atTime(9, 0), null, null),
                // Another manager's report: in the organization, outside HR's scope. Approved 30 days ago.
                sheet("T-N5", "dir-n5", "Paul Kent", "dir-m2", LocalDate.of(2026, 9, 28), TimesheetStatus.APPROVED,
                        LocalDate.of(2026, 10, 5).atTime(9, 0), "dir-m2", LocalDate.of(2026, 10, 6).atTime(15, 0)));
        when(world.timesheets.listForUser(employee)).thenReturn(employeeOwn);
        when(world.timesheets.listForUser(hr)).thenReturn(concat(hrOwn, reviewed));
        when(world.timesheets.listForUser(admin)).thenReturn(concat(concat(employeeOwn, hrOwn), reviewed));

        // --- Directory -------------------------------------------------------------------------------------------
        List<EmployeeSummaryResponse> organization = List.of(
                person("dir-m1", "Meera Iyer", "HR", "HR Manager", null),
                person("dir-m2", "Tomas Berg", "HR", "HR Manager", null),
                person("dir-n1", "Nina Park", "EMPLOYEE", "Software Engineer", "Meera Iyer"),
                person("dir-n2", "Omar Haddad", "EMPLOYEE", "Software Engineer", "Meera Iyer"),
                person("dir-n3", "Lena Fox", "EMPLOYEE", "Software Engineer", "Meera Iyer"),
                person("dir-n4", "Raj Malik", "EMPLOYEE", "Developer", "Meera Iyer"),
                person("dir-n6", "Ida Stone", "EMPLOYEE", "QA Engineer", "Meera Iyer"),
                person("dir-n5", "Paul Kent", "EMPLOYEE", "Software Engineer", "Tomas Berg"));
        // HR's scope: their active direct reports only (Lena Fox, Ida Stone and Paul Kent are outside it).
        List<EmployeeSummaryResponse> hrScope = List.of(organization.get(2), organization.get(3), organization.get(5));
        when(world.employees.list(admin)).thenReturn(organization);
        when(world.employees.list(hr)).thenReturn(hrScope);

        // --- Document requests -----------------------------------------------------------------------------------
        List<DocumentRequestResponse> requests = List.of(
                request("D-1", "dir-n1", "Nina Park", hr, DocumentRequestStatus.PENDING, "Offer Letter"),
                request("D-2", "dir-n1", "Nina Park", hr, DocumentRequestStatus.SUBMITTED, "Experience Letter"),
                request("D-3", "dir-n2", "Omar Haddad", "hr-other", DocumentRequestStatus.PENDING, "Salary Verification"),
                request("D-4", "dir-n3", "Lena Fox", hr, DocumentRequestStatus.FULFILLED, "Employment Verification"),
                request("D-5", null, null, hr, DocumentRequestStatus.PENDING, "PERM"));
        when(world.documents.list(admin)).thenReturn(requests);
        when(world.documents.list(hr)).thenReturn(requests);
        when(world.documents.list(employee)).thenReturn(List.of());
    }

    /**
     * One person's own timesheets: two awaiting review (the newer submitted 2026-11-02), one approved 11 days ago by
     * their reporting manager, and a draft for the current week.
     */
    private static List<TimesheetResponse> ownTimesheets(String userId, String name, String manager) {
        return List.of(
                sheet("T-" + userId + "-S1", userId, name, manager, LocalDate.of(2026, 10, 26), TimesheetStatus.SUBMITTED,
                        LocalDate.of(2026, 11, 2).atTime(9, 0), null, null),
                sheet("T-" + userId + "-S2", userId, name, manager, LocalDate.of(2026, 10, 19), TimesheetStatus.SUBMITTED,
                        LocalDate.of(2026, 10, 26).atTime(9, 0), null, null),
                sheet("T-" + userId + "-A1", userId, name, manager, LocalDate.of(2026, 10, 12), TimesheetStatus.APPROVED,
                        LocalDate.of(2026, 10, 19).atTime(9, 0), manager, LocalDate.of(2026, 10, 25).atTime(15, 0)),
                sheet("T-" + userId + "-D1", userId, name, manager, LocalDate.of(2026, 11, 2), TimesheetStatus.DRAFT,
                        null, null, null));
    }

    private static TimesheetResponse sheet(String id, String userId, String name, String managerUserId, LocalDate start,
                                           TimesheetStatus status, LocalDateTime submitted, String reviewedBy,
                                           LocalDateTime reviewed) {
        LocalDateTime saved = start.plusDays(2).atTime(17, 0);
        return new TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, managerUserId, null, "Manager Example",
                start, start.plusDays(6), List.of(), BigDecimal.valueOf(40), List.of(), status, submitted, saved, saved,
                reviewedBy, reviewed, null, null);
    }

    private static EmployeeSummaryResponse person(String id, String name, String type, String title, String manager) {
        return new EmployeeSummaryResponse(id, id.toUpperCase(), name, type, null, null, title, null,
                LocalDate.of(2025, 1, 6), manager, null);
    }

    private static DocumentRequestResponse request(String id, String byId, String byName, String forId,
                                                   DocumentRequestStatus status, String title) {
        return new DocumentRequestResponse(id, byId, null, null, null, null, null, null, byName, UserRole.EMPLOYEE, forId,
                null, null, UserRole.HR, RequestedDocumentType.OFFER_LETTER, title, List.of(), null, null, null, null,
                List.of(), List.of(), null, status, null, null, null, null, null, null,
                LocalDateTime.of(2026, 11, 1, 9, 0), null, null, null, false);
    }

    private static <T> List<T> concat(List<T> first, List<T> second) {
        List<T> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }
}
