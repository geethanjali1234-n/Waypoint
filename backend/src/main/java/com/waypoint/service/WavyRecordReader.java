package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrDocumentRequestQueueSummary;
import com.waypoint.dto.myhr.ProfileChangeRequestResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.entity.DocumentRequest;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.ProfileChangeStatus;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/**
 * The record reads only Wavy needs, built on the pages' own services so that what a user may see stays decided there.
 * Nothing here writes, and no other module uses it.
 */
@Service
@RequiredArgsConstructor
public class WavyRecordReader {
    /** The page size of the services' delegated lists. */
    private static final int PAGE = 25;
    private static final Set<UserRole> MY_HR = Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);

    private final MyHrAuthenticatedUserService authentication;
    private final TimesheetService timesheets;
    private final DocumentRequestService documents;
    private final ProfileChangeRequestService profileChanges;
    private final EmployeeProfileRepository profiles;
    private final ReportingAssignmentRepository assignments;
    private final MongoTemplate mongo;

    /** Every timesheet a delegated grant shows this user: the Delegated Access page's list, all pages. */
    public List<TimesheetService.DelegatedTimesheet> allDelegatedTimesheets(String actorId) {
        return allPages(page -> timesheets.delegatedTimesheets(actorId, page), item -> item.timesheet().id());
    }

    /**
     * The submitted timesheets this user may approve or reject now: a Company Admin any but their own, HR their current
     * direct reports', and whatever a delegated review grant adds (as TimesheetService marks it).
     */
    public Set<String> reviewableSubmittedIds(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        Set<String> ids = new LinkedHashSet<>();
        if (actor.role() != UserRole.EMPLOYEE) {
            Set<String> reports = actor.role() == UserRole.HR ? directReports(actor) : null;
            for (TimesheetResponse sheet : timesheets.listForUser(actorId)) {
                if (sheet.status() == TimesheetStatus.SUBMITTED && sheet.id() != null
                        && !actor.userId().equals(sheet.employeeUserId())
                        && (reports == null || reports.contains(sheet.employeeUserId()))) ids.add(sheet.id());
            }
        }
        for (var item : allDelegatedTimesheets(actorId)) {
            if (item.canReview() && item.timesheet().id() != null) ids.add(item.timesheet().id());
        }
        return ids;
    }

    /** The active direct reports, read as TimesheetService's review rule reads them. */
    private Set<String> directReports(MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor) {
        List<ReportingAssignment> rows = assignments
                .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                        actor.organizationId(), actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER);
        if (rows.isEmpty()) rows = assignments.findByReportingManagerUserId(actor.userId());
        return rows.stream().filter(row -> Boolean.TRUE.equals(row.getIsActive())
                        && actor.organizationId().equals(row.getOrganizationId()))
                .map(ReportingAssignment::getEmployeeUserId).collect(Collectors.toSet());
    }

    /** The pending profile change requests this user may decide: those on their own review list. */
    public Set<String> decidablePendingIds(String actorId) {
        return profileChanges.listForAdmin(actorId).stream()
                .filter(request -> request.status() == ProfileChangeStatus.PENDING && request.id() != null)
                .map(ProfileChangeRequestResponse::id).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** One employee profile's recorded hourly rate (null when none is recorded). */
    public record RecordedCompensation(String userId, String employeeId, String name, BigDecimal hourlyRate) {
    }

    /** The hourly rates recorded on the organization's profiles. Company Admin only; no delegated grant includes pay. */
    public List<RecordedCompensation> recordedCompensation(String actorId) {
        var actor = authentication.require(actorId, Set.of(UserRole.COMPANY_ADMIN), false);
        return profiles.findByOrganizationId(actor.organizationId()).stream()
                .filter(profile -> profile != null && actor.organizationId().equals(profile.getOrganizationId()))
                .map(profile -> new RecordedCompensation(profile.getUserId(), profile.getEmployeeId(), profile.getName(),
                        profile.getHourlyRate()))
                .sorted(Comparator.comparing(RecordedCompensation::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    public record DelegatedDocumentRecord(String requestId, String title, String subjectUserId, String employeeName,
                                          RequestedDocumentType documentType, DocumentRequestStatus status,
                                          String direction, LocalDateTime requestedAt,
                                          LocalDateTime fulfilledAt, boolean canDownload) {
    }

    /**
     * Every document a delegated grant shows this user: the Delegated Access page's list, all pages, with the type,
     * status and dates of exactly those requests.
     */
    public List<DelegatedDocumentRecord> allDelegatedDocuments(String actorId) {
        List<DocumentRequestService.DelegatedDocument> listed = allPages(
                page -> documents.delegatedDocuments(actorId, page), DocumentRequestService.DelegatedDocument::requestId);
        if (listed.isEmpty()) return List.of();
        var actor = authentication.require(actorId, MY_HR, false);
        var query = Query.query(Criteria.where("organizationId").is(actor.organizationId())
                .and("id").in(listed.stream().map(DocumentRequestService.DelegatedDocument::requestId).toList()));
        query.fields().include("id").include("requestDirection").include("documentType").include("status")
                .include("requestedByUserId").include("requestedForUserId").include("requestedAt").include("fulfilledAt");
        Map<String, DocumentRequest> requests = mongo.find(query, DocumentRequest.class).stream()
                .collect(Collectors.toMap(DocumentRequest::getId, Function.identity(), (first, second) -> first));
        return listed.stream().filter(item -> requests.containsKey(item.requestId())).map(item -> {
            DocumentRequest request = requests.get(item.requestId());
            String subject = DocumentRequestReminderRules.TO_MANAGER.equals(request.getRequestDirection())
                    ? request.getRequestedByUserId() : request.getRequestedForUserId();
            return new DelegatedDocumentRecord(item.requestId(), item.title(), subject, item.employeeName(),
                    request.getDocumentType(), request.getStatus(), request.getRequestDirection(),
                    request.getRequestedAt(), request.getFulfilledAt(), item.canDownload());
        }).toList();
    }

    /**
     * The document queue counts, with a Company Admin's approvals counted by the workflow step, as Wavy's queue list
     * shows them, so the count and the list agree.
     */
    public MyHrDocumentRequestQueueSummary documentQueue(String actorId) {
        var summary = documents.queueSummary(actorId);
        var actor = authentication.require(actorId, MY_HR, false);
        if (summary == null || actor.role() != UserRole.COMPANY_ADMIN) return summary;
        int approvals = (int) documents.list(actorId).stream()
                .filter(request -> DocumentRequestWorkflow.step(request.requestDirection(), request.documentType(),
                        request.status()) == DocumentRequestWorkflow.Step.ADMIN_APPROVAL).count();
        return new MyHrDocumentRequestQueueSummary(summary.assignedToMe(), summary.pendingFulfillment(),
                summary.awaitingI983Review(), summary.returnedForCorrection(), approvals, summary.completed());
    }

    private static <T> List<T> allPages(IntFunction<List<T>> read, Function<T, String> id) {
        Map<String, T> all = new LinkedHashMap<>();
        for (int page = 0; ; page++) {
            List<T> rows = read.apply(page);
            rows.forEach(row -> all.putIfAbsent(id.apply(row), row));
            if (rows.size() < PAGE) return new ArrayList<>(all.values());
        }
    }
}
