package com.waypoint.service;

import com.waypoint.dto.myhr.AuditHistoryResponse;
import com.waypoint.dto.myhr.AuditLogEntryResponse;
import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.MyHrOwnProfileResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalListResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalResponse;
import com.waypoint.dto.myhr.ProfileChangeRequestResponse;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.AuditEventCategory;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.ProfileChangeStatus;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.security.VerifiedMyHrActor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Wavy's data access: general, read-only record tools, one per MyHR area. Each returns the actual records the
 * user may see - read through the SAME role-scoped service method the matching Waypoint page uses, so the role and
 * organization rules are the services' own - with a few optional filters. The model does the understanding,
 * filtering, counting, comparing and wording; Waypoint states the records and computes totals, so figures stay checkable.
 *
 * <p>Privacy: names of people the user can see stay as written (the agent turns them into handles); identifiers,
 * contact details, and the names or titles of anyone or anything else are marked private
 * ({@link WaviDataMinimizer#privateValue}) and are only ever sent as placeholders Waypoint fills in afterwards.
 * Requested profile values, changed audit values, login IDs, pay and document contents are never included.
 */
final class WaviRecordTools {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WaviRecordTools.class);

    static final String GET_PEOPLE = "get_people";
    static final String GET_TIMESHEETS = "get_timesheets";
    static final String GET_PROFILE_CHANGE_REQUESTS = "get_profile_change_requests";
    static final String GET_DOCUMENT_REQUESTS = "get_document_requests";
    static final String GET_PAYROLL = "get_payroll";
    static final String GET_AUDIT_HISTORY = "get_audit_history";
    static final String GET_NOTIFICATIONS = "get_notifications";
    static final String GET_I983_WORKFLOWS = "get_i983_workflows";
    static final String GET_WORKFORCE_REPORT = "get_workforce_report";
    static final String GET_TIMESHEET_REPORT = "get_timesheet_report";
    static final String GET_TIMESHEET_COVERAGE = "get_timesheet_coverage";
    static final Set<String> NAMES = Set.of(GET_PEOPLE, GET_TIMESHEETS, GET_PROFILE_CHANGE_REQUESTS, GET_DOCUMENT_REQUESTS,
            GET_PAYROLL, GET_AUDIT_HISTORY, GET_NOTIFICATIONS, GET_I983_WORKFLOWS, GET_WORKFORCE_REPORT, GET_TIMESHEET_REPORT,
            GET_TIMESHEET_COVERAGE);
    /** The record tools that can be narrowed to one person, by a handle the agent resolves. */
    static final Set<String> PERSON_FILTERED = Set.of(GET_PEOPLE, GET_TIMESHEETS, GET_PROFILE_CHANGE_REQUESTS,
            GET_DOCUMENT_REQUESTS, GET_AUDIT_HISTORY, GET_I983_WORKFLOWS);
    /** Audit events read per query (the Audit History service's own largest page). */
    static final int AUDIT_PAGE = 100;
    /** Pages of a long list a tool can be asked for; totals always cover every matching record. */
    static final int MAX_PAGES = 50;
    /**
     * The size of one result page, within the tool layer's limit for a record tool's result (WaviToolLayer#replyLimit:
     * the agent's own room for one result) with room for the page note, so no result is ever shortened after it is
     * written, and a team's or an organization's records normally arrive in one read.
     */
    static final int PAGE_CHARS = WaviAgentLoop.MAX_TOOL_RESULT_CHARS - 700;
    private static final int MIN_PAGE_CHARS = 1_200;

    private static final String ANY = "ANY";
    private static final int PAST_DAYS = 3_660;
    private static final int FUTURE_DAYS = 366;

    private WaviRecordTools() {
    }

    /** Where the records come from: the role-scoped service methods the Waypoint pages use. */
    interface Sources {
        default com.waypoint.dto.myhr.MyHrTimesheetReportResponse timesheetReport(VerifiedMyHrActor actor,
                LocalDate from, LocalDate to, int page) {
            throw new IllegalStateException("Report source unavailable");
        }
        default com.waypoint.dto.myhr.MyHrWorkforceReportResponse workforceReport(VerifiedMyHrActor actor, int days) {
            throw new IllegalStateException("Report source unavailable");
        }
        default com.waypoint.dto.myhr.I983WorkflowResponse i983(VerifiedMyHrActor actor, String requestId) {
            throw new IllegalStateException("I-983 source unavailable");
        }
        default List<com.waypoint.entity.Notification> notifications(VerifiedMyHrActor actor) {
            throw new IllegalStateException("Notification source unavailable");
        }

        default long unreadNotificationCount(VerifiedMyHrActor actor) {
            throw new IllegalStateException("Notification source unavailable");
        }
        /** The user's own profile; null if there is none. */
        MyHrOwnProfileResponse ownProfile(VerifiedMyHrActor actor);

        /**
         * The user's own name as My Profile shows it: the employee-profile name, or for a Company Admin without one the
         * organization's admin name when that admin record is theirs. Null when none is recorded.
         */
        default String ownName(VerifiedMyHrActor actor, MyHrOwnProfileResponse self) {
            return self == null || self.name() == null || self.name().isBlank() ? null : self.name().strip();
        }

        /** The work e-mail on the user's own employee profile (what HR sees on the Employees page); null if none. */
        default String ownWorkEmail(VerifiedMyHrActor actor) {
            return null;
        }

        /** HR and Company Admin: the people their role lets them see (HR: direct reports; Admin: the organization). */
        List<EmployeeSummaryResponse> people(VerifiedMyHrActor actor);

        /** Every timesheet the user may see (their own, and those their role lets them review). */
        List<TimesheetResponse> timesheets(VerifiedMyHrActor actor);

        /** The user's own profile change requests. */
        List<ProfileChangeRequestResponse> ownProfileChanges(VerifiedMyHrActor actor);

        /** HR and Company Admin: the profile change requests their role lets them review. */
        List<ProfileChangeRequestResponse> profileChangesToReview(VerifiedMyHrActor actor);

        /** Every document request the user may see. */
        List<DocumentRequestResponse> documentRequests(VerifiedMyHrActor actor);

        /** The organization's payroll schedule. */
        String payrollSchedule(VerifiedMyHrActor actor);

        /** HR and Company Admin: a payroll period's readiness and who is not ready (the current period when null). */
        String payrollReadiness(VerifiedMyHrActor actor, YearMonth month);

        /**
         * HR and Company Admin: one page of the Payroll Readiness page's own data (period, cutoff, summary over everyone
         * in scope, and per-person rows); null where only the summary text is available.
         */
        default com.waypoint.dto.myhr.PayrollReadinessResponse payrollReadinessPage(VerifiedMyHrActor actor, YearMonth month,
                                                                                 int page, int size) {
            return null;
        }

        /** Company Admin: the Offer Letter Approvals page's list and counts; null where it cannot be read. */
        OfferLetterApprovalListResponse offerLetterApprovals(VerifiedMyHrActor actor);

        /** Company Admin: one page of the organization's Audit History; null where it cannot be read. */
        AuditHistoryResponse auditHistory(VerifiedMyHrActor actor, AuditQueryService.AuditHistoryQuery query);

        /**
         * HR and Company Admin: each person's timesheet coverage of a range, by the Payroll Readiness rules (see
         * PayrollReadinessService#rangeCoverage); null where it cannot be read.
         */
        default List<PayrollReadinessService.RangeCoverage> timesheetCoverage(VerifiedMyHrActor actor, LocalDate from,
                                                                             LocalDate to) {
            return null;
        }

        /** HR and Company Admin: employee user ID to active primary manager user ID, for the people they may list. */
        default Map<String, String> managerUserIds(VerifiedMyHrActor actor) {
            return Map.of();
        }

        /** HR and Company Admin: when a person's account record was created; null where it cannot be read. */
        LocalDateTime accountCreatedAt(VerifiedMyHrActor actor, String userId);
    }

    static List<WaviTool> catalog(Sources sources) {
        return List.of(people(sources), timesheets(sources), profileChanges(sources), documentRequests(sources),
                payroll(sources), auditHistory(sources), notifications(sources), i983Workflows(sources), workforceReport(sources),
                timesheetReport(sources), timesheetCoverage(sources));
    }

    private static WaviTool timesheetReport(Sources sources) {
        return tool(GET_TIMESHEET_REPORT, "The Reports page timesheet report for the signed-in reviewer, scoped to "
                        + "accessible people, with service totals, statuses and attention counts. The result remains inside "
                        + "Waypoint. Provide a date range and optionally a page.",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.dateRange("period", true, PAST_DAYS, FUTURE_DAYS,
                        "Report dates from/to, yyyy-MM-dd/yyyy-MM-dd"), pageSpec()), Set.of(UserRole.HR, UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    var period = arguments.dateRange("period");
                    Integer requestedPage = arguments.integer("page");
                    int page = requestedPage == null ? 1 : requestedPage;
                    var report = sources.timesheetReport(actor, period.from(), period.to(), page - 1);
                    if (report == null || report.summary() == null) throw new IllegalStateException("Report source unavailable");
                    var summary = report.summary();
                    StringBuilder text = new StringBuilder("Timesheet report")
                            .append(field("period", period)).append(field("matching timesheets", report.totalElements()))
                            .append(field("employees", summary.employees()))
                            // The service's definition (MyHrReportService.summarize), carried with the figure so it is
                            // never mistaken for Hours Overview, which excludes drafts and rejected entries and counts
                            // overlapping days once.
                            .append(field("entered hours (every daily entry dated in the period, all statuses including "
                                    + "draft and rejected, overlapping timesheets each counted; not Hours Overview)",
                                    summary.totalWorkedHours()))
                            .append(field("awaiting approval", summary.awaitingApproval())).append(field("approved", summary.approved()))
                            .append(field("rejected", summary.rejected())).append(field("draft", summary.draft()))
                            .append(field("exceptions", summary.exceptions())).append(".\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean shortened = appendRows(text, nonNull(report.content()), row -> "- " + row.employeeName()
                            + field("employee ID", row.employeeId()) + field("job title", row.designation())
                            + field("manager", row.reportingManagerName()) + field("period start", row.periodStartDate())
                            + field("period end", row.periodEndDate()) + field("hours", row.totalHours())
                            + field("status", row.status()) + field("issues", row.issues())
                            + field("submitted", row.submittedAt()) + field("reviewed", row.reviewedAt())
                            + field("review comment", row.reviewComment()) + field("change reason", row.changeReason()),
                            row -> row(row.employeeName(), row.status() == null ? null : row.status().name(),
                                    row.periodStartDate(), row.periodEndDate(), "hours", row.totalHours(),
                                    "submitted", row.submittedAt(), "reviewed", row.reviewedAt()), typed, null);
                    for (var item : nonNull(report.attentionRequired())) {
                        text.append("Attention").append(field("issue", item.label())).append(field("count", item.count())).append(".\n");
                    }
                    boolean partial = shortened || report.totalPages() > 1;
                    if (report.totalPages() > 1) text.append("Report page ").append(page).append(" of ")
                            .append(report.totalPages()).append("; the summary covers all matching records.\n");
                    return withTotals(result(text, pages(actor, MyHrConversationIntents.Page.REPORTS),
                            (int) Math.min(Integer.MAX_VALUE, report.totalElements()), partial, false, typed));
                });
    }

    /**
     * Who has not covered the required work days of a period with timesheets, computed by the service with the Payroll
     * Readiness rules for any range (a week, a month). It separates no record at all, draft-only or rejected coverage,
     * submitted and approved days, and days not yet due; it is not payroll readiness and says so.
     */
    private static WaviTool timesheetCoverage(Sources sources) {
        return tool(GET_TIMESHEET_COVERAGE, "HR and Company Admin: for a date range (at most 93 days), each person's "
                        + "timesheet coverage of the required work days, computed by Waypoint: timesheet records touching "
                        + "the range, statuses, required, submitted and approved days, and required days up to today that "
                        + "are not covered (missing). Use it for who has missing or incomplete timesheets for a week or "
                        + "month. It is not payroll readiness (use get_payroll for that). Required: period "
                        + "(yyyy-MM-dd/yyyy-MM-dd).",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.dateRange("period", true, PAST_DAYS, FUTURE_DAYS,
                        "Range from/to, yyyy-MM-dd/yyyy-MM-dd"), pageSpec()),
                Set.of(UserRole.HR, UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    List<String> pages = pages(actor, MyHrConversationIntents.Page.PAYROLL_READINESS);
                    var period = arguments.dateRange("period");
                    if (java.time.temporal.ChronoUnit.DAYS.between(period.from(), period.to()) > 92) {
                        return WaviToolResult.notAvailable("RANGE_TOO_LONG",
                                "Timesheet coverage is computed for at most 93 days at a time; ask for a shorter period.", pages);
                    }
                    List<PayrollReadinessService.RangeCoverage> people = sources.timesheetCoverage(actor, period.from(), period.to());
                    if (people == null) {
                        return WaviToolResult.notAvailable("SOURCE_UNAVAILABLE", "Timesheet coverage can't be read right now.", pages);
                    }
                    long none = people.stream().filter(row -> row.timesheetRecords() == 0).count();
                    long missing = people.stream().filter(row -> row.dueMissingDays() > 0).count();
                    long incomplete = people.stream().filter(row -> row.dueMissingDays() > 0 && row.timesheetRecords() > 0).count();
                    StringBuilder text = new StringBuilder("Timesheet coverage")
                            .append(field("period", period))
                            .append(field("people", people.size()))
                            .append(" (accounts ACTIVE now, as on Payroll Readiness; historical account status is not "
                                    + "recorded, so each is treated as required for the whole period)")
                            .append(field("people with required days not covered up to today", missing))
                            .append(field("with no timesheet record in the period (MISSING_TIMESHEET)", none))
                            .append(field("with records but days not covered (INCOMPLETE_TIMESHEET)", incomplete))
                            .append(". Required days are work days (weekends only when configured); a day counts as covered "
                                    + "only by SUBMITTED or APPROVED time; days after today are not yet due. This is "
                                    + "coverage, not payroll readiness.\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean partial = appendRows(text, people, row -> "- " + row.name()
                                    + " | " + coverageState(row)
                                    + field("timesheet records", row.timesheetRecords())
                                    + field("statuses", row.statuses() == null || row.statuses().isEmpty() ? null
                                            : row.statuses().stream().map(Enum::name).toList())
                                    + field("required days", row.requiredDays())
                                    + field("required days due so far", row.dueRequiredDays())
                                    + field("missing days", row.dueMissingDays())
                                    + field("submitted days", row.submittedDays())
                                    + field("approved days", row.approvedDays())
                                    + (row.draftCoverage() ? " | has DRAFT days (not covered until submitted)" : "")
                                    + (row.rejectedCoverage() ? " | has REJECTED days" : "")
                                    + field("manager", row.managerName())
                                    + (row.startDate() != null && row.startDate().isAfter(period.from())
                                            ? " | start date " + row.startDate() + " (after the period began)" : ""),
                            row -> row(row.name(), coverageState(row), period.from(), period.to(),
                                    "timesheet records", row.timesheetRecords(), "required days", row.requiredDays(),
                                    "required days due so far", row.dueRequiredDays(), "missing days", row.dueMissingDays(),
                                    "submitted days", row.submittedDays(), "approved days", row.approvedDays(),
                                    "start date", row.startDate()),
                            typed, arguments);
                    if (people.isEmpty()) text.append("No one in your scope is required to submit timesheets for this period.\n");
                    return result(text, pages, people.size(), partial, false, typed);
                });
    }

    /** The coverage state in the system's own terms; COVERED when every day due so far is covered. */
    static String coverageState(PayrollReadinessService.RangeCoverage row) {
        if (row.dueMissingDays() == 0) return row.dueRequiredDays() == 0 ? "NOT_YET_DUE" : "COVERED";
        return row.timesheetRecords() == 0 ? "MISSING_TIMESHEET" : "INCOMPLETE_TIMESHEET";
    }

    private static WaviTool workforceReport(Sources sources) {
        return tool(GET_WORKFORCE_REPORT, "The Reports page workforce report for the signed-in reviewer. "
                        + "Includes scope, employee and manager counts, employee hours and timesheet statuses. "
                        + "The result remains inside Waypoint. Optional period in days and page.",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.integer("days", false, 1, 366,
                        "Report period in days, 30 by default"), pageSpec()), Set.of(UserRole.HR, UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    Integer days = arguments.integer("days");
                    var report = sources.workforceReport(actor, days == null ? 30 : days);
                    if (report == null) throw new IllegalStateException("Report source unavailable");
                    var rows = nonNull(report.employees());
                    // What the Reports page counts, stated so it is never mixed up with another page's population: every
                    // employee profile in scope (active and inactive accounts), hours from SUBMITTED and APPROVED
                    // timesheets submitted within the period. Breakdowns are counted here over every row, not a page.
                    StringBuilder text = new StringBuilder("Workforce report (Reports page: every employee profile in scope, "
                            + "active and inactive accounts; hours are from SUBMITTED and APPROVED timesheets submitted in the "
                            + "last " + report.periodDays() + " days)")
                            .append(field("scope", report.scope()))
                            .append(field("employees", report.totalEmployees())).append(field("active", report.activeEmployees()))
                            .append(field("inactive (every account that is not ACTIVE: INACTIVE, BLOCKED or no status recorded)",
                                    report.inactiveEmployees()))
                            .append(field("managers", report.totalManagers()))
                            // Every row is counted, a missing value as NOT_RECORDED, so the breakdowns add up to the total.
                            .append(counts(rows, row -> recorded(label(row.employmentType())), "by employment type"))
                            .append(counts(rows, row -> recorded(label(row.accountStatus())), "by account status"))
                            .append(counts(rows, row -> label(row.timesheetStatus()), "by latest timesheet status"))
                            .append(".\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean partial = appendRows(text, rows, row -> "- " + row.name()
                            + field("employee ID", row.employeeId()) + field("job title", row.designation())
                            + field("employment type", row.employmentType()) + field("status", row.accountStatus())
                            + field("manager", row.reportingManagerName()) + field("hours", row.totalHours())
                            + field("timesheet status", row.timesheetStatus()),
                            row -> row(row.name(), null, null, null, "hours", row.totalHours()), typed, arguments);
                    if (!nonNull(report.managerSummary()).isEmpty()) {
                        text.append("Manager summary:\n");
                        boolean managersPartial = appendRows(text, nonNull(report.managerSummary()),
                                row -> "- " + row.managerName() + field("direct reports", row.directReportCount()),
                                row -> row(row.managerName(), null, null, null, "direct reports", row.directReportCount()),
                                typed, arguments);
                        partial |= managersPartial;
                    }
                    return withTotals(result(text, pages(actor, MyHrConversationIntents.Page.REPORTS),
                            (int) Math.min(Integer.MAX_VALUE, report.totalEmployees()), partial, false, typed));
                });
    }

    /** Workflow details are read through the existing request-level authorization; content remains local. */
    private static WaviTool i983Workflows(Sources sources) {
        return tool(GET_I983_WORKFLOWS, "Authorized signed I-983 workflow details, including status, review, "
                        + "versions and history. The result stays in Waypoint. Optional person and page filters.",
                WaviToolArguments.Schema.of(pageSpec()), (actor, arguments, context) -> {
                    Set<String> permitted = scope(sources, actor);
                    List<DocumentRequestResponse> requests = nonNull(sources.documentRequests(actor)).stream()
                            .filter(request -> request.documentType() == com.waypoint.enums.RequestedDocumentType.I983
                                    && request.originalDocumentId() != null && request.id() != null)
                            .filter(request -> permitted.contains(request.requestedForUserId())
                                    || permitted.contains(request.requestedByUserId()))
                            .filter(request -> context.person() == null
                                    || matches(context, request.requestedForUserId(), request.requestedForName())
                                    || matches(context, request.requestedByUserId(), request.requestedByName()))
                            .toList();
                    int page = arguments.integer("page") == null ? 1 : arguments.integer("page");
                    // One workflow per page keeps a large history from silently pushing other workflows off the page.
                    int from = Math.min(page - 1, requests.size());
                    int to = Math.min(from + 1, requests.size());
                    StringBuilder text = new StringBuilder("Signed I-983 workflows matching: ")
                            .append(requests.size()).append(". Showing ").append(from + (from < to ? 1 : 0))
                            .append(" to ").append(to).append(".\n");
                    List<com.waypoint.dto.myhr.I983WorkflowResponse> records = new ArrayList<>();
                    for (DocumentRequestResponse request : requests.subList(from, to)) {
                        var detail = sources.i983(actor, request.id());
                        if (detail == null) throw new IllegalStateException("I-983 detail unavailable");
                        records.add(detail);
                    }
                    boolean shortened = appendRows(text, records, WaviRecordTools::i983Row, null);
                    if (to < requests.size()) {
                        text.append(page < MAX_PAGES ? "More workflows are available on page " + (page + 1) + ".\n"
                                : "Further workflows are outside the available page limit.\n");
                    }
                    return result(text, pages(actor, MyHrConversationIntents.Page.DOCUMENT_REQUESTS),
                            requests.size(), shortened || from > 0 || to < requests.size(), false);
                });
    }

    private static String i983Row(com.waypoint.dto.myhr.I983WorkflowResponse record) {
        DocumentRequestResponse request = record.request();
        StringBuilder row = new StringBuilder("- I-983")
                .append(field("for", request == null ? null : request.requestedForName()))
                .append(field("status", request == null ? null : request.status()))
                .append(field("submitted", record.submittedAt()))
                .append(field("reviewed by", record.reviewedByName()))
                .append(field("reviewed", record.reviewedAt()))
                .append(field("approved by", record.approvedByName()))
                .append(field("approved", record.approvedAt()))
                .append(field("return reason", record.returnReason()))
                .append(field("signed copy current", record.signedIsCurrent() ? "yes" : "no"))
                .append(field("review available", record.canReview() ? "yes" : "no"))
                .append(field("resubmission available", record.canResubmit() ? "yes" : "no"));
        for (var version : nonNull(record.versions())) {
            row.append(" | version ").append(version.version())
                    .append(field("kind", version.kind())).append(field("file", version.fileName()))
                    .append(field("uploaded by", version.uploadedByName())).append(field("uploaded", version.uploadedAt()))
                    .append(field("signatory", version.signatoryName())).append(field("signatory title", version.signatoryTitle()))
                    .append(field("signature date", version.signatureEffectiveDate())).append(field("signature pages", version.signaturePages()));
        }
        for (var event : nonNull(record.history())) {
            row.append(" | history").append(field("action", event.action())).append(field("by", event.actorName()))
                    .append(field("at", event.at())).append(field("from", event.fromStatus()))
                    .append(field("to", event.toStatus())).append(field("details", event.detail()));
        }
        return row.toString();
    }

    /** The notification service scopes both reads to the authenticated recipient. Content stays local. */
    private static WaviTool notifications(Sources sources) {
        return tool(GET_NOTIFICATIONS, "The signed-in user's recent notifications and unread count. "
                        + "Notification contents are withheld from the model and shown locally. "
                        + "The list contains at most the latest 100; the unread count covers all notifications.",
                WaviToolArguments.Schema.of(pageSpec()), (actor, arguments, context) -> {
                    List<com.waypoint.entity.Notification> items = nonNull(sources.notifications(actor));
                    long unread = sources.unreadNotificationCount(actor);
                    StringBuilder text = new StringBuilder("Your unread notifications: ").append(unread)
                            .append(". Recent notifications shown: ").append(items.size()).append(".\n");
                    boolean partial = appendRows(text, items, item -> "- "
                            + (item.getTitle() == null ? "Notification" : item.getTitle())
                            + field("message", item.getMessage()) + field("created", item.getCreatedAt())
                            + field("read", Boolean.TRUE.equals(item.getIsRead()) ? "yes" : "no"), arguments);
                    if (items.size() >= 100) {
                        text.append("The service returns at most the latest 100 notifications; older items may exist.\n");
                    }
                    return result(text, List.of(), items.size(), partial || items.size() >= 100, false);
                });
    }

    // --- People ------------------------------------------------------------------------------------------------------

    private record PersonRow(String userId, String name, boolean you, String role, String jobTitle, String manager,
                             String status, LocalDate start, String employeeId, String workEmail, String personalEmail,
                             String phone, String address, String employmentType, String ownAccount) {
    }

    /**
     * The rest of the user's own My Profile record, as values Waypoint fills in: first and last name (the row itself
     * shows the person only as a handle), sign-in e-mail, login ID and the organization card (its e-mail only for a
     * Company Admin, as My Profile shows it).
     */
    private static String ownAccount(VerifiedMyHrActor actor, MyHrOwnProfileResponse self) {
        return privateField("first name", self.firstName()) + privateField("last name", self.lastName())
                + privateField("sign-in email", self.accountEmail()) + privateField("login ID", self.loginId())
                + privateField("organization", self.organizationName())
                + privateField("organization code", self.organizationCode())
                + (actor.role() == UserRole.COMPANY_ADMIN ? privateField("organization email", self.organizationEmail()) : "");
    }

    private static WaviTool people(Sources sources) {
        return tool(GET_PEOPLE, "The people the user can see in Waypoint and their work facts. Employee: themselves and "
                        + "their reporting manager. HR: themselves and their direct reports. Company Admin: everyone in "
                        + "the organization. The user's own row, marked (you), is their My Profile: use it for any question "
                        + "about themselves. Each person: role, job title, employment type, reporting manager, account "
                        + "status, start date, employee ID, work e-mail (the employee profile's work address) and personal "
                        + "e-mail; the user's own row also has their phone, address, sign-in e-mail (the address they log in "
                        + "with), login ID and organization (identifiers, contact details and the organization as "
                        + "placeholders Waypoint fills in). A field missing from a row is not recorded in Waypoint; the reporting manager is always stated on the user's own row (a name, assigned with no name recorded, or none assigned). Rows marked "
                        + "'possible name match' are candidates based on the question, not confirmed identities. "
                        + "Ask the user to distinguish candidates when the name is incomplete, approximate or ambiguous "
                        + "before attributing records. Optional filters: person "
                        + "(a handle), kind (role), status, joined (start-date range), page. Use it for who someone is, a "
                        + "person's details, and to list, count or compare people; filter and count the rows yourself.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("kind", false, withAny(UserRole.values()), "The person's role; ANY by default"),
                        WaviToolArguments.Spec.enumOf("status", false, withAny(AccountStatus.values()), "Account status; ANY by default"),
                        WaviToolArguments.Spec.dateRange("joined", false, PAST_DAYS * 5, FUTURE_DAYS,
                                "Start dates from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    List<PersonRow> rows = new ArrayList<>();
                    MyHrOwnProfileResponse self = quietlyOne(() -> sources.ownProfile(actor));
                    String ownManager = self == null || self.reportingManager() == null ? null : self.reportingManager().name();
                    if (ownManager != null && ownManager.isBlank()) ownManager = null;
                    // The own row states the reporting line explicitly: a named manager, a manager assigned whose name
                    // is not on record, or none assigned. A missing field must never be read as "none".
                    String ownManagerFact = self == null ? null : self.reportingManager() == null ? "none assigned"
                            : ownManager != null ? ownManager : assignedWithoutName(self.reportingManager().roleLabel());
                    if (self != null) {
                        String ownName = quietlyOne(() -> sources.ownName(actor, self));
                        String ownWorkEmail = quietlyOne(() -> sources.ownWorkEmail(actor));
                        rows.add(new PersonRow(actor.userId(), ownName == null ? "(no name recorded)" : ownName, true,
                                label(actor.role()), self.designation(), ownManagerFact, label(self.accountStatus()),
                                self.startDate(), self.employeeId(), ownWorkEmail, self.personalEmail(), self.phoneNumber(),
                                address(self), label(self.employmentType()), ownAccount(actor, self)));
                    }
                    String managerLine = null;
                    if (reviewer(actor)) {
                        List<EmployeeSummaryResponse> listed = nonNull(sources.people(actor));
                        Map<String, String> managerIds = managerIds(sources, actor);
                        Map<String, String> listedNames = new LinkedHashMap<>();
                        for (EmployeeSummaryResponse person : listed) {
                            if (person.userId() != null) listedNames.put(person.userId(), person.name());
                        }
                        for (EmployeeSummaryResponse person : listed) {
                            if (actor.userId().equals(person.userId())) continue;
                            String manager = managerReference(actor, managerIds.get(person.userId()),
                                    person.reportingManagerName(), listedNames);
                            rows.add(new PersonRow(person.userId(), person.name(), false, person.personType(),
                                    person.designation(), manager, label(person.accountStatus()),
                                    person.startDate(), person.employeeId(), person.workEmail(), person.personalEmail(),
                                    null, null, label(person.employmentType()), ""));
                        }
                    } else if (ownManager != null) {
                        managerLine = "- " + ownManager + " | your reporting manager (an Employee sees only the name)";
                    } else if (self != null && self.reportingManager() != null) {
                        managerLine = "- your reporting manager: " + assignedWithoutName(self.reportingManager().roleLabel());
                    }
                    final String manager = ownManager;
                    String kind = choice(arguments, "kind");
                    String status = choice(arguments, "status");
                    WaviToolArguments.DateRange joined = arguments.dateRange("joined");
                    List<PersonRow> matching = rows.stream()
                            .filter(row -> matches(context, row.userId(), row.name()))
                            .filter(row -> kind == null || kind.equalsIgnoreCase(row.role()))
                            .filter(row -> status == null || status.equalsIgnoreCase(row.status()))
                            .filter(row -> joined == null || within(row.start(), joined))
                            .toList();
                    // The reporting manager an Employee sees by name only: shown (and counted) when the question is
                    // about everyone the user can see, or about that manager.
                    boolean managerAsked = context.person() == null || (context.person().name() != null && manager != null
                            && context.person().name().strip().equalsIgnoreCase(manager.strip()));
                    boolean showManager = managerLine != null && managerAsked && kind == null && status == null && joined == null;
                    int total = matching.size() + (showManager ? 1 : 0);
                    StringBuilder text = new StringBuilder("People you can see in Waypoint that match: ")
                            .append(total).append(counts(matching, PersonRow::role, "by role"))
                            .append(counts(matching, PersonRow::status, "by status"))
                            .append(counts(matching, row -> recorded(row.employmentType()), "by employment type"))
                            .append(" (the Employees page's list, plus you)");
                    // The same count without the signed-in user: the figure for "my team", "my employees" or "the
                    // people I manage", stated by the server so it is never an unsupported subtraction.
                    long others = matching.stream().filter(row -> !row.you()).count() + (showManager ? 1 : 0);
                    if (others != total) {
                        text.append("; not counting you: ").append(others)
                                .append(counts(matching.stream().filter(row -> !row.you()).toList(), PersonRow::status, "by status"));
                    }
                    text.append(".\n");
                    if (self == null) text.append("Your own profile could not be read right now, so your own row is missing.\n");
                    if (total == 0) {
                        text.append(context.person() != null
                                ? "That person is not among the people you are permitted to see with these filters.\n"
                                : "No one you are permitted to see matches these filters.\n");
                    }
                    // Which of them the user's own question names, as typed (also lowercase or misspelled). They are
                    // listed first, so a long list that is cut short never loses the person the question is about.
                    Set<PersonRow> named = context.person() == null ? namedInQuestion(context.message(), matching) : Set.of();
                    List<PersonRow> ordered = new ArrayList<>(named);
                    matching.stream().filter(row -> !named.contains(row)).forEach(ordered::add);
                    List<WaviToolResult.Row> typedPeople = new ArrayList<>();
                    if (showManager) {
                        text.append(managerLine).append('\n');
                        typedPeople.add(row(manager, null, null, null));
                    }
                    boolean partial = appendRows(text, ordered, row -> "- " + row.name() + (row.you() ? " (you)" : "")
                            + (named.contains(row) ? " | possible name match" : "")
                            + field("role", row.role()) + field("job title", row.jobTitle())
                            + field("employment type", row.employmentType())
                            + field("reporting manager", row.manager()) + field("status", row.status())
                            + field("start date", row.start()) + privateField("employee ID", row.employeeId())
                            + privateField("work email", row.workEmail())
                            + privateField("personal email", row.personalEmail()) + privateField("phone", row.phone())
                            + privateField("address", row.address()) + row.ownAccount(),
                            row -> row(row.you() ? row.name() + " (you)" : row.name(), row.status(), null, null, "start date", row.start()),
                            typedPeople, arguments);
                    return result(text, pages(actor, MyHrConversationIntents.Page.EMPLOYEES), total, partial, self == null,
                            typedPeople);
                });
    }

    /**
     * The people the user's own message names: a full name, else a first or last name, else one typing slip away from
     * one (see MyHrChatService.oneSlipApart). Compared only with people the user may already see.
     */
    private static Set<PersonRow> namedInQuestion(String message, List<PersonRow> rows) {
        if (message == null || message.isBlank()) return Set.of();
        String text = " " + message.toLowerCase(java.util.Locale.ROOT).replace('’', '\'').replaceAll("'s\\b", "")
                .replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ") + " ";
        String[] words = text.strip().split(" ");
        Set<PersonRow> full = new LinkedHashSet<>();
        Set<PersonRow> part = new LinkedHashSet<>();
        Set<PersonRow> near = new LinkedHashSet<>();
        for (PersonRow row : rows) {
            if (row.you() || row.name() == null || row.name().isBlank()) continue;
            String name = row.name().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").strip();
            if (text.contains(" " + name + " ")) {
                full.add(row);
                continue;
            }
            for (String piece : name.split(" ")) {
                if (piece.length() >= 3 && text.contains(" " + piece + " ")) part.add(row);
                for (String word : words) {
                    if (MyHrChatService.oneSlipApart(word, piece)) near.add(row);
                }
            }
        }
        return !full.isEmpty() ? full : !part.isEmpty() ? part : near;
    }

    // --- Timesheets --------------------------------------------------------------------------------------------------

    private static WaviTool timesheets(Sources sources) {
        return tool(GET_TIMESHEETS, "Timesheet records the user can see: their own, and for HR their direct reports' and "
                        + "for a Company Admin the organization's submitted ones. Each record: person, work period, status, "
                        + "total hours, submitted and reviewed dates, reviewer, review comment, change reason, and whether "
                        + "it is awaiting the user's review; detail DAILY adds the hours entered per day. Hours Overview "
                        + "uses Waypoint's overlap and rejected-entry rules and excludes drafts; it is recorded "
                        + "Hours Overview, not proof of actual hours worked or a payroll total. The latest "
                        + "submission date is computed before pagination. Optional filters: person (a handle), period (records overlapping "
                        + "yyyy-MM-dd/yyyy-MM-dd; with a period the totals count only the days inside it), status (OPEN = "
                        + "still in progress: submitted and awaiting review, a draft, or a rejection not yet resubmitted), "
                        + WAITING_ON_TEXT + ", page. Use it for any timesheet or hours question. Without a person filter a reviewer's result states each "
                        + "person's Hours Overview total for the period, computed by Waypoint: one call is enough to compare, rank "
                        + "or add up people's hours; quote those totals rather than adding records yourself.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.dateRange("period", false, PAST_DAYS, FUTURE_DAYS,
                                "Work dates from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(TimesheetStatus.values()),
                                "ANY by default; OPEN for every timesheet still in progress"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.enumOf("detail", false, List.of("SUMMARY", "DAILY"),
                                "SUMMARY (default) or DAILY for the hours entered per day"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    WaviToolArguments.DateRange period = arguments.dateRange("period");
                    String status = choice(arguments, "status");
                    boolean daily = "DAILY".equals(arguments.text("detail"));
                    String waitingOn = choice(arguments, WAITING_ON);
                    Set<String> scope = scope(sources, actor);
                    List<TimesheetResponse> visibleSheets = nonNull(sources.timesheets(actor)).stream()
                            .filter(sheet -> scope.contains(sheet.employeeUserId())).toList();
                    List<TimesheetResponse> matching = visibleSheets.stream()
                            .filter(sheet -> matches(context, sheet.employeeUserId(), sheet.employeeName()))
                            .filter(sheet -> status == null || (OPEN.equals(status) ? openTimesheet(sheet, visibleSheets)
                                    : sheet.status() != null && status.equals(sheet.status().name())))
                            .filter(sheet -> waitingOn(waitingOn, timesheetWaiter(actor, sheet, visibleSheets)))
                            .filter(sheet -> period == null || overlaps(sheet.periodStartDate(), sheet.periodEndDate(), period))
                            .sorted(Comparator.comparing(TimesheetResponse::periodStartDate,
                                    Comparator.nullsLast(Comparator.<LocalDate>reverseOrder())))
                            .toList();
                    StringBuilder text = new StringBuilder("Timesheets you can see that match: ").append(matching.size())
                            .append(counts(matching, sheet -> sheet.status() == null ? null : sheet.status().name(), "by status"))
                            .append(".\n")
                            .append(breakdown(matching, sheet -> timesheetWaiter(actor, sheet, visibleSheets),
                                    TimesheetResponse::employeeUserId,
                                    sheet -> (sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName())
                                            + (actor.userId().equals(sheet.employeeUserId()) ? " (you)" : ""),
                                    sheet -> sheet.status() == null ? null : sheet.status().name(),
                                    "Timesheets per person, by status"));
                    // Use the existing Hours Overview consolidation, separately for each authorized person.
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    Map<String, BigDecimal> hours = new LinkedHashMap<>();
                    Map<String, Integer> sheets = new LinkedHashMap<>();
                    Map<String, String> names = new LinkedHashMap<>();
                    Map<String, List<TimesheetResponse>> byPerson = new LinkedHashMap<>();
                    boolean hoursIncomplete = false;
                    for (TimesheetResponse sheet : matching) {
                        String id = sheet.employeeUserId();
                        names.putIfAbsent(id, sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName());
                        sheets.merge(id, 1, Integer::sum);
                        byPerson.computeIfAbsent(id, ignored -> new ArrayList<>()).add(sheet);
                        if (sheet.status() != TimesheetStatus.DRAFT && (sheet.entries() == null || sheet.entries().isEmpty()
                                || sheet.entries().stream().anyMatch(entry -> entry == null || entry.workDate() == null
                                || entry.hoursWorked() == null))) hoursIncomplete = true;
                    }
                    LocalDate from = period == null ? matching.stream().map(TimesheetResponse::periodStartDate)
                            .filter(java.util.Objects::nonNull).min(LocalDate::compareTo).orElse(null) : period.from();
                    LocalDate to = period == null ? matching.stream().map(TimesheetResponse::periodEndDate)
                            .filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null) : period.to();
                    if (!matching.isEmpty() && (from == null || to == null || from.isAfter(to))) hoursIncomplete = true;
                    BigDecimal all = BigDecimal.ZERO;
                    if (!hoursIncomplete && from != null && to != null) {
                        for (var person : byPerson.entrySet()) {
                            BigDecimal total = TimesheetEffectiveHours.computeViewHours(person.getValue(), from, to).total();
                            hours.put(person.getKey(), total);
                            all = all.add(total);
                        }
                    }
                    if (hoursIncomplete) {
                        text.append("Hours Overview cannot be calculated completely from the available daily entries.\n");
                    } else if (!matching.isEmpty()) {
                        text.append("Hours Overview").append(period == null ? "" : " within " + period.from() + " to " + period.to())
                                .append(": ").append(plain(all)).append(" h in total, using Waypoint's overlap and rejected-entry rules")
                                .append(status == null && waitingOn == null ? "" : " on the filtered records only")
                                .append("; drafts are excluded, and this is not a payroll total or proof of actual hours worked.\n");
                        // A reviewer's list includes their own timesheets: the team figure without them, from the server.
                        if (hours.containsKey(actor.userId()) && hours.size() > 1) {
                            text.append("Hours Overview not counting you (your team only): ")
                                    .append(plain(all.subtract(hours.get(actor.userId())))).append(" h.\n");
                        }
                    }
                    matching.stream().map(TimesheetResponse::submittedAt).filter(java.util.Objects::nonNull)
                            .max(LocalDateTime::compareTo).ifPresent(latest -> text.append("Latest submission date among matching records: ")
                                    .append(day(latest)).append(".\n"));
                    boolean ambiguous = names.values().stream().map(name -> name.strip().toLowerCase(java.util.Locale.ROOT))
                            .distinct().count() != names.size();
                    if (ambiguous) {
                        text.append("Some people have indistinguishable names; individual rows and totals cannot be attributed reliably. Ask for clarification before attributing them.\n");
                    } else if (!hoursIncomplete && (hours.size() > 1 || (hours.size() == 1 && reviewer(actor)))) {
                        text.append("Per person:\n");
                        hours.forEach((id, sum) -> {
                            text.append("- ").append(names.get(id)).append(actor.userId().equals(id) ? " (you)" : "")
                                    .append(": ").append(plain(sum))
                                    .append(" h in ").append(sheets.get(id)).append(sheets.get(id) == 1 ? " timesheet\n" : " timesheets\n");
                            typed.add(row(names.get(id), null, from, to, "hours", sum, "timesheets", sheets.get(id)));
                        });
                    }
                    if (matching.isEmpty()) text.append("No timesheet you are permitted to see matches these filters.\n");
                    else text.append("Records (newest first):\n");
                    boolean partial = appendRows(text, matching, sheet -> timesheetRow(actor, sheet, daily, period),
                            sheet -> timesheetTyped(actor, sheet, daily, period), typed, arguments);
                    return result(text, pages(actor, MyHrConversationIntents.Page.TIMESHEETS), matching.size(), partial,
                            false, typed);
                });
    }

    private static String timesheetRow(VerifiedMyHrActor actor, TimesheetResponse sheet, boolean daily,
                                       WaviToolArguments.DateRange period) {
        boolean own = actor.userId().equals(sheet.employeeUserId());
        boolean awaiting = !own && sheet.status() == TimesheetStatus.SUBMITTED
                && (actor.role() == UserRole.COMPANY_ADMIN || actor.userId().equals(sheet.reportingManagerUserId()));
        StringBuilder row = new StringBuilder("- ").append(own ? "you" : sheet.employeeName())
                .append(" | ").append(sheet.periodStartDate()).append(" to ").append(sheet.periodEndDate())
                .append(" | ").append(sheet.status() == null ? "UNKNOWN" : sheet.status().name())
                .append(" | ").append(plain(sheet.totalHours())).append(" h")
                .append(field("submitted", day(sheet.submittedAt())))
                .append(sheet.reviewedAt() == null ? "" : " | reviewed " + day(sheet.reviewedAt()) + " by "
                        + reviewer(actor, sheet.reviewedByUserId(), sheet.reportingManagerUserId(), sheet.reportingManagerName()))
                .append(field("review comment", sheet.reviewComment()))
                .append(field("change reason", sheet.changeReason()))
                .append(awaiting ? " | awaiting your review" : "");
        if (daily && sheet.entries() != null) {
            List<String> days = new ArrayList<>();
            for (TimesheetEntryResponse entry : sheet.entries()) {
                if (entry == null || entry.workDate() == null) continue;
                if (period != null && !within(entry.workDate(), period)) continue;
                days.add(entry.workDate() + " " + plain(entry.hoursWorked()) + " h"
                        + (entry.entryType() == null || "WORK".equals(entry.entryType().name()) ? "" : " (" + entry.entryType().name() + ")"));
            }
            if (!days.isEmpty()) row.append("\n    daily: ").append(String.join("; ", days));
        }
        return row.toString();
    }

    /** The typed fields of {@link #timesheetRow}: the same record, the same figures and dates. */
    private static WaviToolResult.Row timesheetTyped(VerifiedMyHrActor actor, TimesheetResponse sheet, boolean daily,
                                                     WaviToolArguments.DateRange period) {
        boolean own = actor.userId().equals(sheet.employeeUserId());
        List<Object> values = new ArrayList<>(List.of("hours", sheet.totalHours() == null ? BigDecimal.ZERO : sheet.totalHours()));
        if (sheet.submittedAt() != null) values.addAll(List.of("submitted", sheet.submittedAt()));
        if (sheet.reviewedAt() != null) values.addAll(List.of("reviewed", sheet.reviewedAt()));
        if (daily && sheet.entries() != null) {
            for (TimesheetEntryResponse entry : sheet.entries()) {
                if (entry == null || entry.workDate() == null) continue;
                if (period != null && !within(entry.workDate(), period)) continue;
                values.addAll(List.of("day " + entry.workDate(), entry.workDate()));
                if (entry.hoursWorked() != null) values.addAll(List.of("hours " + entry.workDate(), entry.hoursWorked()));
            }
        }
        return row(own ? "you" : sheet.employeeName(), sheet.status() == null ? "UNKNOWN" : sheet.status().name(),
                sheet.periodStartDate(), sheet.periodEndDate(), values.toArray());
    }

    // --- Profile change requests -------------------------------------------------------------------------------------

    private static WaviTool profileChanges(Sources sources) {
        return tool(GET_PROFILE_CHANGE_REQUESTS, "Profile change requests the user can see: their own, and for HR and "
                        + "Company Admin the ones they review. Each request: person, field, status, requested date, reason, "
                        + "when and by whom it was processed, the comment, and whether it is awaiting the user's review. "
                        + "The old and new values are never available in chat (they are on the Profile Change Requests "
                        + "page). A pending request states who it is waiting on. Optional filters: person (a handle), "
                        + "whose (MINE, OTHERS or ALL), status (OPEN = still awaiting a decision), "
                        + WAITING_ON_TEXT + ", requested (date range), page. Filter, count and compare yourself.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("whose", false, List.of("ALL", "MINE", "OTHERS"), "ALL by default"),
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(ProfileChangeStatus.values()),
                                "ANY by default; OPEN for every request still awaiting a decision"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.dateRange("requested", false, PAST_DAYS, 0, "Requested from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    String waitingOn = choice(arguments, WAITING_ON);
                    String whose = arguments.text("whose") == null ? "ALL" : arguments.text("whose");
                    Map<String, ProfileChangeRequestResponse> byId = new LinkedHashMap<>();
                    if (!"OTHERS".equals(whose)) {
                        for (ProfileChangeRequestResponse request : quietly(() -> sources.ownProfileChanges(actor))) {
                            byId.put(key(request.id(), byId.size()), request);
                        }
                    }
                    // The review page's own list is already authorized by its service (HR: every request assigned to
                    // them, also after a reporting change; Company Admin: the organization's). Wavy shows the same rows.
                    Set<ProfileChangeRequestResponse> reviewable = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                    if (!"MINE".equals(whose) && reviewer(actor)) {
                        for (ProfileChangeRequestResponse request : quietly(() -> sources.profileChangesToReview(actor))) {
                            if ("OTHERS".equals(whose) && actor.userId().equals(request.requesterUserId())) continue;
                            if (byId.putIfAbsent(key(request.id(), byId.size()), request) == null) reviewable.add(request);
                        }
                    }
                    String chosen = choice(arguments, "status");
                    // OPEN: the one status in which a profile change still awaits a decision.
                    String status = OPEN.equals(chosen) ? ProfileChangeStatus.PENDING.name() : chosen;
                    WaviToolArguments.DateRange requested = arguments.dateRange("requested");
                    Set<String> scope = scope(sources, actor);
                    List<ProfileChangeRequestResponse> matching = byId.values().stream()
                            .filter(request -> scope.contains(request.requesterUserId()) || reviewable.contains(request))
                            .filter(request -> matches(context, request.requesterUserId(), request.employeeName()))
                            .filter(request -> status == null || (request.status() != null && status.equals(request.status().name())))
                            .filter(request -> waitingOn(waitingOn, profileChangeWaiter(actor, request)))
                            .filter(request -> requested == null || within(day(request.requestedAt()), requested))
                            .sorted(Comparator.comparing(ProfileChangeRequestResponse::requestedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    StringBuilder text = new StringBuilder("Profile change requests you can see that match: ")
                            .append(matching.size())
                            .append(counts(matching, request -> request.status() == null ? null : request.status().name(), "by status"))
                            .append(counts(matching, request -> request.fieldName() == null ? null : request.fieldName().name(), "by field"))
                            .append(".\n")
                            .append(breakdown(matching, request -> profileChangeWaiter(actor, request),
                                    ProfileChangeRequestResponse::requesterUserId,
                                    request -> requester(actor, request, scope),
                                    request -> request.status() == null ? null : request.status().name(),
                                    "Requests per person who asked, by status"));
                    if (matching.isEmpty()) text.append("No profile change request you are permitted to see matches these filters.\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean partial = appendRows(text, matching, request -> profileChangeRow(actor, request, scope),
                            request -> row(requester(actor, request, scope),
                                    request.status() == null ? "UNKNOWN" : request.status().name(), null, null,
                                    "requested", request.requestedAt(), "processed", request.processedAt()), typed, arguments);
                    return result(text, pages(actor, MyHrConversationIntents.Page.PROFILE_CHANGE_REQUESTS), matching.size(),
                            partial, false, typed);
                });
    }

    /**
     * Who asked: "you"; a person the user can see now, by name (the agent shows the model a handle); anyone else on the
     * review page (a former report whose request is still assigned to this reviewer) only as a value Waypoint fills in.
     */
    private static String requester(VerifiedMyHrActor actor, ProfileChangeRequestResponse request, Set<String> scope) {
        if (actor.userId().equals(request.requesterUserId())) return "you";
        if (scope.contains(request.requesterUserId())) return request.employeeName();
        String masked = WaviDataMinimizer.privateValue(request.employeeName());
        return masked == null ? "someone" : masked;
    }

    private static String profileChangeRow(VerifiedMyHrActor actor, ProfileChangeRequestResponse request, Set<String> scope) {
        boolean own = actor.userId().equals(request.requesterUserId());
        boolean awaiting = profileChangeWaiter(actor, request) == Waiter.ME;
        String managerId = request.reportingManager() == null ? null : request.reportingManager().userId();
        String managerName = request.reportingManager() == null ? null : request.reportingManager().name();
        return "- " + requester(actor, request, scope)
                + field("field", request.fieldName() == null ? null : request.fieldName().name())
                + " | " + (request.status() == null ? "UNKNOWN" : request.status().name())
                + field("requested", day(request.requestedAt()))
                // The old and new values (an address, a phone number, a name) are never part of chat: see the page.
                + " | values: shown on the Profile Change Requests page"
                + field("reason", request.requestReason())
                + (request.processedAt() == null ? "" : " | processed " + day(request.processedAt()) + " by "
                        + reviewer(actor, request.processedByUserId(), managerId, managerName))
                + field("comment", request.processingComment())
                + (awaiting ? " | awaiting your review"
                        : request.status() == ProfileChangeStatus.PENDING
                        ? " | waiting on: " + reviewer(actor, request.assignedToUserId(), managerId, managerName) : "");
    }

    // --- Document requests -------------------------------------------------------------------------------------------

    private static WaviTool documentRequests(Sources sources) {
        return tool(GET_DOCUMENT_REQUESTS, "Document requests the user can see (their own; HR: also their direct reports'; "
                        + "Company Admin: the organization's). Each request: who it is for and who asked, document type and "
                        + "title, documents asked for, category, priority, direction, status, due date and whether it is "
                        + "overdue, requested, fulfilled and rejected dates, who rejected it and why; for a Company Admin "
                        + "also each offer letter's approval: status, who submitted and who reviewed it, and whether it "
                        + "awaits the user's approval. Each open request also states its next step and who it is "
                        + "waiting on (the user, another person, any Company Admin, or no one): a submitted or open "
                        + "request is not necessarily the user's to act on. Optional filters: person (a handle), status "
                        + "(OPEN = every request not yet fulfilled, rejected or cancelled, in any step), "
                        + WAITING_ON_TEXT + ", requested (date range), page. Filter, count and compare yourself.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(DocumentRequestStatus.values()),
                                "ANY by default; OPEN for every request still in progress"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.dateRange("requested", false, PAST_DAYS, 0, "Requested from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    String status = choice(arguments, "status");
                    String waitingOn = choice(arguments, WAITING_ON);
                    WaviToolArguments.DateRange requested = arguments.dateRange("requested");
                    Set<String> scope = scope(sources, actor);
                    // The page's own list, authorized by its service; people outside the user's visible set are named
                    // only as values Waypoint fills in (see who()).
                    List<DocumentRequestResponse> matching = nonNull(sources.documentRequests(actor)).stream()
                            .filter(request -> context.person() == null
                                    || matches(context, request.requestedForUserId(), request.requestedForName())
                                    || matches(context, request.requestedByUserId(), request.requestedByName()))
                            .filter(request -> status == null || (OPEN.equals(status)
                                    ? DocumentRequestWorkflow.isOpen(documentStep(request))
                                    : request.status() != null && status.equals(request.status().name())))
                            .filter(request -> waitingOn(waitingOn, documentWaiter(actor, request)))
                            .filter(request -> requested == null || within(day(request.requestedAt()), requested))
                            .sorted(Comparator.comparing(DocumentRequestResponse::requestedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    Map<String, String> visible = visible(sources, actor);
                    // The Offer Letter Approvals page's own list (Company Admin), joined to its document requests.
                    OfferLetterApprovalListResponse approvalList = actor.role() == UserRole.COMPANY_ADMIN
                            ? quietlyOne(() -> sources.offerLetterApprovals(actor)) : null;
                    Map<String, OfferLetterApprovalResponse> approvals = new HashMap<>();
                    if (approvalList != null) {
                        for (OfferLetterApprovalResponse item : nonNull(approvalList.items())) {
                            if (item.requestId() != null) approvals.put(item.requestId(), item);
                        }
                    }
                    long overdue = matching.stream().filter(DocumentRequestResponse::overdue).count();
                    StringBuilder text = new StringBuilder("Document requests you can see that match: ").append(matching.size())
                            .append(counts(matching, request -> request.status() == null ? null : request.status().name(), "by status"))
                            .append(counts(matching, request -> request.documentType() == null ? null : request.documentType().name(), "by type"))
                            .append(matching.isEmpty() ? "" : "; overdue " + overdue)
                            .append(".\n")
                            .append(breakdown(matching, request -> documentWaiter(actor, request),
                                    request -> employeeSide(request) ? request.requestedForUserId() : request.requestedByUserId(),
                                    request -> employeeSide(request)
                                            ? who(actor, visible, request.requestedForUserId(), request.requestedForName())
                                            : who(actor, visible, request.requestedByUserId(), request.requestedByName()),
                                    request -> request.status() == null ? null : request.status().name(),
                                    "Requests per person who asked for a document or was asked to provide one, by status"));
                    if (approvalList != null && !approvals.isEmpty()) {
                        text.append("Offer letter approvals in the organization: ").append(approvalList.pending())
                                .append(" pending, ").append(approvalList.approved()).append(" approved or sent, ")
                                .append(approvalList.rejected()).append(" rejected.\n");
                    }
                    if (matching.isEmpty()) text.append("No document request you are permitted to see matches these filters.\n");
                    List<WaviToolResult.Row> typedRequests = new ArrayList<>();
                    boolean partial = appendRows(text, matching, request -> "- for " + who(actor, visible, request.requestedForUserId(), request.requestedForName())
                            + " | asked by " + who(actor, visible, request.requestedByUserId(), request.requestedByName())
                            + field("type", request.documentType() == null ? null : request.documentType().name())
                            + field("title", request.requestTitle())
                            + field("documents", request.requestedDocuments() == null || request.requestedDocuments().isEmpty()
                                    ? null : String.join(", ", request.requestedDocuments()))
                            + field("category", request.category()) + field("priority", request.priority())
                            + field("direction", request.requestDirection())
                            + " | " + (request.status() == null ? "UNKNOWN" : request.status().name())
                            + field("due", request.requiredBy()) + (request.overdue() ? " (overdue)" : "")
                            + field("requested", day(request.requestedAt())) + field("fulfilled", day(request.fulfilledAt()))
                            + (request.rejectedAt() == null ? "" : " | rejected " + day(request.rejectedAt())
                                    + (request.rejectedByUserId() == null ? ""
                                    : " by " + who(actor, visible, request.rejectedByUserId(), null)))
                            + field("rejection reason", request.rejectionReason())
                            + approval(actor, visible, approvals.get(request.id()))
                            + documentNextStep(actor, visible, request),
                            request -> row(who(actor, visible, request.requestedForUserId(), request.requestedForName()),
                                    request.status() == null ? "UNKNOWN" : request.status().name(), null, null,
                                    "due", request.requiredBy(), "requested", request.requestedAt(),
                                    "fulfilled", request.fulfilledAt(), "rejected", request.rejectedAt()), typedRequests, arguments);
                    List<String> pages = new ArrayList<>(pages(actor, MyHrConversationIntents.Page.DOCUMENT_REQUESTS));
                    if (!approvals.isEmpty()) pages.addAll(pages(actor, MyHrConversationIntents.Page.DOCUMENT_APPROVALS));
                    boolean approvalsUnread = actor.role() == UserRole.COMPANY_ADMIN && approvalList == null;
                    if (approvalsUnread) text.append("Offer letter approvals could not be read right now.\n");
                    return result(text, pages, matching.size(), partial, approvalsUnread, typedRequests);
                });
    }

    /** One offer letter's approval, from the Offer Letter Approvals page (never its pay or form contents). */
    private static String approval(VerifiedMyHrActor actor, Map<String, String> visible, OfferLetterApprovalResponse item) {
        if (item == null || item.approvalStatus() == null || "NONE".equals(item.approvalStatus())) return "";
        return " | approval " + item.approvalStatus()
                + (item.submittedAt() == null ? "" : " | submitted for approval " + day(item.submittedAt()) + " by "
                        + who(actor, visible, item.submittedByUserId(), item.submittedByName()))
                + (item.reviewedAt() == null ? "" : " | approval reviewed " + day(item.reviewedAt()) + " by "
                        + who(actor, visible, null, item.reviewedByName()))
                + (item.canApprove() ? " | awaiting your approval" : "");
    }

    // --- Payroll ------------------------------------------------------------------------------------------------------

    private static WaviTool payroll(Sources sources) {
        return tool(GET_PAYROLL, "The organization's payroll schedule; for HR and Company Admin also a payroll period's "
                        + "readiness (cutoff, who is not ready and why) - the current period, or the month given. Pay "
                        + "amounts are never available in chat. Optional: month (yyyy-MM).",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.month("month", false, 24, 3, "Payroll month yyyy-MM; the current period by default"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    StringBuilder text = new StringBuilder();
                    String schedule = quietlyOne(() -> sources.payrollSchedule(actor));
                    if (schedule != null) text.append(schedule.strip());
                    var first = reviewer(actor) ? sources.payrollReadinessPage(actor, arguments.month("month"), 0, PAYROLL_PAGE) : null;
                    if (first != null) return payrollReadiness(sources, actor, arguments, text, first);
                    if (reviewer(actor)) {
                        String readiness = sources.payrollReadiness(actor, arguments.month("month"));
                        if (readiness != null && !readiness.isBlank()) text.append("\n\nPayroll readiness:\n").append(readiness.strip());
                    }
                    String result = text.toString().strip();
                    return WaviToolResult.answer(result.isEmpty() ? "No payroll schedule is recorded in Waypoint." : result,
                            pages(actor, MyHrConversationIntents.Page.PAYROLL_READINESS));
                });
    }

    /** Readiness rows read per request, and the most requests one answer makes (backend-coordinated, bounded). */
    static final int PAYROLL_PAGE = 100;
    static final int PAYROLL_MAX_READS = 5;

    /**
     * The Payroll Readiness page's data as it computes it: the period, cutoff and the service's own summary over everyone
     * in scope (never recounted here), then every person's state, the required period and how much of it is covered,
     * submitted and approved, with their hours, each also as a typed row.
     */
    private static WaviToolResult payrollReadiness(Sources sources, VerifiedMyHrActor actor,
                                                   WaviToolArguments.Validated arguments, StringBuilder text,
                                                   com.waypoint.dto.myhr.PayrollReadinessResponse first) {
        var period = first.period();
        if (text.length() > 0) text.append("\n\n");
        text.append("Payroll readiness");
        if (period != null) {
            text.append(field("payroll month", period.payrollMonthLabel()))
                    .append(field("required period", period.requiredPeriodStart() + " to " + period.requiredPeriodEnd()))
                    .append(field("cutoff", period.payrollCutoffDate()))
                    .append(field("days until cutoff", period.daysUntilCutoff()));
        }
        text.append(".\n");
        var summary = first.summary();
        if (summary != null) {
            text.append("Summary over everyone in scope (the page's own counts): employees ").append(summary.totalEmployees())
                    .append(", READY ").append(summary.readyForPayroll())
                    .append(", PARTIALLY_APPROVED ").append(summary.partiallyApproved())
                    .append(", AWAITING_APPROVAL ").append(summary.awaitingApproval())
                    .append(", MISSING_TIMESHEET ").append(summary.missingTimesheet())
                    .append(", INCOMPLETE_TIMESHEET ").append(summary.incompleteTimesheet())
                    .append(", CORRECTION_REQUIRED ").append(summary.correctionRequired())
                    .append(", action required ").append(summary.actionRequired())
                    .append(", month fully submitted ").append(summary.monthSubmitted())
                    .append(", approved hours ").append(plain(summary.totalApprovedHours()))
                    .append(", worked hours ").append(plain(summary.totalWorkedHours()))
                    .append(", overtime hours ").append(plain(summary.totalOvertimeHours())).append(".\n");
        }
        List<com.waypoint.dto.myhr.PayrollReadinessRowResponse> rows = new ArrayList<>(nonNull(first.content()));
        for (int read = 1; read < first.totalPages() && read < PAYROLL_MAX_READS; read++) {
            var next = sources.payrollReadinessPage(actor, arguments.month("month"), read, PAYROLL_PAGE);
            if (next == null) throw new IllegalStateException("Payroll readiness source unavailable");
            rows.addAll(nonNull(next.content()));
        }
        boolean notAllRead = rows.size() < first.totalElements();
        if (notAllRead) {
            text.append("Only the first ").append(rows.size()).append(" of ").append(first.totalElements())
                    .append(" people could be listed; the summary above covers everyone.\n");
        }
        if (!rows.isEmpty()) text.append("People (state | required period | days required, covered, missing, approved, submitted | hours):\n");
        List<WaviToolResult.Row> typed = new ArrayList<>();
        boolean partial = appendRows(text, rows, row -> "- " + row.employeeName()
                        + " | " + (row.readinessState() == null ? "UNKNOWN" : row.readinessState().name())
                        + field("required", row.requiredPeriodStart() + " to " + row.requiredPeriodEnd())
                        + " | days required " + row.requiredDays() + ", covered " + row.coveredDays()
                        + ", missing " + row.missingDays() + ", approved " + row.approvedCoveredDays()
                        + ", submitted " + row.submittedCoveredDays()
                        + field("coverage percent", plain(BigDecimal.valueOf(row.coveragePercentage())))
                        + field("timesheet statuses", row.existingTimesheetStatuses() == null || row.existingTimesheetStatuses().isEmpty()
                                ? null : row.existingTimesheetStatuses().stream().map(Enum::name).toList())
                        + field("approved hours", plain(row.approvedHours())) + field("worked hours", plain(row.workedHours()))
                        + field("overtime hours", plain(row.overtimeHours())) + field("leave hours", plain(row.leaveHours()))
                        + field("responsibility", row.responsibility()) + field("reason", row.reason()),
                row -> row(row.employeeName(), row.readinessState() == null ? null : row.readinessState().name(),
                        row.requiredPeriodStart(), row.requiredPeriodEnd(),
                        "required days", row.requiredDays(), "covered days", row.coveredDays(),
                        "missing days", row.missingDays(), "approved days", row.approvedCoveredDays(),
                        "submitted days", row.submittedCoveredDays(),
                        "coverage percent", BigDecimal.valueOf(row.coveragePercentage()),
                        "approved hours", row.approvedHours(), "worked hours", row.workedHours(),
                        "overtime hours", row.overtimeHours(), "leave hours", row.leaveHours()),
                typed, arguments);
        int matching = (int) Math.min(Integer.MAX_VALUE, first.totalElements());
        return result(text, pages(actor, MyHrConversationIntents.Page.PAYROLL_READINESS), matching,
                partial || notAllRead, false, typed);
    }

    // --- Audit History (Company Admin) -----------------------------------------------------------------------------------

    private static WaviTool auditHistory(Sources sources) {
        return tool(GET_AUDIT_HISTORY, "Company Admin: the organization's Audit History, newest first - what was done, "
                        + "when, by whom and to whom or what (accounts created, activated or deactivated, role and "
                        + "reporting changes, timesheet, profile, document and policy actions, sign-ins and more). With a "
                        + "person: only events by or about them, plus when their account record was created. Changed "
                        + "values and descriptions are not available in chat (they are on the Audit History page). "
                        + "Optional filters: person (a handle), category, period (yyyy-MM-dd/yyyy-MM-dd), page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("category", false, withAny(AuditEventCategory.values()), "ANY by default"),
                        WaviToolArguments.Spec.dateRange("period", false, PAST_DAYS, 0,
                                "Performed from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        pageSpec()),
                Set.of(UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    List<String> pages = pages(actor, MyHrConversationIntents.Page.AUDIT_LOG);
                    String category = choice(arguments, "category");
                    WaviToolArguments.DateRange period = arguments.dateRange("period");
                    Map<String, String> visible = visible(sources, actor);
                    WaviPersonHandles.Person person = context == null ? null : context.person();
                    String personId = person == null ? null : person.userId();
                    if (person != null && (personId == null || !visible.containsKey(personId))) {
                        return new WaviToolResult(WaviToolResult.Kind.ANSWER,
                                "No Audit History events can be matched to that person.", pages, NONE, null);
                    }
                    // The Audit History page's own reads: everything, or the events about the person and those by them.
                    List<AuditHistoryResponse> reads = new ArrayList<>();
                    if (personId == null) {
                        reads.add(sources.auditHistory(actor, auditQuery(category, period).build()));
                    } else {
                        reads.add(sources.auditHistory(actor, auditQuery(category, period).entityId(personId).build()));
                        reads.add(sources.auditHistory(actor, auditQuery(category, period).actorUserId(personId).build()));
                    }
                    if (reads.stream().anyMatch(Objects::isNull)) {
                        return WaviToolResult.notAvailable("SOURCE_UNAVAILABLE", "The Audit History can't be read right now.", pages);
                    }
                    Map<String, AuditLogEntryResponse> byId = new LinkedHashMap<>();
                    boolean more = false;
                    for (AuditHistoryResponse read : reads) {
                        List<AuditLogEntryResponse> items = nonNull(read.items());
                        for (AuditLogEntryResponse event : items) byId.putIfAbsent(key(event.id(), byId.size()), event);
                        more |= read.totalElements() > items.size();
                    }
                    List<AuditLogEntryResponse> events = byId.values().stream()
                            .sorted(Comparator.comparing(AuditLogEntryResponse::performedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    long total = personId == null ? reads.getFirst().totalElements() : events.size();
                    StringBuilder text = new StringBuilder("Audit History events that match: ").append(total);
                    if (more) {
                        text.append(personId == null ? "" : " or more").append("; the newest ").append(events.size())
                                .append(" are listed and the rest are on the Audit History page");
                    }
                    text.append(counts(events, event -> event.category() == null ? null : event.category().name(),
                            more ? "listed by category" : "by category")).append(".\n");
                    if (personId != null) {
                        // Optional: a failure here never hides the audit events already read.
                        LocalDateTime created;
                        try {
                            created = sources.accountCreatedAt(actor, personId);
                        } catch (RuntimeException unreadable) {
                            log.warn("MYHR_WAVI_RECORD_OPTIONAL read=accountCreatedAt failed={} at={} request={}",
                                    unreadable.getClass().getSimpleName(), WaviAgentLoop.origin(unreadable),
                                    MyHrChatService.requestId());
                            created = null;
                            text.append("The account record's creation date could not be read.\n");
                        }
                        if (created != null) {
                            text.append(who(actor, visible, personId, null)).append(": account record created ")
                                    .append(day(created))
                                    .append(" (when the record was made; not an activation, joining or start date).\n");
                        }
                    }
                    if (events.isEmpty()) text.append("No Audit History event matches these filters.\n");
                    List<WaviToolResult.Row> typedEvents = new ArrayList<>();
                    boolean partial = appendRows(text, events, event -> "- " + (event.performedAt() == null ? "date not recorded" : day(event.performedAt()))
                            + " | " + (event.actionLabel() != null ? event.actionLabel()
                                    : event.actionType() == null ? "action" : event.actionType().name())
                            + field("category", event.category() == null ? null : event.category().name())
                            + " | by " + (event.actorUserId() == null && event.actorName() == null ? "Waypoint"
                                    : who(actor, visible, event.actorUserId(), event.actorName()))
                            + field("role", event.actorRole())
                            + about(actor, visible, event)
                            + accountStatusChange(event)
                            + field("outcome", event.outcome()),
                            event -> row(null, null, null, null, "performed", event.performedAt()), typedEvents, arguments);
                    return result(text, pages, events.size(), partial || more, false, typedEvents);
                });
    }

    private static AuditQueryService.AuditHistoryQuery.AuditHistoryQueryBuilder auditQuery(String category,
                                                                                         WaviToolArguments.DateRange period) {
        return AuditQueryService.AuditHistoryQuery.builder().page(0).size(AUDIT_PAGE)
                .category(category == null ? null : AuditEventCategory.valueOf(category))
                .from(period == null ? null : period.from())
                .to(period == null ? null : period.to());
    }

    /** What an event was about: a person the user can see, by name; anything else as its kind and a filled-in title. */
    private static String about(VerifiedMyHrActor actor, Map<String, String> visible, AuditLogEntryResponse event) {
        if (event.entityId() != null && (event.entityId().equals(actor.userId()) || visible.get(event.entityId()) != null)) {
            return " | about " + who(actor, visible, event.entityId(), null);
        }
        String kind = event.entityType() == null ? null
                : event.entityType().strip().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        String title = WaviDataMinimizer.privateValue(event.entityDisplayName());
        if ((kind == null || kind.isEmpty()) && title == null) return "";
        return " | about " + String.join(" ", java.util.stream.Stream.of(kind, title)
                .filter(part -> part != null && !part.isEmpty()).toList());
    }

    /** An account status change, as statuses (never any other changed value). */
    private static String accountStatusChange(AuditLogEntryResponse event) {
        if (event.actionType() != AuditActionType.ACCOUNT_STATUS_CHANGED) return "";
        String from = accountStatusIn(event.previousValue());
        String to = accountStatusIn(event.updatedValue());
        if (from == null && to == null) return "";
        return " | account status " + (from == null ? "" : from + " to ") + (to == null ? "changed" : to);
    }

    private static String accountStatusIn(Object value) {
        if (value instanceof Map<?, ?> map && map.get("accountStatus") != null) {
            String status = String.valueOf(map.get("accountStatus")).strip();
            return status.matches("[A-Z_]{1,40}") ? status : null;
        }
        return null;
    }

    // --- Shared ----------------------------------------------------------------------------------------------------------

    private static WaviTool tool(String name, String description, WaviToolArguments.Schema schema, WaviTools.Executor executor) {
        return tool(name, description, schema, WaviTools.ALL_ROLES, executor);
    }

    private static WaviTool tool(String name, String description, WaviToolArguments.Schema schema, Set<UserRole> roles,
                                 WaviTools.Executor executor) {
        return new WaviAgentTools.AgentTool(new WaviTools.Definition(name, description, schema, roles,
                WaviTool.DataClass.ORG_AGGREGATE, false, null, executor, null));
    }

    /**
     * The people the user can see now, by user ID: themselves, their reporting manager, and for HR and Company Admin
     * the people the Employees page shows them. Used only to decide how a record names someone (see {@link #who}).
     */
    private static Map<String, String> visible(Sources sources, VerifiedMyHrActor actor) {
        Map<String, String> names = new LinkedHashMap<>();
        MyHrOwnProfileResponse self = quietlyOne(() -> sources.ownProfile(actor));
        names.put(actor.userId(), self == null ? null : quietlyOne(() -> sources.ownName(actor, self)));
        if (self != null && self.reportingManager() != null && self.reportingManager().userId() != null) {
            names.putIfAbsent(self.reportingManager().userId(), self.reportingManager().name());
        }
        if (reviewer(actor)) {
            for (EmployeeSummaryResponse person : quietly(() -> sources.people(actor))) {
                if (person.userId() != null) names.putIfAbsent(person.userId(), person.name());
            }
        }
        return names;
    }

    /**
     * How a record names someone: "you"; a person the user can see now, by name (the agent shows the model a handle);
     * anyone else - a former member, a candidate, another administrator - only as a value Waypoint fills in after the
     * answer is written, so the model never sees that name.
     */
    private static String who(VerifiedMyHrActor actor, Map<String, String> visible, String userId, String name) {
        if (userId != null && userId.equals(actor.userId())) return "you";
        if (userId != null && visible.get(userId) != null) return visible.get(userId);
        if (name == null || name.isBlank()) return "someone";
        if (userId == null) {
            String own = visible.get(actor.userId());
            if (own != null && own.strip().equalsIgnoreCase(name.strip())) return "you";
            for (String seen : visible.values()) {
                if (seen != null && seen.strip().equalsIgnoreCase(name.strip())) return seen;
            }
        }
        return WaviDataMinimizer.privateValue(name);
    }

    /** The user's own address as one line, or null. */
    private static String address(MyHrOwnProfileResponse self) {
        String line = java.util.stream.Stream.of(self.streetAddress(), self.city(), self.state(), self.zipCode())
                .filter(part -> part != null && !part.isBlank()).map(String::strip)
                .collect(java.util.stream.Collectors.joining(", "));
        return line.isEmpty() ? null : line;
    }

    private static boolean reviewer(VerifiedMyHrActor actor) {
        return actor.role() == UserRole.HR || actor.role() == UserRole.COMPANY_ADMIN;
    }

    /**
     * Whose records may appear: the user, and for HR and Company Admin the people the Employees page shows them NOW
     * (HR: current direct reports; Admin: the organization). A former report's old record that still names HR as its
     * reviewer is left out, exactly as the review queues leave it out.
     */
    private static Set<String> scope(Sources sources, VerifiedMyHrActor actor) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add(actor.userId());
        if (reviewer(actor)) {
            for (EmployeeSummaryResponse person : nonNull(sources.people(actor))) {
                if (person.userId() != null) ids.add(person.userId());
            }
        }
        return ids;
    }

    /** The record is the person the agent resolved (by user ID, else by name); with no person, every record matches. */
    private static boolean matches(WaviTool.Context context, String userId, String name) {
        WaviPersonHandles.Person person = context == null ? null : context.person();
        if (person == null) return true;
        if (person.userId() != null && !person.userId().isBlank()) return person.userId().equals(userId);
        return person.name() != null && name != null && person.name().strip().equalsIgnoreCase(name.strip());
    }

    private static String reviewer(VerifiedMyHrActor actor, String reviewerId, String managerId, String managerName) {
        if (reviewerId != null && reviewerId.equals(actor.userId())) return "you";
        if (reviewerId != null && reviewerId.equals(managerId) && managerName != null) return managerName;
        return "another reviewer";
    }

    /** The optional page of a long list (1 = the first rows). */
    private static WaviToolArguments.Spec pageSpec() {
        return WaviToolArguments.Spec.integer("page", false, 1, MAX_PAGES,
                "Which page of a long list, 1 by default; a result says when there are more pages");
    }

    /**
     * Appends one page of rows. Pages are cut by size, so a page always fits a tool result whole (the tool layer never
     * has to shorten it): a list is never silently cut. When there is more than one page the result says which rows it
     * holds, that the counts and totals above cover all of them, and how to get the next page. Returns whether the
     * result holds only part of the rows or any displayed record was shortened.
     */
    private static <T> boolean appendRows(StringBuilder text, List<T> rows, Function<T, String> render,
                                          WaviToolArguments.Validated arguments) {
        return appendRows(text, rows, render, null, null, arguments);
    }

    /**
     * As above, and every row shown on the page is also added to {@code shown} as its typed fields. A row shortened to
     * fit is not: its text no longer holds every field, so only what the text shows may be relied on.
     */
    private static <T> boolean appendRows(StringBuilder text, List<T> rows, Function<T, String> render,
                                          Function<T, WaviToolResult.Row> structure, List<WaviToolResult.Row> shown,
                                          WaviToolArguments.Validated arguments) {
        if (rows.isEmpty()) return false;
        int budget = Math.max(MIN_PAGE_CHARS, PAGE_CHARS - text.length());
        List<int[]> pages = new ArrayList<>();
        List<String> rendered = new ArrayList<>(rows.size());
        int start = 0;
        int used = 0;
        for (int index = 0; index < rows.size(); index++) {
            String row = render.apply(rows.get(index));
            rendered.add(row);
            if (index > start && used + row.length() + 1 > budget) {
                pages.add(new int[]{start, index});
                start = index;
                used = 0;
            }
            used += row.length() + 1;
        }
        pages.add(new int[]{start, rows.size()});
        Integer asked = arguments == null ? null : arguments.integer("page");
        int page = asked == null ? 1 : asked;
        if (page > pages.size()) {
            text.append("The requested page is outside the available range; no rows are shown. There ")
                    .append(pages.size() == 1 ? "is 1 page." : "are " + pages.size() + " pages.")
                    .append('\n');
            return true;
        }
        int[] range = pages.get(page - 1);
        boolean shortened = false;
        for (int index = range[0]; index < range[1]; index++) {
            String row = rendered.get(index);
            // One record longer than a whole page (a very long comment) is shortened, and says so.
            if (row.length() > budget) {
                row = row.substring(0, Math.max(0, budget - 40)) + " [this record is shortened]";
                shortened = true;
            } else if (structure != null && shown != null) {
                shown.add(structure.apply(rows.get(index)));
            }
            text.append(row).append('\n');
        }
        if (pages.size() == 1) return shortened;
        text.append("(Rows ").append(range[0] + 1).append(" to ").append(range[1]).append(" of ").append(rows.size())
                .append(", page ").append(page).append(" of ").append(pages.size())
                .append(". The counts and totals above cover all ").append(rows.size()).append(" records; the rows listed ")
                .append("here do not. ")
                .append(page < pages.size() ? "For the next rows, call this tool again with page " + (page + 1)
                        + ", or narrow by person, period or status.)" : "This is the last page.)")
                .append('\n');
        return true;
    }

    /** How complete a result is, as its reason code: the agent tells the model and checks answers against it. */
    static final String FOUND = "ANSWERED";
    static final String NONE = "ANSWERED_NONE";
    static final String PARTIAL = "ANSWERED_PARTIAL";
    static final String INCOMPLETE = "ANSWERED_INCOMPLETE";

    private static WaviToolResult result(StringBuilder text, List<String> pages, int matching, boolean partial,
                                         boolean sourceMissing) {
        return result(text, pages, matching, partial, sourceMissing, List.of());
    }

    private static WaviToolResult result(StringBuilder text, List<String> pages, int matching, boolean partial,
                                         boolean sourceMissing, List<WaviToolResult.Row> rows) {
        String code = sourceMissing ? INCOMPLETE : partial ? PARTIAL : matching == 0 ? NONE : FOUND;
        log.info("MYHR_WAVI_RECORD_RESULT request={} result={} matching={} empty={} partial={}",
                MyHrChatService.requestId(), code, matching, !sourceMissing && matching == 0, partial);
        var completeness = sourceMissing ? WaviToolResult.Completeness.INCOMPLETE
                : partial ? WaviToolResult.Completeness.PARTIAL
                : matching == 0 ? WaviToolResult.Completeness.EMPTY : WaviToolResult.Completeness.COMPLETE;
        return new WaviToolResult(WaviToolResult.Kind.ANSWER, text.toString().strip(), pages, code, null,
                List.of(), new WaviToolResult.Evidence(completeness, matching, rows));
    }

    /**
     * Whether a document request was sent TO an employee to provide something (their side is the recipient); otherwise
     * someone asked for a document (their side is the requester).
     */
    private static boolean employeeSide(DocumentRequestResponse request) {
        return "TO_EMPLOYEE".equals(request.requestDirection());
    }

    /** People listed one per line in a breakdown; beyond this the result says how many more there are. */
    static final int MAX_BREAKDOWN_PEOPLE = 60;

    /**
     * Breakdowns over EVERY matching record, stated above the rows and so on every page: who the open ones wait on, and,
     * when several people's records match, each person's records by status. Counts, shares and comparisons between people
     * are read from these figures - never counted from the rows of one page, which may be only part of the list. One
     * person per line and one status per field, so each figure stays attached to its own person and status.
     *
     * @param id      groups records by person (a user id); null leaves the record out of the per-person lines
     * @param display how that person is written (a name the tool layer turns into a handle, "you", or a value reference)
     */
    static <T> String breakdown(Collection<T> rows, Function<T, Waiter> waiter, Function<T, String> id,
                                Function<T, String> display, Function<T, String> status, String personLabel) {
        StringBuilder text = new StringBuilder();
        if (waiter != null && !rows.isEmpty()) {
            Map<Waiter, Integer> waits = new java.util.EnumMap<>(Waiter.class);
            for (T row : rows) waits.merge(waiter.apply(row), 1, Integer::sum);
            text.append("Who they are waiting on (all matching records): you ").append(waits.getOrDefault(Waiter.ME, 0))
                    .append(" | someone else ").append(waits.getOrDefault(Waiter.OTHER, 0))
                    .append(" | nobody (closed or no next step) ").append(waits.getOrDefault(Waiter.NONE, 0)).append(".\n");
        }
        Map<String, List<T>> byPerson = new LinkedHashMap<>();
        Map<String, String> shown = new LinkedHashMap<>();
        for (T row : rows) {
            String key = id.apply(row);
            if (key == null) continue;
            byPerson.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            shown.putIfAbsent(key, display.apply(row));
        }
        // Two people written the same way cannot be told apart in a breakdown: none is given rather than a merged one.
        boolean distinct = shown.values().stream().filter(Objects::nonNull).map(value -> value.strip().toLowerCase(java.util.Locale.ROOT))
                .distinct().count() == shown.size();
        if (byPerson.size() > 1 && distinct) {
            text.append(personLabel).append(" (all matching records, not only this page):\n");
            List<Map.Entry<String, List<T>>> people = new ArrayList<>(byPerson.entrySet());
            people.sort(Comparator.comparing((Map.Entry<String, List<T>> entry) -> -entry.getValue().size())
                    .thenComparing(entry -> shown.get(entry.getKey()), Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
            for (Map.Entry<String, List<T>> person : people.subList(0, Math.min(people.size(), MAX_BREAKDOWN_PEOPLE))) {
                Map<String, Integer> statuses = new LinkedHashMap<>();
                for (T row : person.getValue()) statuses.merge(recorded(status.apply(row)), 1, Integer::sum);
                text.append(shown.get(person.getKey())).append(": ").append(person.getValue().size()).append(" in total");
                statuses.forEach((value, count) -> text.append(" | ").append(value).append(' ').append(count));
                text.append('\n');
            }
            if (people.size() > MAX_BREAKDOWN_PEOPLE) {
                text.append("(").append(people.size() - MAX_BREAKDOWN_PEOPLE)
                        .append(" more people are not listed here; narrow by person to see theirs.)\n");
            }
        }
        return text.toString();
    }

    private static <T> String counts(Collection<T> rows, Function<T, String> by, String label) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (T row : rows) {
            String value = by.apply(row);
            if (value != null && !value.isBlank()) counts.merge(value, 1, Integer::sum);
        }
        if (counts.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        counts.forEach((value, count) -> parts.add(value + " " + count));
        return "; " + label + ": " + String.join(", ", parts);
    }

    /** Typed row helpers: only non-null figures and dates are kept. */
    private static WaviToolResult.Row row(String subject, String status, LocalDate from, LocalDate to,
                                          Object... labelledValues) {
        Map<String, BigDecimal> figures = new LinkedHashMap<>();
        Map<String, LocalDate> dates = new LinkedHashMap<>();
        for (int index = 0; index + 1 < labelledValues.length; index += 2) {
            String label = String.valueOf(labelledValues[index]);
            Object value = labelledValues[index + 1];
            if (value instanceof BigDecimal number) figures.put(label, number);
            else if (value instanceof Number number) figures.put(label, new BigDecimal(number.toString()));
            else if (value instanceof LocalDate date) dates.put(label, date);
            else if (value instanceof LocalDateTime time) dates.put(label, time.toLocalDate());
        }
        return new WaviToolResult.Row(subject, status, from, to, figures, dates);
    }

    private static String field(String label, Object value) {
        if (value == null) return "";
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? "" : " | " + label + " " + text.replace('\n', ' ');
    }

    private static String privateField(String label, Object value) {
        String marked = WaviDataMinimizer.privateValue(value);
        return marked == null ? "" : " | " + label + " " + marked;
    }

    private static String choice(WaviToolArguments.Validated arguments, String name) {
        String value = arguments.text(name);
        return value == null || ANY.equals(value) ? null : value;
    }

    private static <E extends Enum<E>> List<String> withAny(E[] values) {
        Set<String> names = new LinkedHashSet<>();
        names.add(ANY);
        for (E value : values) names.add(value.name());
        return List.copyOf(names);
    }

    /** Every record still in progress, whatever its step (see each tool's description for what counts as open). */
    static final String OPEN = "OPEN";

    private static <E extends Enum<E>> List<String> withAnyAndOpen(E[] values) {
        List<String> names = new ArrayList<>(withAny(values));
        names.add(1, OPEN);
        return List.copyOf(names);
    }

    /** A timesheet still in progress: submitted and awaiting review, a draft, or a rejection not yet resubmitted. */
    private static boolean openTimesheet(TimesheetResponse sheet, List<TimesheetResponse> all) {
        if (sheet.status() == TimesheetStatus.SUBMITTED) return true;
        List<TimesheetResponse> same = all.stream()
                .filter(other -> java.util.Objects.equals(other.employeeUserId(), sheet.employeeUserId())).toList();
        return MyHrChatService.timesheetNeedsEmployee(sheet, same);
    }

    /** The optional filter on who a record's next step belongs to, the same for every record tool that has one. */
    static final String WAITING_ON = "waitingOn";
    private static final String WAITING_ON_TEXT = "waitingOn (ME = open records whose next step is the user's to take; "
            + "OTHERS = open records waiting on someone else; decided by Waypoint's workflow rules)";

    private static WaviToolArguments.Spec waitingOnSpec() {
        return WaviToolArguments.Spec.enumOf(WAITING_ON, false, List.of(ANY, "ME", "OTHERS"),
                "ANY by default; ME for open records the user must act on; OTHERS for open records waiting on someone else");
    }

    /** Who an open record waits on, from the user's point of view: them, someone else, or nobody (closed). */
    enum Waiter { ME, OTHER, NONE }

    private static boolean waitingOn(String filter, Waiter waiter) {
        if (filter == null) return true;
        return "ME".equals(filter) ? waiter == Waiter.ME : "OTHERS".equals(filter) && waiter == Waiter.OTHER;
    }

    /**
     * A timesheet in progress waits on its owner while it is a draft or a rejection not yet resubmitted, and on its
     * reviewer (the reporting manager or a Company Admin, as on the review page) once submitted.
     */
    static Waiter timesheetWaiter(VerifiedMyHrActor actor, TimesheetResponse sheet, List<TimesheetResponse> all) {
        if (!openTimesheet(sheet, all)) return Waiter.NONE;
        boolean own = actor.userId().equals(sheet.employeeUserId());
        if (sheet.status() != TimesheetStatus.SUBMITTED) return own ? Waiter.ME : Waiter.OTHER;
        boolean reviews = !own && (actor.role() == UserRole.COMPANY_ADMIN || actor.userId().equals(sheet.reportingManagerUserId()));
        return reviews ? Waiter.ME : Waiter.OTHER;
    }

    /** A pending profile change waits on the reviewer it is assigned to (any Company Admin may also decide it). */
    static Waiter profileChangeWaiter(VerifiedMyHrActor actor, ProfileChangeRequestResponse request) {
        if (request.status() != ProfileChangeStatus.PENDING) return Waiter.NONE;
        boolean own = actor.userId().equals(request.requesterUserId());
        return !own && (actor.role() == UserRole.COMPANY_ADMIN || actor.userId().equals(request.assignedToUserId()))
                ? Waiter.ME : Waiter.OTHER;
    }

    /** An open document request waits on the party of its workflow step (DocumentRequestWorkflow). */
    static Waiter documentWaiter(VerifiedMyHrActor actor, DocumentRequestResponse request) {
        DocumentRequestWorkflow.Step step = documentStep(request);
        if (!DocumentRequestWorkflow.isOpen(step)) return Waiter.NONE;
        return switch (DocumentRequestWorkflow.party(step)) {
            case NOBODY -> Waiter.NONE;
            case ANY_COMPANY_ADMIN -> actor.role() == UserRole.COMPANY_ADMIN ? Waiter.ME : Waiter.OTHER;
            default -> actor.userId().equals(DocumentRequestWorkflow.actingUserId(step, request.requestedByUserId(),
                    request.requestedForUserId())) ? Waiter.ME : Waiter.OTHER;
        };
    }

    /** The document request's workflow step (DocumentRequestWorkflow), shared with the review-queue counts. */
    private static DocumentRequestWorkflow.Step documentStep(DocumentRequestResponse request) {
        return DocumentRequestWorkflow.step(request.requestDirection(), request.documentType(), request.status());
    }

    /**
     * " | next step: ... | waiting on: ..." for an open document request: which step it is in and who has to take it
     * (the user, a named person they can see, any Company Admin, or no one), so an open request is never presented as
     * the user's to-do when it waits on someone else.
     */
    private static String documentNextStep(VerifiedMyHrActor actor, Map<String, String> visible, DocumentRequestResponse request) {
        DocumentRequestWorkflow.Step step = documentStep(request);
        if (!DocumentRequestWorkflow.isOpen(step)) return "";
        String waiting = switch (DocumentRequestWorkflow.party(step)) {
            case RECIPIENT -> who(actor, visible, request.requestedForUserId(), request.requestedForName());
            case REQUESTER -> who(actor, visible, request.requestedByUserId(), request.requestedByName());
            case ANY_COMPANY_ADMIN -> actor.role() == UserRole.COMPANY_ADMIN ? "you (any Company Admin may approve it)"
                    : "a Company Admin";
            case NOBODY -> "no one (no further workflow step is defined)";
        };
        return " | next step: " + DocumentRequestWorkflow.describe(step) + " | waiting on: " + waiting;
    }

    private static boolean within(LocalDate date, WaviToolArguments.DateRange range) {
        return date != null && !date.isBefore(range.from()) && !date.isAfter(range.to());
    }

    private static boolean overlaps(LocalDate start, LocalDate end, WaviToolArguments.DateRange range) {
        if (start == null && end == null) return false;
        LocalDate from = start == null ? end : start;
        LocalDate to = end == null ? start : end;
        return !to.isBefore(range.from()) && !from.isAfter(range.to());
    }

    private static LocalDate day(LocalDateTime time) {
        return time == null ? null : time.toLocalDate();
    }

    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private static Map<String, String> managerIds(Sources sources, VerifiedMyHrActor actor) {
        try {
            Map<String, String> ids = sources.managerUserIds(actor);
            return ids == null ? Map.of() : ids;
        } catch (RuntimeException unreadable) {
            log.warn("MYHR_WAVI_RECORD_OPTIONAL read=managerUserIds failed={} at={} request={}",
                    unreadable.getClass().getSimpleName(), WaviAgentLoop.origin(unreadable), MyHrChatService.requestId());
            return Map.of();
        }
    }

    /**
     * A manager as a verified person: "you" when the assignment names the signed-in user, the listed person's name when
     * it names someone on the list; the recorded display name (which may be a login ID) is kept beside it so the user's
     * wording can be matched. Unverified assignments keep the display name only.
     */
    /** A reporting manager who is assigned but whose name is not on record: present, never "none". */
    static String assignedWithoutName(String roleLabel) {
        return "assigned" + (roleLabel == null || roleLabel.isBlank() ? "" : " (a " + roleLabel.strip() + ")")
                + ", name not recorded";
    }

    static String managerReference(VerifiedMyHrActor actor, String managerUserId, String displayed,
                                   Map<String, String> listedNames) {
        if (managerUserId == null) return displayed;
        String recorded = displayed == null || displayed.isBlank() ? "" : " (recorded as " + displayed + ")";
        if (managerUserId.equals(actor.userId())) return "you" + recorded;
        String listed = listedNames.get(managerUserId);
        if (listed != null && !listed.isBlank()) return listed.equals(displayed) ? listed : listed + recorded;
        return displayed == null || displayed.isBlank() ? assignedWithoutName(null) : displayed;
    }

    /**
     * A report whose rows stay inside Waypoint still has totals the answer may use: its first line (the service's own
     * counts and labels, never a person's row) becomes the result's shareable summary.
     */
    static WaviToolResult withTotals(WaviToolResult result) {
        if (result == null || result.text() == null || result.evidence() == null) return result;
        String first = result.text().lines().findFirst().orElse(null);
        return new WaviToolResult(result.kind(), result.text(), result.pageKeys(), result.reasonCode(), result.policyQuery(),
                result.facts(), result.evidence().withShareableSummary(first));
    }

    /** A breakdown value; a missing one is counted as NOT_RECORDED rather than left out. */
    private static String recorded(String value) {
        return value == null || value.isBlank() ? "NOT_RECORDED" : value;
    }

    private static String label(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static String key(String id, int position) {
        return id == null ? "#" + position : id;
    }

    private static <T> List<T> nonNull(List<T> list) {
        return list == null ? List.of() : list.stream().filter(Objects::nonNull).toList();
    }

    /** A failed source is not an empty result; let the agent report the read failure. */
    private static <T> List<T> quietly(java.util.function.Supplier<List<T>> read) {
        return nonNull(read.get());
    }

    /** Missing values are returned as null by their source; failures must not be presented as missing data. */
    private static <T> T quietlyOne(java.util.function.Supplier<T> read) {
        return read.get();
    }

    private static List<String> pages(VerifiedMyHrActor actor, MyHrConversationIntents.Page page) {
        return page.availableTo(actor.role()) ? List.of(page.name()) : List.of();
    }
}
