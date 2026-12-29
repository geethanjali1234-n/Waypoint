package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryRequest;
import com.waypoint.dto.myhr.MyHrLatestTimesheetSubmission;
import com.waypoint.dto.myhr.MyHrRecentTimesheetStatus;
import com.waypoint.dto.myhr.MyHrTimesheetQueueSummary;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetReviewRequest;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.dto.myhr.TimesheetSupportingDocumentResponse;
import com.waypoint.dto.myhr.TimesheetUpsertRequest;
import com.waypoint.entity.AuditLog;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.entity.StoredDocument;
import com.waypoint.entity.Timesheet;
import com.waypoint.entity.TimesheetEntry;
import com.waypoint.entity.User;
import com.waypoint.entity.OrganizationSettings;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.DocumentType;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.NotificationType;
import com.waypoint.enums.PayrollPeriod;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.AuditLogRepository;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.OrganizationSettingsRepository;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.repository.StoredDocumentRepository;
import com.waypoint.repository.TimesheetRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class TimesheetService {
    private static final java.time.format.DateTimeFormatter PERIOD_DATE = java.time.format.DateTimeFormatter.ofPattern("MM-dd-yyyy");

    private static final Set<UserRole> MY_HR_ROLES =
            Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);
    private static final Set<UserRole> TIMESHEET_CREATORS =
            Set.of(UserRole.HR, UserRole.EMPLOYEE);
    private static final Set<UserRole> TIMESHEET_REVIEWERS =
            Set.of(UserRole.COMPANY_ADMIN, UserRole.HR);

    private final TimesheetRepository timesheetRepository;
    private final ReportingAssignmentRepository reportingAssignmentRepository;
    private final EmployeeProfileRepository employeeProfileRepository;
    private final UserRepository userRepository;
    private final StoredDocumentRepository storedDocumentRepository;
    private final AuditLogRepository auditLogRepository;
    private final OrganizationSettingsRepository organizationSettingsRepository;
    private final InAppNotificationService inAppNotificationService;
    private final MyHrAuthenticatedUserService authenticatedUserService;
    private final TimesheetDocumentIdentityService identityService;
    private final OrganizationAccessService organizationAccess;
    private final MongoTemplate mongoTemplate;
    private final PayrollReadinessService payrollReadinessService;

    public PayrollPeriod getPayrollPeriodForOrganization(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        return organizationSettingsRepository.findByOrganizationId(actor.organizationId())
                .map(OrganizationSettings::getPayrollPeriod)
                .filter(Objects::nonNull)
                .orElse(PayrollPeriod.MONTHLY);
    }

    public List<TimesheetResponse> listForUser(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        List<Timesheet> records = visibleRecords(actor).stream()
                .sorted(Comparator
                        .comparing(Timesheet::getPeriodStartDate,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Timesheet::getSubmittedAt,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        return toResponses(records);
    }

    /** Read-only bounded own-hours projection. Unlike reviewer lists this never loads coworkers or document metadata. */
    public com.waypoint.dto.myhr.MyHrDailyHours getOwnDailyHours(String actorUserId, LocalDate from, LocalDate to) {
        var actor = requireActor(actorUserId);
        if (from == null || to == null) {
            var latest = timesheetRepository.findFirstByOrganizationIdAndUserIdOrderByPeriodStartDateDescSubmittedAtDesc(
                    actor.organizationId(), actor.userId()).filter(t -> actor.organizationId().equals(t.getOrganizationId())
                    && actor.userId().equals(t.getUserId()));
            if (latest.isEmpty()) return new com.waypoint.dto.myhr.MyHrDailyHours(null, null, List.of(), false);
            from = latest.get().getPeriodStartDate();
            to = latest.get().getPeriodEndDate();
        }
        if (from == null || to == null || to.isBefore(from) || java.time.temporal.ChronoUnit.DAYS.between(from, to) > 92) {
            throw new IllegalArgumentException("Daily hours require a valid range of at most 93 days");
        }
        final LocalDate start = from, end = to;
        var records = timesheetRepository
                .findByOrganizationIdAndUserIdAndPeriodStartDateLessThanEqualAndPeriodEndDateGreaterThanEqualOrderByPeriodStartDateDesc(
                        actor.organizationId(), actor.userId(), to, from, org.springframework.data.domain.PageRequest.of(0, 101));
        var projected = records.stream().limit(100)
                .filter(t -> t != null && actor.organizationId().equals(t.getOrganizationId()) && actor.userId().equals(t.getUserId()))
                .filter(t -> t.getPeriodStartDate() != null && t.getPeriodEndDate() != null
                        && !t.getPeriodStartDate().isAfter(end) && !t.getPeriodEndDate().isBefore(start))
                .map(t -> new com.waypoint.dto.myhr.MyHrDailyHours.Submission(t.getPeriodStartDate(), t.getPeriodEndDate(), t.getStatus(),
                        (t.getEntries() == null ? List.<TimesheetEntry>of() : t.getEntries()).stream()
                                .filter(e -> e != null && e.getWorkDate() != null && !e.getWorkDate().isBefore(start)
                                        && !e.getWorkDate().isAfter(end))
                                .map(e -> new com.waypoint.dto.myhr.MyHrDailyHours.Entry(e.getWorkDate(), e.getHoursWorked())).toList())).toList();
        return new com.waypoint.dto.myhr.MyHrDailyHours(from, to, projected, records.size() > 100);
    }

    public Optional<MyHrRecentTimesheetStatus> getMostRecentStatusForUser(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        return timesheetRepository
                .findFirstByOrganizationIdAndUserIdOrderByPeriodStartDateDescSubmittedAtDesc(
                        actor.organizationId(), actor.userId())
                .filter(timesheet -> actor.organizationId().equals(timesheet.getOrganizationId())
                        && actor.userId().equals(timesheet.getUserId()))
                .map(timesheet -> new MyHrRecentTimesheetStatus(
                        timesheet.getPeriodStartDate(), timesheet.getPeriodEndDate(), timesheet.getStatus()));
    }

    /**
     * The signed-in user's own timesheets whose work period overlaps [from, to], earliest period first. Only the
     * caller's own records in their own organization are ever returned, whatever their role.
     */
    public List<com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus> getOwnStatusesOverlapping(
            String actorUserId, LocalDate from, LocalDate to) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        if (from == null || to == null || to.isBefore(from)) {
            return List.of();
        }
        return timesheetRepository
                .findByOrganizationIdAndUserIdAndPeriodStartDateLessThanEqualAndPeriodEndDateGreaterThanEqualOrderByPeriodStartDateDesc(
                        actor.organizationId(), actor.userId(), to, from)
                .stream()
                .filter(timesheet -> timesheet != null && actor.organizationId().equals(timesheet.getOrganizationId())
                        && actor.userId().equals(timesheet.getUserId())
                        && timesheet.getPeriodStartDate() != null && timesheet.getPeriodEndDate() != null
                        && !timesheet.getPeriodStartDate().isAfter(to) && !timesheet.getPeriodEndDate().isBefore(from))
                .sorted(Comparator.comparing(Timesheet::getPeriodStartDate))
                .map(timesheet -> new com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus(timesheet.getPeriodStartDate(),
                        timesheet.getPeriodEndDate(), timesheet.getStatus(), timesheet.getSubmittedAt()))
                .toList();
    }

    /**
     * The signed-in user's own latest submission, by {@code submittedAt} only: it is set each time a
     * timesheet is submitted or resubmitted, kept when it is reviewed and cleared when it is saved as
     * a draft. The work period, creation, update and review times are never used as a submission date.
     */
    public Optional<MyHrLatestTimesheetSubmission> getLatestSubmissionForUser(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        List<Timesheet> submitted = timesheetRepository
                .findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(actor.organizationId(), actor.userId())
                .stream()
                .filter(timesheet -> actor.organizationId().equals(timesheet.getOrganizationId())
                        && actor.userId().equals(timesheet.getUserId()))
                .filter(timesheet -> timesheet.getStatus() != null && timesheet.getStatus() != TimesheetStatus.DRAFT)
                .toList();
        Optional<Timesheet> latest = submitted.stream()
                .filter(timesheet -> timesheet.getSubmittedAt() != null)
                .max(Comparator.comparing(Timesheet::getSubmittedAt));
        if (latest.isEmpty() && !submitted.isEmpty()) {
            // Submitted, but without a recorded submission time: report that, never another date.
            return Optional.of(new MyHrLatestTimesheetSubmission(null, null, null, null));
        }
        return latest.map(timesheet -> new MyHrLatestTimesheetSubmission(timesheet.getSubmittedAt(),
                timesheet.getPeriodStartDate(), timesheet.getPeriodEndDate(), timesheet.getStatus()));
    }

    /**
     * Returns count-only review data in the same scope used by the timesheet review workflow.
     * HR is limited to current direct reports whose timesheet names that HR user as its reviewer;
     * Company Admin is limited to non-draft timesheets in its organization.
     */
    public MyHrTimesheetQueueSummary queueSummary(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, TIMESHEET_REVIEWERS, false);

        List<Timesheet> scoped;
        if (actor.role() == UserRole.COMPANY_ADMIN) {
            scoped = timesheetRepository.findByOrganizationIdOrderByPeriodStartDateDesc(actor.organizationId()).stream()
                    .filter(timesheet -> actor.organizationId().equals(timesheet.getOrganizationId()))
                    .filter(timesheet -> timesheet.getStatus() != null && timesheet.getStatus() != TimesheetStatus.DRAFT)
                    .toList();
        } else {
            Set<String> directReportIds = activeDirectReportIds(actor);
            if (directReportIds.isEmpty()) {
                return new MyHrTimesheetQueueSummary(0, 0, 0, 0);
            }
            scoped = timesheetRepository
                    .findByOrganizationIdAndReportingManagerUserIdOrderBySubmittedAtDesc(
                            actor.organizationId(), actor.userId())
                    .stream()
                    .filter(timesheet -> actor.organizationId().equals(timesheet.getOrganizationId()))
                    .filter(timesheet -> actor.userId().equals(timesheet.getReportingManagerUserId()))
                    .filter(timesheet -> timesheet.getUserId() != null
                            && !actor.userId().equals(timesheet.getUserId())
                            && directReportIds.contains(timesheet.getUserId()))
                    .filter(timesheet -> timesheet.getStatus() != null && timesheet.getStatus() != TimesheetStatus.DRAFT)
                    .toList();
        }

        int submitted = (int) scoped.stream().filter(timesheet -> timesheet.getStatus() == TimesheetStatus.SUBMITTED).count();
        int approved = (int) scoped.stream().filter(timesheet -> timesheet.getStatus() == TimesheetStatus.APPROVED).count();
        int rejected = (int) scoped.stream().filter(timesheet -> timesheet.getStatus() == TimesheetStatus.REJECTED).count();
        return new MyHrTimesheetQueueSummary(scoped.size(), submitted, approved, rejected);
    }

    public TimesheetResponse getForUser(String actorUserId, String timesheetId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        Timesheet timesheet = findTimesheet(timesheetId);
        if (!canAccess(actor, timesheet)) {
            throw new ResourceNotFoundException("Timesheet not found");
        }
        return toResponse(timesheet);
    }

    public record DelegatedTimesheet(TimesheetResponse timesheet, boolean canReview) {}

    public List<DelegatedTimesheet> delegatedTimesheets(String actorUserId, int page) {
        var actor = requireActor(actorUserId);
        var scope = organizationAccess.scope(actor, Set.of(
                OrganizationAccessService.Permission.TIMESHEET_VIEW, OrganizationAccessService.Permission.TIMESHEET_REVIEW));
        if (scope.empty()) return List.of();
        var review = organizationAccess.scope(actor, OrganizationAccessService.Permission.TIMESHEET_REVIEW);
        var criteria = Criteria.where("organizationId").is(actor.organizationId()).and("status")
                .in(TimesheetStatus.SUBMITTED, TimesheetStatus.APPROVED, TimesheetStatus.REJECTED)
                .and("userId").exists(true).nin(java.util.Arrays.asList(actor.userId(), null));
        if (!scope.organizationWide()) criteria.in(scope.employeeIds());
        var query = Query.query(criteria).with(Sort.by(Sort.Direction.DESC, "submittedAt", "id"))
                .skip((long) page * 25).limit(25);
        return toResponses(mongoTemplate.find(query, Timesheet.class)).stream()
                .map(sheet -> new DelegatedTimesheet(sheet, review.includes(sheet.employeeUserId())
                        && sheet.status() == TimesheetStatus.SUBMITTED))
                .toList();
    }

    public TimesheetResponse create(String actorUserId, TimesheetUpsertRequest request) {
        return save(actorUserId, null, request);
    }

    public TimesheetResponse update(String actorUserId, String timesheetId, TimesheetUpsertRequest request) {
        return save(actorUserId, timesheetId, request);
    }

    public void deleteDraft(String actorUserId, String timesheetId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        Timesheet timesheet = findTimesheet(timesheetId);
        if (!actor.userId().equals(timesheet.getUserId())) {
            throw new ResourceNotFoundException("Timesheet not found");
        }
        if (timesheet.getStatus() != TimesheetStatus.DRAFT) {
            throw new BusinessException("Only saved drafts can be deleted");
        }
        timesheetRepository.delete(timesheet);
    }

    public TimesheetResponse review(
            String actorUserId,
            String timesheetId,
            TimesheetReviewRequest request) {

        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        validateReviewRequest(request);

        Timesheet timesheet = findTimesheet(timesheetId);
        if (!canReview(actor, timesheet)) {
            throw new ResourceNotFoundException("Timesheet not found");
        }
        if (timesheet.getStatus() != TimesheetStatus.SUBMITTED) {
            throw new BusinessException("Only submitted timesheets can be reviewed");
        }
        boolean needsManualDocumentReview = false;
        if (request.status() == TimesheetStatus.APPROVED) {
            var documentIds = sanitizedDocumentIds(timesheet.getSupportingDocumentIds());
            if (documentIds.isEmpty()) {
                throw new BusinessException("A supporting document is required before approval. Ask the employee to attach one and resubmit.");
            }
            for (String documentId : documentIds) {
                StoredDocument document = storedDocumentRepository.findById(documentId)
                        .orElseThrow(() -> new BusinessException("Supporting document not found"));
                if (!timesheet.getOrganizationId().equals(document.getOrganizationId())
                        || !timesheet.getUserId().equals(document.getOwnerUserId())
                        || document.getDocumentType() != DocumentType.TIMESHEET_SUPPORTING_DOCUMENT) {
                    throw new BusinessException("The supporting document does not belong to this employee's timesheet");
                }
                var validation = identityService.validateStored(document);
                if (validation == null || !"MATCHED".equals(validation.status())) needsManualDocumentReview = true;
            }
            if (needsManualDocumentReview && (!Boolean.TRUE.equals(request.documentReviewConfirmed()) || !StringUtils.hasText(request.comment()))) {
                throw new BusinessException("The employee name could not be verified. Open the document, confirm manual review, and provide a review note before approving.");
            }
        }

        LocalDateTime now = LocalDateTime.now();
        String reviewNote = trimToNull(request.comment());
        if (needsManualDocumentReview) reviewNote = "[Manual document review confirmed] " + reviewNote;
        if (!canReview(actor, timesheet)) throw new ResourceNotFoundException("Timesheet not found");
        var pending = Query.query(Criteria.where("id").is(timesheetId)
                .and("organizationId").is(actor.organizationId()).and("userId").is(timesheet.getUserId())
                .and("status").is(TimesheetStatus.SUBMITTED).and("updatedAt").is(timesheet.getUpdatedAt()));
        var decision = new Update().set("status", request.status()).set("reviewedByUserId", actor.userId())
                .set("reviewedAt", now).set("reviewComment", reviewNote).set("updatedAt", now);
        Timesheet reviewed = mongoTemplate.findAndModify(pending, decision,
                FindAndModifyOptions.options().returnNew(true), Timesheet.class);
        if (reviewed == null) throw new BusinessException("This timesheet changed. Reload it before reviewing.");
        logReviewAudit(actor, reviewed, request.status(), reviewNote);
        notifyTimesheetReview(actor, reviewed, request.status(), request.comment());
        return toResponse(reviewed);
    }

    public TimesheetResponse getConsolidatedPeriodForUser(String actorUserId, LocalDate start, LocalDate end) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        if (start == null || end == null || start.isAfter(end)) {
            throw new BusinessException("Valid start and end dates are required for the pay period");
        }

        List<Timesheet> timesheets = timesheetRepository
                .findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(actor.organizationId(), actor.userId())
                .stream()
                .filter(ts -> ts.getPeriodStartDate() != null && ts.getPeriodEndDate() != null)
                .filter(ts -> !start.isAfter(ts.getPeriodEndDate()) && !end.isBefore(ts.getPeriodStartDate()))
                .toList();

        Map<LocalDate, TimesheetEntry> consolidatedEntries = new LinkedHashMap<>();
        List<Timesheet> chronological = timesheets.stream()
                .sorted(Comparator.comparing(
                        (Timesheet ts) -> ts.getUpdatedAt() != null ? ts.getUpdatedAt() : (ts.getSubmittedAt() != null ? ts.getSubmittedAt() : ts.getCreatedAt()),
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();

        for (Timesheet ts : chronological) {
            if (ts.getEntries() != null) {
                for (TimesheetEntry entry : ts.getEntries()) {
                    if (entry.getWorkDate() != null && !entry.getWorkDate().isBefore(start) && !entry.getWorkDate().isAfter(end)) {
                        consolidatedEntries.put(entry.getWorkDate(), entry);
                    }
                }
            }
        }

        List<TimesheetEntry> entries = consolidatedEntries.values().stream()
                .sorted(Comparator.comparing(TimesheetEntry::getWorkDate))
                .toList();

        BigDecimal total = entries.stream()
                .map(TimesheetEntry::getHoursWorked)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        TimesheetStatus status = timesheets.stream().anyMatch(ts -> ts.getStatus() == TimesheetStatus.SUBMITTED)
                ? TimesheetStatus.SUBMITTED
                : (timesheets.stream().anyMatch(ts -> ts.getStatus() == TimesheetStatus.APPROVED)
                        ? TimesheetStatus.APPROVED
                        : (timesheets.isEmpty() ? TimesheetStatus.SUBMITTED : timesheets.get(0).getStatus()));

        Timesheet synthetic = Timesheet.builder()
                .id("period-" + start + "-" + end)
                .organizationId(actor.organizationId())
                .userId(actor.userId())
                .profileId(employeeProfileRepository.findByUserId(actor.userId()).map(EmployeeProfile::getId).orElse(null))
                .reportingManagerUserId(timesheets.isEmpty() ? null : timesheets.get(0).getReportingManagerUserId())
                .periodStartDate(start)
                .periodEndDate(end)
                .entries(entries)
                .totalHours(total)
                .status(status)
                .submittedAt(timesheets.isEmpty() ? LocalDateTime.now() : timesheets.get(0).getSubmittedAt())
                .build();

        return toResponse(synthetic);
    }

    private TimesheetResponse save(
            String actorUserId,
            String timesheetId,
            TimesheetUpsertRequest request) {

        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = requireActor(actorUserId);
        if (!TIMESHEET_CREATORS.contains(actor.role())) {
            throw new ForbiddenException("Company Admin users can review timesheets but cannot submit one");
        }

        validateRequest(request);
        List<String> supportingDocumentIds = sanitizedDocumentIds(request.supportingDocumentIds());
        if (request.status() == TimesheetStatus.SUBMITTED && supportingDocumentIds.isEmpty()) {
            throw new BusinessException("Upload a supporting timesheet document before submitting a timesheet");
        }
        for (String documentId : supportingDocumentIds) {
            StoredDocument document = storedDocumentRepository.findById(documentId)
                    .orElseThrow(() -> new BusinessException("Supporting document not found"));
            if (!actor.organizationId().equals(document.getOrganizationId())
                    || !actor.userId().equals(document.getOwnerUserId())
                    || document.getDocumentType() != DocumentType.TIMESHEET_SUPPORTING_DOCUMENT) {
                throw new ForbiddenException("Attach a timesheet document uploaded by you in this organization");
            }
            identityService.validateStored(document);
        }
        ReportingAssignment assignment = reportingAssignmentRepository
                .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(
                        actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                .filter(candidate -> actor.organizationId().equals(candidate.getOrganizationId()))
                .orElseThrow(() -> new BusinessException(
                        "An active reporting manager must be assigned before saving a timesheet"));

        if (timesheetId == null && request.status() == TimesheetStatus.SUBMITTED
                && overlapsExistingSubmitted(actor, request)) {
            throw new BusinessException("A submitted timesheet already covers these dates. Re-edit the existing timesheet instead of creating a duplicate submission.");
        }

        var submittedDates = request.entries().stream().map(TimesheetEntryRequest::workDate)
                .collect(java.util.stream.Collectors.toSet());
        boolean overlapsAnotherApproved = timesheetRepository
                .findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(actor.organizationId(), actor.userId()).stream()
                .filter(record -> record.getStatus() == TimesheetStatus.APPROVED)
                .filter(record -> !java.util.Objects.equals(record.getId(), timesheetId))
                .anyMatch(record -> record.getEntries() != null && record.getEntries().stream()
                        .anyMatch(entry -> submittedDates.contains(entry.getWorkDate())));
        if (overlapsAnotherApproved) {
            throw new BusinessException("Approved hours are read-only. Request a correction on the approved timesheet instead of creating overlapping entries.");
        }

        Timesheet timesheet = timesheetId == null
                ? findExistingPeriod(actor, request).orElseGet(Timesheet::new)
                : findTimesheet(timesheetId);

        if (timesheet.getId() != null && !actor.userId().equals(timesheet.getUserId())) {
            throw new ForbiddenException("You can only edit your own timesheets");
        }
        boolean isExisting = timesheet.getId() != null;
        boolean correctingSubmitted = isExisting
                && (timesheet.getStatus() == TimesheetStatus.SUBMITTED
                    || timesheet.getStatus() == TimesheetStatus.REJECTED
                    || timesheet.getStatus() == TimesheetStatus.APPROVED);
        TimesheetStatus previousStatus = timesheet.getStatus();
        BigDecimal previousTotalHours = timesheet.getTotalHours();

        if (previousStatus == TimesheetStatus.APPROVED && request.status() != TimesheetStatus.SUBMITTED) {
            throw new BusinessException("Corrections to approved hours must be submitted for HR review; they cannot be saved as a draft.");
        }

        if (correctingSubmitted) {
            if (!Boolean.TRUE.equals(request.confirmReedit())) {
                throw new BusinessException("Confirm re-editing this submitted timesheet before saving corrections");
            }
            if (trimToNull(request.changeReason()) == null) {
                throw new BusinessException("Reason for change is required when re-editing a submitted timesheet");
            }
        }

        LocalDateTime now = LocalDateTime.now();
        if (timesheet.getCreatedAt() == null) {
            timesheet.setCreatedAt(now);
        }
        timesheet.setOrganizationId(actor.organizationId());
        timesheet.setUserId(actor.userId());
        timesheet.setProfileId(employeeProfileRepository.findByUserId(actor.userId())
                .map(EmployeeProfile::getId)
                .orElse(null));
        timesheet.setReportingManagerUserId(assignment.getReportingManagerUserId());

        List<TimesheetEntry> submittedEntries = toEntries(request.entries());
        LocalDate effectiveStart = request.periodStartDate();
        LocalDate effectiveEnd = request.periodEndDate();
        List<TimesheetEntry> finalEntries = submittedEntries;

        if (correctingSubmitted && timesheet.getEntries() != null && !timesheet.getEntries().isEmpty()) {
            // Keep previously recorded days that fall outside the range being corrected so a
            // partial correction never erases untouched dates.
            List<TimesheetEntry> preserved = new ArrayList<>();
            for (TimesheetEntry existingEntry : timesheet.getEntries()) {
                LocalDate workDate = existingEntry.getWorkDate();
                if (workDate != null
                        && (workDate.isBefore(request.periodStartDate())
                            || workDate.isAfter(request.periodEndDate()))) {
                    preserved.add(existingEntry);
                }
            }
            if (!preserved.isEmpty()) {
                preserved.addAll(submittedEntries);
                preserved.sort(Comparator.comparing(TimesheetEntry::getWorkDate));
                finalEntries = preserved;
                LocalDate minDate = finalEntries.get(0).getWorkDate();
                LocalDate maxDate = finalEntries.get(finalEntries.size() - 1).getWorkDate();
                if (minDate != null && minDate.isBefore(effectiveStart)) {
                    effectiveStart = minDate;
                }
                if (maxDate != null && maxDate.isAfter(effectiveEnd)) {
                    effectiveEnd = maxDate;
                }
            }
        }

        timesheet.setPeriodStartDate(effectiveStart);
        timesheet.setPeriodEndDate(effectiveEnd);
        timesheet.setEntries(finalEntries);
        timesheet.setTotalHours(totalHours(finalEntries));
        timesheet.setSupportingDocumentIds(supportingDocumentIds);
        timesheet.setStatus(request.status());
        timesheet.setChangeReason(trimToNull(request.changeReason()));
        timesheet.setSubmittedAt(request.status() == TimesheetStatus.SUBMITTED ? now : null);
        timesheet.setReviewedByUserId(null);
        timesheet.setReviewedAt(null);
        timesheet.setReviewComment(null);
        timesheet.setUpdatedAt(now);

        Timesheet saved = timesheetRepository.save(timesheet);

        if (request.status() == TimesheetStatus.SUBMITTED || correctingSubmitted) {
            logTimesheetAudit(actor, saved, correctingSubmitted, previousStatus, previousTotalHours, request.changeReason());
        }
        if (request.status() == TimesheetStatus.SUBMITTED) {
            notifyTimesheetSubmission(actor, saved, assignment.getReportingManagerUserId(), correctingSubmitted);
        }

        return toResponse(saved);
    }

    private List<Timesheet> visibleRecords(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor) {

        if (actor.role() == UserRole.COMPANY_ADMIN) {
            return timesheetRepository.findByOrganizationIdOrderByPeriodStartDateDesc(actor.organizationId())
                    .stream()
                    .filter(timesheet -> timesheet.getStatus() != TimesheetStatus.DRAFT)
                    .toList();
        }

        Map<String, Timesheet> records = new LinkedHashMap<>();
        timesheetRepository.findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(
                        actor.organizationId(), actor.userId())
                .stream()
                .sorted(Comparator.comparing(
                        (Timesheet ts) -> ts.getUpdatedAt() != null ? ts.getUpdatedAt() : (ts.getSubmittedAt() != null ? ts.getSubmittedAt() : ts.getCreatedAt()),
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .forEach(timesheet -> records.put(timesheet.getId(), timesheet));

        if (actor.role() == UserRole.HR) {
            timesheetRepository.findByOrganizationIdAndReportingManagerUserIdOrderBySubmittedAtDesc(
                            actor.organizationId(), actor.userId())
                    .stream()
                    .filter(timesheet -> timesheet.getStatus() != TimesheetStatus.DRAFT)
                    .sorted(Comparator.comparing(
                            (Timesheet ts) -> ts.getUpdatedAt() != null ? ts.getUpdatedAt() : (ts.getSubmittedAt() != null ? ts.getSubmittedAt() : ts.getCreatedAt()),
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .forEach(timesheet -> records.put(timesheet.getId(), timesheet));
        }

        return new ArrayList<>(records.values());
    }

    private boolean canAccess(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet) {

        if (!actor.organizationId().equals(timesheet.getOrganizationId())) {
            return false;
        }
        if (actor.userId().equals(timesheet.getUserId())) {
            return true;
        }
        if (timesheet.getStatus() == TimesheetStatus.DRAFT) {
            return false;
        }
        if (actor.role() == UserRole.COMPANY_ADMIN) {
            return true;
        }
        return (actor.role() == UserRole.HR && activeDirectReportIds(actor).contains(timesheet.getUserId()))
                || organizationAccess.scope(actor, Set.of(OrganizationAccessService.Permission.TIMESHEET_VIEW,
                        OrganizationAccessService.Permission.TIMESHEET_REVIEW)).includes(timesheet.getUserId());
    }

    private Set<String> activeDirectReportIds(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor) {
        List<ReportingAssignment> assignments = reportingAssignmentRepository
                .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                        actor.organizationId(), actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER);
        if (assignments.isEmpty()) {
            assignments = reportingAssignmentRepository.findByReportingManagerUserId(actor.userId());
        }
        return assignments.stream()
                .filter(assignment -> Boolean.TRUE.equals(assignment.getIsActive()))
                .filter(assignment -> actor.organizationId().equals(assignment.getOrganizationId()))
                .map(ReportingAssignment::getEmployeeUserId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }

    private boolean canReview(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet) {

        if (!actor.organizationId().equals(timesheet.getOrganizationId())
                || actor.userId().equals(timesheet.getUserId())) {
            return false;
        }
        if (actor.role() == UserRole.COMPANY_ADMIN) {
            return true;
        }
        return (actor.role() == UserRole.HR && activeDirectReportIds(actor).contains(timesheet.getUserId()))
                || (timesheet.getStatus() != TimesheetStatus.DRAFT
                && organizationAccess.scope(actor, OrganizationAccessService.Permission.TIMESHEET_REVIEW).includes(timesheet.getUserId()));
    }

    private Optional<Timesheet> findExistingPeriod(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            TimesheetUpsertRequest request) {
        // Only ever reuse an in-progress DRAFT for a fresh submission. Filed timesheets
        // (SUBMITTED / APPROVED / REJECTED) are never overwritten here: each new
        // submission becomes its own record so previously recorded/approved days for
        // other dates are preserved, and per-day status is resolved when the period is
        // consolidated for display.
        List<Timesheet> userTimesheets = timesheetRepository
                .findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(
                        actor.organizationId(), actor.userId())
                .stream()
                .filter(timesheet -> timesheet.getStatus() == TimesheetStatus.DRAFT)
                .toList();

        Optional<Timesheet> exact = userTimesheets.stream()
                .filter(timesheet -> request.periodStartDate().equals(timesheet.getPeriodStartDate())
                        && request.periodEndDate().equals(timesheet.getPeriodEndDate()))
                .findFirst();
        if (exact.isPresent()) {
            return exact;
        }

        return userTimesheets.stream()
                .filter(timesheet -> {
                    boolean periodOverlap = timesheet.getPeriodStartDate() != null
                            && timesheet.getPeriodEndDate() != null
                            && !request.periodStartDate().isAfter(timesheet.getPeriodEndDate())
                            && !request.periodEndDate().isBefore(timesheet.getPeriodStartDate());
                    boolean entryOverlap = timesheet.getEntries() != null && timesheet.getEntries().stream()
                            .anyMatch(entry -> entry.getWorkDate() != null
                                    && !entry.getWorkDate().isBefore(request.periodStartDate())
                                    && !entry.getWorkDate().isAfter(request.periodEndDate()));
                    return periodOverlap || entryOverlap;
                })
                .findFirst();
    }

    private boolean overlapsExistingSubmitted(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            TimesheetUpsertRequest request) {
        return timesheetRepository.findByOrganizationIdAndUserIdOrderBySubmittedAtDesc(
                        actor.organizationId(), actor.userId())
                .stream()
                .filter(timesheet -> timesheet.getStatus() == TimesheetStatus.SUBMITTED)
                .anyMatch(timesheet -> {
                    boolean periodOverlap = timesheet.getPeriodStartDate() != null
                            && timesheet.getPeriodEndDate() != null
                            && !request.periodStartDate().isAfter(timesheet.getPeriodEndDate())
                            && !request.periodEndDate().isBefore(timesheet.getPeriodStartDate());
                    boolean entryOverlap = timesheet.getEntries() != null && timesheet.getEntries().stream()
                            .anyMatch(entry -> entry.getWorkDate() != null
                                    && request.entries().stream().anyMatch(candidate ->
                                    entry.getWorkDate().equals(candidate.workDate())));
                    return periodOverlap || entryOverlap;
                });
    }

    private MyHrAuthenticatedUserService.AuthenticatedMyHrUser requireActor(String actorUserId) {
        return authenticatedUserService.require(actorUserId, MY_HR_ROLES, false);
    }

    private Timesheet findTimesheet(String timesheetId) {
        return timesheetRepository.findById(timesheetId)
                .orElseThrow(() -> new ResourceNotFoundException("Timesheet not found"));
    }

    private List<String> sanitizedDocumentIds(List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String rawId : rawIds) {
            String trimmed = trimToNull(rawId);
            if (trimmed == null) {
                continue;
            }
            if (trimmed.length() > 120) {
                throw new BusinessException("Supporting document ID cannot exceed 120 characters");
            }
            deduped.add(trimmed);
        }
        return List.copyOf(deduped);
    }

    private void validateRequest(TimesheetUpsertRequest request) {
        if (request == null) {
            throw new BusinessException("Timesheet request is required");
        }
        if (request.status() == null) {
            throw new BusinessException("Timesheet status is required");
        }
        if (request.status() != TimesheetStatus.DRAFT
                && request.status() != TimesheetStatus.SUBMITTED) {
            throw new BusinessException("Timesheets can only be saved as drafts or submitted");
        }
        if (request.periodStartDate() == null || request.periodEndDate() == null) {
            throw new BusinessException("Timesheet period is required");
        }
        if (request.periodStartDate().isAfter(request.periodEndDate())) {
            throw new BusinessException("Timesheet period start must be on or before the end date");
        }
        if (ChronoUnit.DAYS.between(request.periodStartDate(), request.periodEndDate()) >= 31) {
            throw new BusinessException("Timesheet periods cannot exceed 31 days");
        }
        if (request.entries() == null || (request.entries().isEmpty() && request.status() != TimesheetStatus.DRAFT)) {
            throw new BusinessException("At least one timesheet entry is required");
        }

        LocalDate today = LocalDate.now();

        Set<LocalDate> dates = new LinkedHashSet<>();
        // A dated zero is a valid submission even if the whole period was off.
        for (TimesheetEntryRequest entry : request.entries()) {
            if (entry == null || entry.workDate() == null || entry.hoursWorked() == null) {
                throw new BusinessException("Each timesheet entry requires a date and hours");
            }
            if (entry.workDate().isBefore(request.periodStartDate())
                    || entry.workDate().isAfter(request.periodEndDate())) {
                throw new BusinessException("Timesheet entries must fall within the selected period");
            }
            if (entry.workDate().isAfter(today)) {
                throw new BusinessException("Hours cannot be recorded for future dates");
            }
            if (!dates.add(entry.workDate())) {
                throw new BusinessException("A timesheet can contain only one entry per work date");
            }
            if (entry.hoursWorked().compareTo(BigDecimal.ZERO) < 0
                    || entry.hoursWorked().compareTo(BigDecimal.valueOf(24)) > 0) {
                throw new BusinessException("Hours worked must be between 0 and 24 per day");
            }
        }
    }

    private void validateReviewRequest(TimesheetReviewRequest request) {
        if (request == null || request.status() == null) {
            throw new BusinessException("Review status is required");
        }
        if (request.status() != TimesheetStatus.APPROVED
                && request.status() != TimesheetStatus.REJECTED) {
            throw new BusinessException("Review status must be APPROVED or REJECTED");
        }
        if (request.status() == TimesheetStatus.REJECTED
                && (request.comment() == null || request.comment().isBlank())) {
            throw new BusinessException("A reason for rejection is required when rejecting a timesheet");
        }
    }

    private List<TimesheetEntry> toEntries(List<TimesheetEntryRequest> entries) {
        return entries.stream()
                .sorted(Comparator.comparing(TimesheetEntryRequest::workDate))
                .map(entry -> TimesheetEntry.builder()
                        .workDate(entry.workDate())
                        .dayOfWeek(entry.workDate().getDayOfWeek().name())
                        .hoursWorked(entry.hoursWorked().setScale(2, RoundingMode.HALF_UP))
                        .entryType(entry.entryType() == null ? TimesheetEntryType.WORK : entry.entryType())
                        .description(trimToNull(entry.description()))
                        .build())
                .toList();
    }

    private BigDecimal totalHours(List<TimesheetEntry> entries) {
        return entries.stream()
                .map(TimesheetEntry::getHoursWorked)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
    }

    private TimesheetResponse toResponse(Timesheet timesheet) {
        EmployeeProfile profile = timesheet.getUserId() == null
                ? null
                : employeeProfileRepository.findByUserId(timesheet.getUserId()).orElse(null);
        User employee = timesheet.getUserId() == null
                ? null
                : userRepository.findById(timesheet.getUserId()).orElse(null);
        User reportingManager = timesheet.getReportingManagerUserId() == null
                ? null
                : userRepository.findById(timesheet.getReportingManagerUserId()).orElse(null);
        EmployeeProfile reportingManagerProfile = timesheet.getReportingManagerUserId() == null
                ? null
                : employeeProfileRepository.findByUserId(timesheet.getReportingManagerUserId()).orElse(null);
        List<TimesheetSupportingDocumentResponse> documents = supportingDocuments(timesheet.getSupportingDocumentIds());

        return buildResponse(timesheet, profile, employee, reportingManager, reportingManagerProfile, documents);
    }

    /**
     * Resolves a whole list of timesheets in a handful of queries instead of one round trip
     * per row (profile + employee + manager + supporting document, each previously a separate
     * lookup) - the list views (organization/team review, "my timesheets") were doing up to
     * 4 sequential network calls per record against the shared Atlas cluster.
     */
    private List<TimesheetResponse> toResponses(List<Timesheet> timesheets) {
        if (timesheets.isEmpty()) {
            return List.of();
        }

        Set<String> userIds = new LinkedHashSet<>();
        Set<String> documentIds = new LinkedHashSet<>();
        for (Timesheet timesheet : timesheets) {
            if (timesheet.getUserId() != null) {
                userIds.add(timesheet.getUserId());
            }
            if (timesheet.getReportingManagerUserId() != null) {
                userIds.add(timesheet.getReportingManagerUserId());
            }
            if (timesheet.getSupportingDocumentIds() != null) {
                for (String documentId : timesheet.getSupportingDocumentIds()) {
                    if (StringUtils.hasText(documentId)) {
                        documentIds.add(documentId);
                    }
                }
            }
        }

        // Plain HashMaps built by hand rather than Collectors.toMap()/Map.of(): both choke on
        // the null keys/values that show up here in practice (a timesheet with no reporting
        // manager yet, a stored document with no file name) - HashMap tolerates them.
        Map<String, EmployeeProfile> profilesByUserId = new HashMap<>();
        for (EmployeeProfile profile : employeeProfileRepository.findByUserIdIn(userIds)) {
            profilesByUserId.putIfAbsent(profile.getUserId(), profile);
        }
        Map<String, User> usersById = new HashMap<>();
        for (User user : userRepository.findAllById(userIds)) {
            usersById.putIfAbsent(user.getId(), user);
        }
        Map<String, String> documentNamesById = new HashMap<>();
        if (!documentIds.isEmpty()) {
            for (StoredDocument document : storedDocumentRepository.findAllById(documentIds)) {
                documentNamesById.putIfAbsent(document.getId(), trimToNull(document.getFileName()));
            }
        }

        return timesheets.stream()
                .map(timesheet -> {
                    EmployeeProfile profile = profilesByUserId.get(timesheet.getUserId());
                    User employee = usersById.get(timesheet.getUserId());
                    User reportingManager = usersById.get(timesheet.getReportingManagerUserId());
                    EmployeeProfile reportingManagerProfile = profilesByUserId.get(timesheet.getReportingManagerUserId());
                    List<TimesheetSupportingDocumentResponse> documents = timesheet.getSupportingDocumentIds() == null
                            ? List.of()
                            : timesheet.getSupportingDocumentIds().stream()
                            .filter(StringUtils::hasText)
                            .map(documentId -> new TimesheetSupportingDocumentResponse(documentId, documentNamesById.get(documentId)))
                            .toList();
                    return buildResponse(timesheet, profile, employee, reportingManager, reportingManagerProfile, documents);
                })
                .toList();
    }

    private TimesheetResponse buildResponse(
            Timesheet timesheet,
            EmployeeProfile profile,
            User employee,
            User reportingManager,
            EmployeeProfile reportingManagerProfile,
            List<TimesheetSupportingDocumentResponse> documents) {

        String employeeName = resolveDisplayName(profile, employee, timesheet.getUserId());
        String reportingManagerName = resolveDisplayName(reportingManagerProfile, reportingManager,
                reportingManager != null ? reportingManager.getLoginId() : null);

        List<TimesheetEntryResponse> entries = timesheet.getEntries() == null
                ? List.of()
                : timesheet.getEntries().stream()
                .map(entry -> new TimesheetEntryResponse(
                        entry.getWorkDate(), entry.getDayOfWeek(), entry.getHoursWorked(),
                        entry.getEntryType() == null ? TimesheetEntryType.WORK : entry.getEntryType(),
                        entry.getDescription()))
                .toList();

        return new TimesheetResponse(
                timesheet.getId(),
                timesheet.getUserId(),
                profile == null ? null : profile.getEmployeeId(),
                employeeName,
                employee == null ? null : employee.getRole(),
                timesheet.getReportingManagerUserId(),
                reportingManager == null ? null : reportingManager.getLoginId(),
                reportingManagerName,
                timesheet.getPeriodStartDate(),
                timesheet.getPeriodEndDate(),
                entries,
                timesheet.getTotalHours(),
                documents,
                timesheet.getStatus(),
                timesheet.getSubmittedAt(),
                timesheet.getCreatedAt(),
                timesheet.getUpdatedAt(),
                timesheet.getReviewedByUserId(),
                timesheet.getReviewedAt(),
                timesheet.getReviewComment(),
                timesheet.getChangeReason());
    }

    private String resolveDisplayName(EmployeeProfile profile, User user, String fallback) {
        String name = profile == null ? null : trimToNull(profile.getName());
        if (name == null && profile != null) {
            String combined = ((trimToNull(profile.getFirstName()) == null ? "" : profile.getFirstName().trim())
                    + " "
                    + (trimToNull(profile.getLastName()) == null ? "" : profile.getLastName().trim())).trim();
            name = trimToNull(combined);
        }
        if (name == null && user != null) {
            name = trimToNull(user.getLoginId());
        }
        return name != null ? name : fallback;
    }

    private List<TimesheetSupportingDocumentResponse> supportingDocuments(List<String> supportingDocumentIds) {
        if (supportingDocumentIds == null || supportingDocumentIds.isEmpty()) {
            return List.of();
        }
        Map<String, StoredDocument> documentsById = new HashMap<>();
        for (StoredDocument document : storedDocumentRepository.findAllById(supportingDocumentIds)) {
            documentsById.putIfAbsent(document.getId(), document);
        }
        return supportingDocumentIds.stream()
                .filter(StringUtils::hasText)
                .map(documentId -> {
                    StoredDocument document = documentsById.get(documentId);
                    return document == null || document.getIdentityValidationStatus() == null
                            ? new TimesheetSupportingDocumentResponse(documentId, document == null ? null : document.getFileName())
                            : new TimesheetSupportingDocumentResponse(documentId, document.getFileName(),
                                    document.getIdentityValidationStatus(), document.getIdentityValidationMessage());
                })
                .toList();
    }

    private String resolveEmployeeName(Timesheet timesheet) {
        if (timesheet == null || timesheet.getUserId() == null) {
            return "Employee";
        }
        EmployeeProfile profile = employeeProfileRepository.findByUserId(timesheet.getUserId()).orElse(null);
        String employeeName = profile == null ? null : trimToNull(profile.getName());
        if (employeeName == null && profile != null) {
            employeeName = ((trimToNull(profile.getFirstName()) == null ? "" : profile.getFirstName().trim())
                    + " "
                    + (trimToNull(profile.getLastName()) == null ? "" : profile.getLastName().trim())).trim();
        }
        if (employeeName == null || employeeName.isBlank()) {
            User employee = userRepository.findById(timesheet.getUserId()).orElse(null);
            if (employee != null) {
                employeeName = trimToNull(employee.getLoginId());
            }
        }
        if (employeeName == null || employeeName.isBlank()) {
            employeeName = timesheet.getUserId();
        }
        return employeeName;
    }

    private void logTimesheetAudit(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet,
            boolean correctingSubmitted,
            TimesheetStatus previousStatus,
            BigDecimal previousTotalHours,
            String changeReason) {

        AuditActionType action = correctingSubmitted
                ? AuditActionType.TIMESHEET_UPDATED
                : AuditActionType.TIMESHEET_SUBMITTED;

        Map<String, Object> previousValue = new LinkedHashMap<>();
        if (correctingSubmitted) {
            if (previousStatus != null) previousValue.put("status", previousStatus.name());
            if (previousTotalHours != null) previousValue.put("totalHours", previousTotalHours);
        }

        Map<String, Object> updatedValue = new LinkedHashMap<>();
        if (timesheet.getStatus() != null) updatedValue.put("status", timesheet.getStatus().name());
        if (timesheet.getTotalHours() != null) updatedValue.put("totalHours", timesheet.getTotalHours());
        if (timesheet.getPeriodStartDate() != null) updatedValue.put("periodStartDate", timesheet.getPeriodStartDate().toString());
        if (timesheet.getPeriodEndDate() != null) updatedValue.put("periodEndDate", timesheet.getPeriodEndDate().toString());
        if (changeReason != null && !changeReason.isBlank()) {
            updatedValue.put("changeReason", changeReason.trim());
        }

        String description = correctingSubmitted
                ? String.format("Timesheet updated for period %s to %s%s",
                        timesheet.getPeriodStartDate(),
                        timesheet.getPeriodEndDate(),
                        changeReason != null && !changeReason.isBlank() ? " with reason: " + changeReason.trim() : "")
                : String.format("Timesheet submitted for period %s to %s with %s hours",
                        timesheet.getPeriodStartDate(),
                        timesheet.getPeriodEndDate(),
                        timesheet.getTotalHours());

        LocalDateTime now = LocalDateTime.now();
        AuditLog auditLog = AuditLog.builder()
                .organizationId(actor.organizationId())
                .performedByUserId(actor.userId())
                .actorLoginId(actor.loginId())
                .actorName(resolveEmployeeName(timesheet))
                .performedByRole(actor.role() == null ? null : actor.role().name())
                .actionType(action)
                .entityType("TIMESHEET")
                .entityId(timesheet.getId())
                .module("MY_HR")
                .eventCategory("TIMESHEETS")
                .entityDisplayName(timesheet.getPeriodStartDate().format(PERIOD_DATE) + " to " + timesheet.getPeriodEndDate().format(PERIOD_DATE))
                .previousValue(previousValue.isEmpty() ? null : previousValue)
                .updatedValue(updatedValue)
                .description(description)
                .outcome("SUCCESS")
                .source("MY_HR_TIMESHEETS")
                .performedAt(now)
                .createdAt(now)
                .build();

        auditLogRepository.save(auditLog);
    }

    private void logReviewAudit(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet,
            TimesheetStatus newStatus,
            String comment) {

        LocalDateTime now = LocalDateTime.now();
        AuditLog auditLog = AuditLog.builder()
                .organizationId(actor.organizationId())
                .performedByUserId(actor.userId())
                .actorLoginId(actor.loginId())
                .performedByRole(actor.role() == null ? null : actor.role().name())
                .actionType(AuditActionType.TIMESHEET_UPDATED)
                .entityType("TIMESHEET")
                .entityId(timesheet.getId())
                .module("MY_HR")
                .eventCategory("TIMESHEETS")
                .entityDisplayName(timesheet.getPeriodStartDate().format(PERIOD_DATE) + " to " + timesheet.getPeriodEndDate().format(PERIOD_DATE))
                .description("Timesheet " + newStatus + (comment != null && !comment.isBlank() ? " with note: " + comment.trim() : ""))
                .outcome("SUCCESS")
                .source("MY_HR_TIMESHEETS")
                .performedAt(now)
                .createdAt(now)
                .build();

        auditLogRepository.save(auditLog);
    }

    private void notifyTimesheetSubmission(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet,
            String reportingManagerUserId,
            boolean isResubmission) {

        String periodLabel = timesheet.getPeriodStartDate().format(PERIOD_DATE) + " to " + timesheet.getPeriodEndDate().format(PERIOD_DATE);
        String actorLabel = actorLabel(actor);
        String gapNotice = reviewerGapNotice(timesheet);

        if (StringUtils.hasText(reportingManagerUserId)) {
            inAppNotificationService.createNotification(
                    actor.organizationId(),
                    reportingManagerUserId,
                    NotificationType.TIMESHEET_SUBMITTED,
                    isResubmission ? "Timesheet resubmitted" : "New timesheet submitted",
                    actorLabel + (isResubmission ? " resubmitted a timesheet for " : " submitted a timesheet for ")
                            + periodLabel + " (" + timesheet.getTotalHours() + "h) for your review." + gapNotice,
                    timesheet.getId(),
                    "/myhr/hr/timesheets?view=team&timesheetId=" + timesheet.getId());
        }

        // Notify active Company Admins so organization review queue reflects the submission
        userRepository.findByOrganizationIdAndRoleIn(actor.organizationId(), List.of(UserRole.COMPANY_ADMIN)).stream()
                .filter(admin -> admin.getAccountStatus() == AccountStatus.ACTIVE)
                .filter(admin -> !admin.getId().equals(reportingManagerUserId))
                .forEach(admin -> inAppNotificationService.createNotification(
                        actor.organizationId(),
                        admin.getId(),
                        NotificationType.TIMESHEET_SUBMITTED,
                        isResubmission ? "Timesheet resubmitted" : "New timesheet submitted",
                        actorLabel + (isResubmission ? " resubmitted a timesheet for " : " submitted a timesheet for ")
                                + periodLabel + " (" + timesheet.getTotalHours() + "h) for organization review." + gapNotice,
                        timesheet.getId(),
                        "/myhr/admin/timesheets?timesheetId=" + timesheet.getId()));

        inAppNotificationService.createNotification(
                actor.organizationId(),
                actor.userId(),
                NotificationType.TIMESHEET_SUBMITTED,
                isResubmission ? "Timesheet resubmitted" : "Timesheet submitted",
                "Your timesheet for " + periodLabel + " has been "
                        + (isResubmission ? "resubmitted" : "submitted") + " to your reporting manager.",
                timesheet.getId(),
                ownTimesheetHistoryUrl(actor.role(), timesheet.getId(), false));
    }

    private String reviewerGapNotice(Timesheet timesheet) {
        try {
            return java.util.Objects.toString(payrollReadinessService.submissionGapNotice(timesheet), "");
        } catch (org.springframework.dao.DataAccessException ex) {
            log.warn("Unable to check coverage for saved timesheet {}", timesheet.getId(), ex);
            return " Check payroll readiness for missing dates.";
        }
    }

    /**
     * The recipient of a "your own timesheet ..." notification may be an EMPLOYEE
     * or an HR user (both can file timesheets); route to the persona-correct page
     * so the role guard does not bounce them back to the dashboard.
     */
    private String ownTimesheetHistoryUrl(UserRole recipientRole, String timesheetId, boolean rejected) {
        String base = recipientRole == UserRole.HR
                ? "/myhr/hr/timesheets?view=mine&mode=history"
                : "/myhr/employee/timesheets?mode=history";
        return base + (rejected ? "&rejected=true" : "") + "&timesheetId=" + timesheetId;
    }

    /** "Full Name (Designation)" for the person acting, read from their profile and account; never the login ID. */
    private String actorLabel(MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor) {
        return new NotificationActorFormatter(userRepository, employeeProfileRepository, null).describe(actor.userId());
    }

    private UserRole roleOf(String userId) {
        return userRepository.findById(userId).map(User::getRole).orElse(UserRole.EMPLOYEE);
    }

    private void notifyTimesheetReview(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            Timesheet timesheet,
            TimesheetStatus status,
            String comment) {

        String periodLabel = timesheet.getPeriodStartDate().format(PERIOD_DATE) + " to " + timesheet.getPeriodEndDate().format(PERIOD_DATE);
        String actorLabel = actorLabel(actor);
        if (status == TimesheetStatus.APPROVED) {
            notifyQuietly("employee", () -> inAppNotificationService.createNotification(
                    timesheet.getOrganizationId(),
                    timesheet.getUserId(),
                    NotificationType.TIMESHEET_APPROVED,
                    "Timesheet approved",
                    "Your timesheet for " + periodLabel + " (" + timesheet.getTotalHours() + "h) has been approved by " + actorLabel + ".",
                    timesheet.getId(),
                    ownTimesheetHistoryUrl(roleOf(timesheet.getUserId()), timesheet.getId(), false)));

            if (StringUtils.hasText(timesheet.getReportingManagerUserId()) && !actor.userId().equals(timesheet.getReportingManagerUserId())) {
                notifyQuietly("reporting-manager", () -> inAppNotificationService.createNotification(
                        timesheet.getOrganizationId(),
                        timesheet.getReportingManagerUserId(),
                        NotificationType.TIMESHEET_APPROVED,
                        "Timesheet approved by " + actorLabel,
                        "Timesheet for " + resolveEmployeeName(timesheet) + " (" + periodLabel + ") was approved by " + actorLabel + ".",
                        timesheet.getId(),
                        "/myhr/hr/timesheets?view=team&timesheetId=" + timesheet.getId()));
            }
        } else if (status == TimesheetStatus.REJECTED) {
            String note = StringUtils.hasText(comment) ? comment.trim() : "No reason provided";
            notifyQuietly("employee", () -> inAppNotificationService.createNotification(
                    timesheet.getOrganizationId(),
                    timesheet.getUserId(),
                    NotificationType.TIMESHEET_REJECTED,
                    "Timesheet rejected",
                    "Your timesheet for " + periodLabel + " was rejected by " + actorLabel + ". Reason: " + note + ". Please revise and resubmit.",
                    timesheet.getId(),
                    ownTimesheetHistoryUrl(roleOf(timesheet.getUserId()), timesheet.getId(), true)));

            if (StringUtils.hasText(timesheet.getReportingManagerUserId()) && !actor.userId().equals(timesheet.getReportingManagerUserId())) {
                notifyQuietly("reporting-manager", () -> inAppNotificationService.createNotification(
                        timesheet.getOrganizationId(),
                        timesheet.getReportingManagerUserId(),
                        NotificationType.TIMESHEET_REJECTED,
                        "Timesheet rejected by " + actorLabel,
                        "Timesheet for " + resolveEmployeeName(timesheet) + " (" + periodLabel + ") was rejected by " + actorLabel + ". Reason: " + note,
                        timesheet.getId(),
                        "/myhr/hr/timesheets?view=team&timesheetId=" + timesheet.getId()));
            }
        }
    }

    /** A failed notification for one recipient must not undo the saved review or skip the remaining recipients. */
    private void notifyQuietly(String recipientKind, Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException failure) {
            log.warn("Timesheet review notification failed [recipient={}, exceptionType={}]",
                    recipientKind, failure.getClass().getSimpleName());
        }
    }

    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
