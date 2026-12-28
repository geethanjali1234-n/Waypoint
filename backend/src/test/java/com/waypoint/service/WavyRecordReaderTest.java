package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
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
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Wavy's record reads come from the pages' own services: every page of them, and nothing they would not show. */
class WavyRecordReaderTest {

    private final MyHrAuthenticatedUserService authentication = mock(MyHrAuthenticatedUserService.class);
    private final TimesheetService timesheets = mock(TimesheetService.class);
    private final DocumentRequestService documents = mock(DocumentRequestService.class);
    private final ProfileChangeRequestService profileChanges = mock(ProfileChangeRequestService.class);
    private final ReportingAssignmentRepository assignments = mock(ReportingAssignmentRepository.class);
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final WavyRecordReader reader = new WavyRecordReader(authentication, timesheets, documents, profileChanges,
            mock(EmployeeProfileRepository.class), assignments, mongo);

    private void signedIn(UserRole role) {
        var actor = mock(MyHrAuthenticatedUserService.AuthenticatedMyHrUser.class);
        when(actor.userId()).thenReturn("me");
        when(actor.organizationId()).thenReturn("org");
        when(actor.role()).thenReturn(role);
        when(authentication.require(eq("me"), anySet(), anyBoolean())).thenReturn(actor);
    }

    private static TimesheetResponse sheet(String id, String owner, TimesheetStatus status) {
        TimesheetResponse sheet = mock(TimesheetResponse.class);
        when(sheet.id()).thenReturn(id);
        when(sheet.employeeUserId()).thenReturn(owner);
        when(sheet.status()).thenReturn(status);
        return sheet;
    }

    private static TimesheetService.DelegatedTimesheet delegated(String id, boolean canReview) {
        return new TimesheetService.DelegatedTimesheet(sheet(id, "other", TimesheetStatus.SUBMITTED), canReview);
    }

    @Test
    void readsEveryPageOfTheDelegatedListAndNoRecordTwice() {
        var first = IntStream.range(0, 25).mapToObj(n -> delegated("t" + n, false)).toList();
        var second = List.of(delegated("t24", false), delegated("t25", true));
        when(timesheets.delegatedTimesheets("me", 0)).thenReturn(first);
        when(timesheets.delegatedTimesheets("me", 1)).thenReturn(second);
        assertThat(reader.allDelegatedTimesheets("me")).hasSize(26);
    }

    @Test
    void reviewableTimesheetsFollowTheApprovalRule() {
        var visible = List.of(sheet("own", "me", TimesheetStatus.SUBMITTED), sheet("report", "r1", TimesheetStatus.SUBMITTED),
                sheet("former", "r2", TimesheetStatus.SUBMITTED), sheet("done", "r1", TimesheetStatus.APPROVED));
        var granted = List.of(delegated("granted", true), delegated("viewOnly", false));
        when(timesheets.listForUser("me")).thenReturn(visible);
        when(timesheets.delegatedTimesheets("me", 0)).thenReturn(granted);
        when(assignments.findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                "org", "me", RelationshipType.PRIMARY_REPORTING_MANAGER)).thenReturn(List.of(
                ReportingAssignment.builder().organizationId("org").employeeUserId("r1").isActive(true).build()));

        signedIn(UserRole.HR);
        assertThat(reader.reviewableSubmittedIds("me")).containsExactlyInAnyOrder("report", "granted");
        signedIn(UserRole.EMPLOYEE);
        assertThat(reader.reviewableSubmittedIds("me")).containsExactly("granted");
        when(timesheets.delegatedTimesheets("me", 0)).thenReturn(List.of());
        signedIn(UserRole.COMPANY_ADMIN);
        assertThat(reader.reviewableSubmittedIds("me")).containsExactlyInAnyOrder("report", "former");
    }

    @Test
    void onlyPendingRequestsOnTheReviewListCanBeDecided() {
        var pending = mock(ProfileChangeRequestResponse.class);
        when(pending.id()).thenReturn("p1");
        when(pending.status()).thenReturn(ProfileChangeStatus.PENDING);
        var done = mock(ProfileChangeRequestResponse.class);
        when(done.status()).thenReturn(ProfileChangeStatus.APPROVED);
        when(profileChanges.listForAdmin("me")).thenReturn(List.of(pending, done));
        assertThat(reader.decidablePendingIds("me")).containsExactly("p1");
    }

    @Test
    void delegatedDocumentsAreExactlyThePagesListWithTheirDetails() {
        signedIn(UserRole.EMPLOYEE);
        assertThat(reader.allDelegatedDocuments("me")).isEmpty();
        when(documents.delegatedDocuments("me", 0)).thenReturn(List.of(
                new DocumentRequestService.DelegatedDocument("d1", "Letter", "Maya Lin", "ml", true)));
        var request = new DocumentRequest();
        request.setId("d1");
        request.setRequestDirection("TO_MANAGER");
        request.setRequestedByUserId("maya");
        request.setRequestedForUserId("hr");
        request.setStatus(DocumentRequestStatus.FULFILLED);
        when(mongo.find(any(Query.class), eq(DocumentRequest.class))).thenReturn(List.of(request));
        assertThat(reader.allDelegatedDocuments("me")).singleElement().satisfies(row -> {
            assertThat(row.subjectUserId()).isEqualTo("maya");
            assertThat(row.employeeName()).isEqualTo("Maya Lin");
            assertThat(row.canDownload()).isTrue();
        });
    }

    @Test
    void theAdminsApprovalCountIsTheNumberOfRequestsAtTheApprovalStep() {
        var waiting = mock(DocumentRequestResponse.class);
        when(waiting.requestDirection()).thenReturn("TO_MANAGER");
        when(waiting.documentType()).thenReturn(RequestedDocumentType.OFFER_LETTER);
        when(waiting.status()).thenReturn(DocumentRequestStatus.SUBMITTED);
        when(documents.list("me")).thenReturn(List.of(waiting));
        when(documents.queueSummary("me")).thenReturn(new MyHrDocumentRequestQueueSummary(9, 1, 2, 3, 0, 4));
        signedIn(UserRole.COMPANY_ADMIN);
        assertThat(reader.documentQueue("me")).isEqualTo(new MyHrDocumentRequestQueueSummary(9, 1, 2, 3, 1, 4));
        signedIn(UserRole.HR);
        assertThat(reader.documentQueue("me").pendingAdminApproval()).isZero();
    }
}
