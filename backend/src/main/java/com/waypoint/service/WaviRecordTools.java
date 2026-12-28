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
import com.waypoint.enums.TimesheetEntryType;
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
    static final String GET_ORGANIZATION_ACCESS = "get_organization_access";
    static final String GET_ORGANIZATION_SETTINGS = "get_organization_settings";
    static final String GET_COMPENSATION = "get_compensation";
    static final String GET_EMPLOYEE_HOURS_REPORT = "get_employee_hours_report";
    static final Set<String> NAMES = Set.of(GET_PEOPLE, GET_TIMESHEETS, GET_PROFILE_CHANGE_REQUESTS, GET_DOCUMENT_REQUESTS,
            GET_PAYROLL, GET_AUDIT_HISTORY, GET_NOTIFICATIONS, GET_I983_WORKFLOWS, GET_WORKFORCE_REPORT, GET_TIMESHEET_REPORT,
            GET_TIMESHEET_COVERAGE, GET_ORGANIZATION_ACCESS, GET_ORGANIZATION_SETTINGS, GET_COMPENSATION,
            GET_EMPLOYEE_HOURS_REPORT);
    /** The record tools that can be narrowed to one person, by a handle the agent resolves. */
    static final Set<String> PERSON_FILTERED = Set.of(GET_PEOPLE, GET_TIMESHEETS, GET_TIMESHEET_COVERAGE,
            GET_PROFILE_CHANGE_REQUESTS, GET_DOCUMENT_REQUESTS, GET_PAYROLL, GET_AUDIT_HISTORY, GET_I983_WORKFLOWS,
            GET_ORGANIZATION_ACCESS, GET_COMPENSATION, GET_EMPLOYEE_HOURS_REPORT, GET_NOTIFICATIONS);
    /** Audit events read per query (the Audit History service's own largest page). */
    static final int AUDIT_PAGE = 100;
    /** Audit events fetched per chat tool page so every service page fits without truncating and older pages stay reachable. */
    static final int AUDIT_DISPLAY_PAGE = 40;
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

        /**
         * The ids of the submitted timesheets this user may approve or reject now (TimesheetService's own rule), or null
         * where no such rule is available (then the record tools read review authority as before).
         */
        default Set<String> reviewableTimesheetIds(VerifiedMyHrActor actor) {
            return null;
        }

        /**
         * The ids of the pending profile change requests this user may approve or reject now (ProfileChangeRequestService's
         * own rule), or null where no such rule is available.
         */
        default Set<String> decidableProfileChangeIds(VerifiedMyHrActor actor) {
            return null;
        }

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

        /** Filtered Payroll Readiness page; falls back to the unfiltered page when only that source is wired. */
        default com.waypoint.dto.myhr.PayrollReadinessResponse payrollReadinessPage(VerifiedMyHrActor actor, YearMonth month,
                                                                                 String search, String readiness,
                                                                                 String responsibility, int page, int size) {
            return payrollReadinessPage(actor, month, page, size);
        }

        /** Delegated directory records authorized by OrganizationAccessService (DIRECTORY_VIEW). */
        default List<WavyAccessReader.DelegatedDirectoryRecord> delegatedDirectory(VerifiedMyHrActor actor) {
            return List.of();
        }

        /** Delegated timesheets authorized by OrganizationAccessService (TIMESHEET_VIEW / TIMESHEET_REVIEW). */
        default List<TimesheetService.DelegatedTimesheet> delegatedTimesheets(VerifiedMyHrActor actor) {
            return List.of();
        }

        /** Delegated released documents authorized by OrganizationAccessService (DOCUMENT_VIEW / DOCUMENT_DOWNLOAD). */
        default List<WavyRecordReader.DelegatedDocumentRecord> delegatedDocuments(VerifiedMyHrActor actor) {
            return List.of();
        }

        /** Effective delegated access capabilities for the signed-in actor. */
        default Set<OrganizationAccessService.Permission> delegatedCapabilities(VerifiedMyHrActor actor) {
            return Set.of();
        }

        /** People visible to the actor through any delegated permission (used for handle registration and display). */
        default List<OrganizationAccessService.EmployeeOption> delegatedHandlePeople(VerifiedMyHrActor actor) {
            return List.of();
        }

        /** Company Admin: authoritative list of all accounts currently holding additional organization access grants. */
        default List<WavyAccessReader.PolicySummary> organizationAccessPolicies(VerifiedMyHrActor actor) {
            return List.of();
        }

        /** Signed-in user's own current effective additional organization access grants and scopes. */
        default WavyAccessReader.PolicySummary ownOrganizationAccess(VerifiedMyHrActor actor) {
            return null;
        }

        /** Company Admin: recorded hourly rates (WavyRecordReader#recordedCompensation); null where unavailable. */
        default List<WavyRecordReader.RecordedCompensation> recordedCompensation(VerifiedMyHrActor actor) {
            return null;
        }

        /** HR (direct reports) and Company Admin: the Reports page's Employee Hours report for one employee. */
        default com.waypoint.dto.myhr.MyHrEmployeeHoursReportResponse employeeHoursReport(VerifiedMyHrActor actor,
                String employeeId, LocalDate from, LocalDate to) {
            throw new IllegalStateException("Report source unavailable");
        }

        /** HR and Company Admin: the Employees page's detail record for one person they manage; null where not allowed. */
        default com.waypoint.dto.myhr.EmployeeDetailResponse employeeDetail(VerifiedMyHrActor actor, String userId) {
            return null;
        }

        /** The offer letter's terms as its document request's Offer Letter page shows them; null where not allowed. */
        default com.waypoint.dto.myhr.OfferLetterResponse offerLetter(VerifiedMyHrActor actor, String requestId) {
            return null;
        }

        /** Company Admin: whether Wavy AI is enabled for the organization (Wavy AI settings); null where unavailable. */
        default Boolean wavyAiEnabled(VerifiedMyHrActor actor) {
            return null;
        }

        /** Company Admin: the Organization Settings page's record (OrganizationSettingsService); null where unavailable. */
        default com.waypoint.dto.myhr.OrganizationSettingsResponse organizationSettings(VerifiedMyHrActor actor) {
            return null;
        }

        /** Company Admin: Organization Settings - Authorized Signature (AuthorizedSignatureService); null where unavailable. */
        default com.waypoint.dto.myhr.AuthorizedSignatureResponse authorizedSignature(VerifiedMyHrActor actor) {
            return null;
        }

        /** Company Admin: Organization Settings - Google email connection (GoogleConnectionService); null where unavailable. */
        default com.waypoint.dto.myhr.GoogleConnectionStatusResponse googleConnection(VerifiedMyHrActor actor) {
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
                timesheetReport(sources), timesheetCoverage(sources), organizationAccess(sources),
                organizationSettings(sources), compensation(sources), employeeHoursReport(sources));
    }

    /**
     * Recorded compensation: the hourly rate on each employee profile, Company Admin only (the one role the application
     * lets read it; Delegated Access grants none). Every rate, and anything computed from rates, is a value Waypoint fills
     * in locally - never sent to the model.
     */
    private static WaviTool compensation(Sources sources) {
        return tool(GET_COMPENSATION, "Company Admin: the hourly rate recorded on each employee profile (recorded "
                        + "compensation), with how many profiles have one and the average recorded rate. Rates are values "
                        + "Waypoint fills in. This is the recorded rate only: not earnings (Waypoint never estimates pay from "
                        + "hours) and not payments (Waypoint records no payroll payments or payslips). Offered compensation is "
                        + "in get_document_requests. Optional filter: person. Comparisons and rankings are "
                        + "computed by Waypoint over every matching profile: order (HIGHEST or LOWEST first) lists the "
                        + "people ranked by recorded rate with their rank, and the result states the highest, lowest, "
                        + "median and average rate (values Waypoint fills in) and how many profiles are above, at or "
                        + "below the average. To compare people, read them in one call and use their ranks.",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.enumOf("order", false,
                                List.of("NONE", "HIGHEST", "LOWEST"), "Rank by recorded hourly rate; NONE by default"),
                        pageSpec()), Set.of(UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    List<WavyRecordReader.RecordedCompensation> all = sources.recordedCompensation(actor);
                    if (all == null) throw new IllegalStateException("Compensation source unavailable");
                    List<WavyRecordReader.RecordedCompensation> matching = all.stream()
                            .filter(item -> matches(context, item.userId(), item.name())).toList();
                    List<BigDecimal> rates = matching.stream().map(WavyRecordReader.RecordedCompensation::hourlyRate)
                            .filter(java.util.Objects::nonNull).sorted().toList();
                    Map<String, String> visible = visible(sources, actor);
                    StringBuilder text = new StringBuilder("Recorded compensation (hourly rate on the employee profile): ")
                            .append(matching.size()).append(matching.size() == 1 ? " profile" : " profiles").append(", ")
                            .append(rates.size()).append(" with a recorded hourly rate");
                    BigDecimal average = null;
                    if (!rates.isEmpty()) {
                        average = rates.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                                .divide(BigDecimal.valueOf(rates.size()), 2, java.math.RoundingMode.HALF_UP);
                        int middle = rates.size() / 2;
                        BigDecimal median = rates.size() % 2 == 1 ? rates.get(middle) : rates.get(middle - 1)
                                .add(rates.get(middle)).divide(BigDecimal.valueOf(2), 2, java.math.RoundingMode.HALF_UP);
                        // Every figure computed from rates is itself a rate: filled in by Waypoint, never sent.
                        text.append(privateField("average recorded hourly rate", plain(average)))
                                .append(privateField("highest", plain(rates.getLast())))
                                .append(privateField("lowest", plain(rates.getFirst())))
                                .append(privateField("median", plain(median)));
                        final BigDecimal mean = average;
                        text.append(" | profiles above the average ").append(rates.stream().filter(r -> r.compareTo(mean) > 0).count())
                                .append(", at it ").append(rates.stream().filter(r -> r.compareTo(mean) == 0).count())
                                .append(", below it ").append(rates.stream().filter(r -> r.compareTo(mean) < 0).count());
                    }
                    text.append(". No payroll payments or estimated earnings are recorded.\n");
                    if (matching.isEmpty()) text.append(context.person() != null
                            ? "That person has no employee profile in your organization.\n" : "No employee profiles.\n");
                    String order = arguments.text("order");
                    if ("HIGHEST".equals(order) || "LOWEST".equals(order)) {
                        Comparator<BigDecimal> byRate = "HIGHEST".equals(order) ? Comparator.reverseOrder() : Comparator.naturalOrder();
                        List<WavyRecordReader.RecordedCompensation> ranked = matching.stream()
                                .sorted(Comparator.comparing(WavyRecordReader.RecordedCompensation::hourlyRate,
                                        Comparator.nullsLast(byRate))).toList();
                        text.append("Ranked by recorded hourly rate, ").append("HIGHEST".equals(order) ? "highest" : "lowest")
                                .append(" first (equal rates share a rank; no rate recorded is listed last, unranked):\n");
                        List<String> rankedLines = new ArrayList<>();
                        int rank = 0;
                        BigDecimal previous = null;
                        for (int i = 0; i < ranked.size(); i++) {
                            var item = ranked.get(i);
                            if (item.hourlyRate() != null && (previous == null || item.hourlyRate().compareTo(previous) != 0)) {
                                rank = i + 1;
                                previous = item.hourlyRate();
                            }
                            String vsAverage = item.hourlyRate() == null || average == null ? ""
                                    : item.hourlyRate().compareTo(average) > 0 ? " | above the average"
                                    : item.hourlyRate().compareTo(average) < 0 ? " | below the average" : " | at the average";
                            rankedLines.add("- " + (item.hourlyRate() == null ? "unranked" : "rank " + rank) + " | "
                                    + who(actor, visible, item.userId(), item.name()) + vsAverage
                                    + (item.hourlyRate() == null ? " | hourly rate not recorded"
                                    : privateField("hourly rate", plain(item.hourlyRate()))));
                        }
                        boolean partial = appendRows(text, rankedLines, line -> line, arguments);
                        return result(text, pages(actor, MyHrConversationIntents.Page.EMPLOYEES), matching.size(), partial, false);
                    }
                    boolean partial = appendRows(text, matching, item -> "- " + who(actor, visible, item.userId(), item.name())
                                    + privateField("employee ID", item.employeeId())
                                    + (item.hourlyRate() == null ? " | hourly rate not recorded"
                                    : privateField("hourly rate", plain(item.hourlyRate()))),
                            arguments);
                    return result(text, pages(actor, MyHrConversationIntents.Page.EMPLOYEES), matching.size(), partial, false);
                });
    }

    /** The Reports page's Employee Hours report (MyHrReportService#getEmployeeHoursReport), for one person in scope. */
    private static WaviTool employeeHoursReport(Sources sources) {
        return tool(GET_EMPLOYEE_HOURS_REPORT, "HR (direct reports) and Company Admin: the Reports page's Employee Hours "
                        + "report for one person over a date range: total hours from SUBMITTED and APPROVED "
                        + "timesheets overlapping the range (the report's definition, which differs from Hours Overview) and "
                        + "each timesheet with whether it counts. Requires person and period.",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.dateRange("period", true, PAST_DAYS, FUTURE_DAYS,
                        "Report dates from/to, yyyy-MM-dd/yyyy-MM-dd"), pageSpec()), Set.of(UserRole.HR, UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    if (context == null || context.person() == null) {
                        return WaviToolResult.clarify("Whose Employee Hours report do you mean?");
                    }
                    String employeeId = context.person().employeeId();
                    if (employeeId == null) {
                        for (EmployeeSummaryResponse person : quietly(() -> sources.people(actor))) {
                            if (context.person().userId() != null && context.person().userId().equals(person.userId())) {
                                employeeId = person.employeeId();
                            }
                        }
                    }
                    if (employeeId == null) {
                        return WaviToolResult.notAvailable("NOT_IN_REPORT_SCOPE", "The Employee Hours report covers only "
                                + "people whose employee profile you manage.", pages(actor, MyHrConversationIntents.Page.REPORTS));
                    }
                    var period = arguments.dateRange("period");
                    var report = sources.employeeHoursReport(actor, employeeId, period.from(), period.to());
                    if (report == null) throw new IllegalStateException("Report source unavailable");
                    Map<String, String> visible = visible(sources, actor);
                    StringBuilder text = new StringBuilder("Employee Hours report (Reports page) for ")
                            .append(who(actor, visible, context.person().userId(), report.employeeName()))
                            .append(field("period", period)).append(field("report total hours (SUBMITTED and APPROVED "
                                    + "timesheets overlapping the period; not Hours Overview)", plain(report.totalHours())))
                            .append(field("timesheets", nonNull(report.timesheets()).size())).append(".\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean partial = appendRows(text, nonNull(report.timesheets()), row -> "- "
                                    + row.periodStartDate() + " to " + row.periodEndDate() + field("hours", row.hours())
                                    + field("status", row.status()) + (row.countedTowardTotal() ? " | counted" : " | not counted"),
                            row -> row(who(actor, visible, context.person().userId(), report.employeeName()),
                                    row.status() == null ? null : row.status().name(), row.periodStartDate(),
                                    row.periodEndDate(), "hours", row.hours()), typed, arguments);
                    return result(text, pages(actor, MyHrConversationIntents.Page.REPORTS), nonNull(report.timesheets()).size(),
                            partial, false, typed);
                });
    }

    /**
     * One section of a page read through its own service: if that service fails, the section is reported as unread and
     * the rest of the page still answers. Nothing is guessed for the unread section.
     */
    private static <T> T section(java.util.function.Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static String wavyAi(Sources sources, VerifiedMyHrActor actor) {
        Boolean enabled = quietlyOne(() -> sources.wavyAiEnabled(actor));
        return enabled == null ? null : enabled ? "enabled for the organization" : "disabled for the organization";
    }

    /** The Organization Settings page, read through the same Company-Admin-only service the page uses. */
    private static WaviTool organizationSettings(Sources sources) {
        return tool(GET_ORGANIZATION_SETTINGS, "Company Admin: the organization's settings as the Organization Settings page "
                        + "shows them - name, code, contact email and phone, address, size, industry, website, description, "
                        + "payroll period, Wavy AI status and the administrator contact; the Authorized Signature used on "
                        + "signed documents (signatory, title, effective date, whether it is active and in effect, and "
                        + "whose My HR Profile signature it uses); and the Google email connection the page no longer "
                        + "shows (status, account, connected, last sent, last error). The contact email, phone, address "
                        + "and website, tax and E-Verify numbers, the administrator's own contact details, the signatory's "
                        + "name and the connected Google account are values Waypoint fills in.",
                WaviToolArguments.Schema.of(),
                Set.of(UserRole.COMPANY_ADMIN),
                (actor, arguments, context) -> {
                    var settings = sources.organizationSettings(actor);
                    if (settings == null) {
                        return WaviToolResult.notAvailable("SOURCE_UNAVAILABLE",
                                "Organization settings could not be read right now.", pages(actor,
                                        MyHrConversationIntents.Page.ORGANIZATION_SETTINGS));
                    }
                    String address = java.util.stream.Stream.of(settings.streetAddress(), settings.city(), settings.state(),
                                    settings.zipCode()).filter(part -> part != null && !part.isBlank())
                            .collect(java.util.stream.Collectors.joining(", "));
                    StringBuilder text = new StringBuilder("Organization settings (Organization Settings page):\n- ")
                            .append(settings.organizationName() == null ? "(no name recorded)" : settings.organizationName())
                            .append(field("organization code", settings.organizationCode()))
                            // Contact values have the shape of an email, a phone number or a link: sent as written,
                            // the outbound guard would refuse the whole request. Waypoint fills them in locally.
                            .append(privateField("organization email", settings.organizationEmail()))
                            .append(privateField("phone", settings.phoneNumber()))
                            .append(privateField("address", address.isEmpty() ? null : address))
                            .append(field("size", settings.organizationSize()))
                            .append(field("industry", settings.industry()))
                            .append(privateField("website", settings.website()))
                            .append(field("payroll period", settings.payrollPeriod() == null ? "not set yet"
                                    : settings.payrollPeriod()))
                            .append(privateField("EIN", settings.einNumber()))
                            .append(privateField("E-Verify number", settings.eVerifyNumber()))
                            .append(field("administrator", settings.adminName()))
                            .append(privateField("administrator email", settings.adminEmail()))
                            .append(privateField("administrator phone", settings.adminPhoneNumber()))
                            .append(privateField("description", settings.description()))
                            .append(field("Wavy AI", wavyAi(sources, actor)))
                            .append(field("organization logo", settings.organizationLogoUrl() == null
                                    || settings.organizationLogoUrl().isBlank() ? "not uploaded" : "uploaded"))
                            .append('\n');
                    // The page's other two sections, each read through its own Company-Admin-only service. A section that
                    // cannot be read is said to be unread, never reported as not set up.
                    var signature = section(() -> sources.authorizedSignature(actor));
                    if (signature == null) {
                        text.append("- Authorized Signature: could not be read right now.\n");
                    } else {
                        Map<String, String> visible = visible(sources, actor);
                        text.append("- Authorized Signature")
                                .append(privateField("signatory", signature.signatoryName()))
                                .append(field("signatory title", signature.signatoryTitle()))
                                .append(field("effective date", signature.effectiveDate()))
                                .append(" | ").append(signature.active() ? "active" : "not active")
                                .append(" | ").append(signature.inEffect() ? "in effect for signing" : "not in effect for signing")
                                .append(" | signature image from the My HR Profile of ")
                                .append(signature.signatureOwnerIsViewer() ? "you"
                                        : who(actor, visible, signature.signatureOwnerUserId(), signature.signatureOwnerName()))
                                .append(signature.signatureConfigured() ? " (uploaded)" : " (not uploaded)")
                                .append('\n');
                    }
                    var google = section(() -> sources.googleConnection(actor));
                    if (google == null) {
                        text.append("- Google email connection: could not be read right now.\n");
                    } else {
                        // Production removed this card from the page (8c19f56); the connection itself remains.
                        text.append("- Google email connection (the Organization Settings page no longer shows it)")
                                .append(google.featureEnabled() ? "" : " | not offered on this platform")
                                .append(field("status", google.status()))
                                .append(privateField("connected account", google.googleAccountEmail()))
                                .append(field("connected", google.connectedAt() == null ? null : google.connectedAt().toLocalDate()))
                                .append(field("last email sent", google.lastSendAt() == null ? null : google.lastSendAt().toLocalDate()))
                                .append(field("last error", google.lastErrorCode()))
                                .append('\n');
                    }
                    return result(text, pages(actor, MyHrConversationIntents.Page.ORGANIZATION_SETTINGS), 1, false, false,
                            List.of());
                });
    }

    private static WaviTool organizationAccess(Sources sources) {
        return tool(GET_ORGANIZATION_ACCESS,
                "Authoritative current additional organization access (delegated permissions and scopes) from Organization "
                        + "Access settings — use this instead of Audit History for who currently has delegated access or what "
                        + "permissions are granted. Company Admin: lists every account currently holding additional access, "
                        + "each permission "
                        + "and scope (ASSIGNED, SELECTED with specific employees, or ORGANIZATION). HR and Employee: shows only "
                        + "their own current effective additional access grants and scopes. Optional filters: person (a handle, "
                        + "Company Admin only), permission, scope, page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("permission", false,
                                withAny(OrganizationAccessService.Permission.values()),
                                "Filter by granted permission; ANY by default"),
                        WaviToolArguments.Spec.enumOf("scope", false,
                                withAny(OrganizationAccessService.Scope.values()),
                                "Filter by grant scope (ASSIGNED, SELECTED, ORGANIZATION); ANY by default"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    String permissionFilter = choice(arguments, "permission");
                    String scopeFilter = choice(arguments, "scope");
                    if (actor.role() == UserRole.COMPANY_ADMIN) {
                        List<WavyAccessReader.PolicySummary> all = nonNull(sources.organizationAccessPolicies(actor));
                        List<WavyAccessReader.PolicySummary> matching = all.stream()
                                .filter(policy -> matches(context, policy.userId(), policy.name()))
                                .filter(policy -> matchesAccessGrant(policy, permissionFilter, scopeFilter))
                                .toList();
                        // Sorted: a policy's grants have no order of their own, and one answer must not vary between reads.
                        Map<String, Integer> byPermission = new java.util.TreeMap<>();
                        Map<String, Integer> byScope = new java.util.TreeMap<>();
                        for (var policy : matching) {
                            if (policy.grants() == null) continue;
                            for (var entry : policy.grants().entrySet()) {
                                if (entry.getKey() == null || entry.getValue() == null) continue;
                                if (permissionFilter != null && !permissionFilter.equalsIgnoreCase(entry.getKey().name())) continue;
                                if (scopeFilter != null && (entry.getValue().scope() == null
                                        || !scopeFilter.equalsIgnoreCase(entry.getValue().scope().name()))) continue;
                                byPermission.merge(entry.getKey().name(), 1, Integer::sum);
                                if (entry.getValue().scope() != null) {
                                    byScope.merge(entry.getValue().scope().name(), 1, Integer::sum);
                                }
                            }
                        }
                        StringBuilder text = new StringBuilder("Current additional organization access grants (authoritative Organization Access settings): ")
                                .append(matching.size()).append(matching.size() == 1 ? " account" : " accounts");
                        if (!byPermission.isEmpty()) {
                            text.append("; by permission: ").append(byPermission.entrySet().stream()
                                    .map(e -> e.getKey() + " " + e.getValue()).collect(java.util.stream.Collectors.joining(", ")));
                        }
                        if (!byScope.isEmpty()) {
                            text.append("; by scope: ").append(byScope.entrySet().stream()
                                    .map(e -> e.getKey() + " " + e.getValue()).collect(java.util.stream.Collectors.joining(", ")));
                        }
                        text.append(".\n");
                        if (matching.isEmpty()) {
                            text.append(context.person() != null
                                    ? "That account does not currently hold any matching additional organization access grants.\n"
                                    : "No accounts currently hold matching additional organization access grants.\n");
                        }
                        List<WaviToolResult.Row> typed = new ArrayList<>();
                        boolean partial = appendRows(text, matching,
                                policy -> formatPolicyRow(policy, permissionFilter, scopeFilter),
                                policy -> row(policy.name() == null ? "(unnamed)" : policy.name(),
                                        policy.role() == null ? null : policy.role().name(), null, null,
                                        "grants", policy.grants() == null ? 0 : policy.grants().size(),
                                        "updated", policy.updatedAt() == null ? null
                                                : LocalDate.ofInstant(policy.updatedAt(), java.time.ZoneId.systemDefault())),
                                typed, arguments);
                        return result(text, pages(actor, MyHrConversationIntents.Page.EMPLOYEES),
                                matching.size(), partial, false, typed);
                    }
                    if (context != null && context.person() != null
                            && !actor.userId().equals(context.person().userId())) {
                        return WaviToolResult.answer(
                                "Only a Company Admin can inspect another account's additional organization access grants. "
                                        + "You can check your own current delegated access.",
                                List.of());
                    }
                    var own = sources.ownOrganizationAccess(actor);
                    if (own == null || own.grants() == null || own.grants().isEmpty()) {
                        return WaviToolResult.answer(
                                "You do not currently have any additional organization access grants.", List.of());
                    }
                    boolean matchesFilters = matchesAccessGrant(own, permissionFilter, scopeFilter);
                    StringBuilder text = new StringBuilder("Your current additional organization access grants:\n");
                    if (!matchesFilters) {
                        text.append("None of your current additional organization access grants match those filters.\n");
                    } else {
                        text.append(formatOwnGrants(own, permissionFilter, scopeFilter)).append('\n');
                    }
                    List<String> pageKeys = pages(actor, MyHrConversationIntents.Page.DELEGATED_ACCESS);
                    return result(text, pageKeys, matchesFilters ? own.grants().size() : 0, false, false, List.of());
                });
    }

    private static boolean matchesAccessGrant(WavyAccessReader.PolicySummary policy,
                                              String permissionFilter, String scopeFilter) {
        if (policy == null || policy.grants() == null || policy.grants().isEmpty()) return false;
        if (permissionFilter == null && scopeFilter == null) return true;
        for (var entry : policy.grants().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            if (permissionFilter != null && !permissionFilter.equalsIgnoreCase(entry.getKey().name())) continue;
            if (scopeFilter != null && (entry.getValue().scope() == null
                    || !scopeFilter.equalsIgnoreCase(entry.getValue().scope().name()))) continue;
            return true;
        }
        return false;
    }

    private static String formatPolicyRow(WavyAccessReader.PolicySummary policy,
                                          String permissionFilter, String scopeFilter) {
        StringBuilder row = new StringBuilder("- ")
                .append(policy.name() == null || policy.name().isBlank() ? "(unnamed)" : policy.name())
                .append(field("role", policy.role() == null ? null : policy.role().name()))
                .append(" | grants: ")
                .append(describeGrants(policy, permissionFilter, scopeFilter));
        if (policy.updatedAt() != null) {
            row.append(" | updated ").append(LocalDate.ofInstant(policy.updatedAt(), java.time.ZoneId.systemDefault()));
            if (policy.updatedByName() != null && !policy.updatedByName().isBlank()) {
                row.append(" by ").append(policy.updatedByName());
            }
        }
        return row.toString();
    }

    private static String formatOwnGrants(WavyAccessReader.PolicySummary policy,
                                          String permissionFilter, String scopeFilter) {
        StringBuilder out = new StringBuilder("- ").append(describeGrants(policy, permissionFilter, scopeFilter));
        if (policy.updatedAt() != null) {
            out.append(" | updated ").append(LocalDate.ofInstant(policy.updatedAt(), java.time.ZoneId.systemDefault()));
        }
        return out.toString();
    }

    /** Each permission as the Organization Access settings show it, so an answer can use the page's own wording. */
    static final Map<OrganizationAccessService.Permission, String> ACCESS_PAGE_LABELS = Map.of(
            OrganizationAccessService.Permission.DIRECTORY_VIEW, "View employee directory",
            OrganizationAccessService.Permission.DOCUMENT_VIEW, "View released employee documents",
            OrganizationAccessService.Permission.DOCUMENT_DOWNLOAD, "Use document download action",
            OrganizationAccessService.Permission.TIMESHEET_VIEW, "View submitted timesheets",
            OrganizationAccessService.Permission.TIMESHEET_REVIEW, "Approve and reject submitted timesheets",
            OrganizationAccessService.Permission.PAYROLL_READINESS_VIEW, "View payroll readiness",
            OrganizationAccessService.Permission.PAYROLL_READINESS_SEND_REMINDERS, "Send payroll readiness reminders");

    private static String describeGrants(WavyAccessReader.PolicySummary policy,
                                         String permissionFilter, String scopeFilter) {
        List<String> parts = new ArrayList<>();
        for (var perm : OrganizationAccessService.Permission.values()) {
            var grant = policy.grants().get(perm);
            if (grant == null) continue;
            if (permissionFilter != null && !permissionFilter.equalsIgnoreCase(perm.name())) continue;
            if (scopeFilter != null && (grant.scope() == null
                    || !scopeFilter.equalsIgnoreCase(grant.scope().name()))) continue;
            String label = ACCESS_PAGE_LABELS.get(perm);
            StringBuilder item = new StringBuilder(label == null ? "" : label + " - ").append(perm.name()).append(" (")
                    .append(grant.scope() == null ? "UNKNOWN" : grant.scope().name());
            if (grant.scope() == OrganizationAccessService.Scope.SELECTED && grant.employeeIds() != null
                    && !grant.employeeIds().isEmpty()) {
                List<String> names = new ArrayList<>();
                for (String empId : grant.employeeIds()) {
                    var opt = policy.selectedEmployees() == null ? null : policy.selectedEmployees().get(empId);
                    names.add(opt != null && opt.name() != null && !opt.name().isBlank() ? opt.name() : "(employee)");
                }
                names.sort(String.CASE_INSENSITIVE_ORDER);
                item.append(": ").append(String.join(", ", names));
            }
            item.append(')');
            parts.add(item.toString());
        }
        return parts.isEmpty() ? "none" : String.join("; ", parts);
    }

    private static WaviTool timesheetReport(Sources sources) {
        return tool(GET_TIMESHEET_REPORT, "The Reports page timesheet report for the signed-in reviewer, scoped to "
                        + "accessible people, with service totals, statuses and attention counts (people as handles, "
                        + "employee IDs as values Waypoint fills in). Provide a date range and optionally a page.",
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
                            .append(field("exceptions", summary.exceptions()));
                    if (!nonNull(report.attentionRequired()).isEmpty()) {
                        text.append("; attention counts: ").append(nonNull(report.attentionRequired()).stream()
                                .map(item -> readable(item.label()) + " " + item.count())
                                .collect(java.util.stream.Collectors.joining(", ")));
                    }
                    text.append(".\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    // People in the actor's current scope by name (sent as handles), anyone else as a value Waypoint fills in.
                    Map<String, String> visible = visible(sources, actor);
                    boolean shortened = appendRows(text, nonNull(report.content()), row -> "- "
                            + who(actor, visible, row.employeeUserId(), row.employeeName())
                            + privateField("employee ID", row.employeeId()) + field("job title", row.designation())
                            + field("manager", row.reportingManagerName() == null ? null
                                    : who(actor, visible, row.reportingManagerUserId(), row.reportingManagerName()))
                            + field("period start", row.periodStartDate())
                            + field("period end", row.periodEndDate()) + field("hours", row.totalHours())
                            + field("status", row.status()) + field("issues", row.issues())
                            + field("submitted", row.submittedAt()) + field("reviewed", row.reviewedAt())
                            + field("review comment", row.reviewComment()) + field("change reason", row.changeReason()),
                            row -> row(who(actor, visible, row.employeeUserId(), row.employeeName()),
                                    row.status() == null ? null : row.status().name(),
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
        return tool(GET_TIMESHEET_COVERAGE, "HR, Company Admin, and users with delegated View payroll readiness access: "
                        + "for a date range (at most 93 days), each authorized active person's timesheet coverage of the "
                        + "required work days, computed by Waypoint: timesheet records touching the range, statuses, "
                        + "required, submitted and approved days, and required days up to today that are not covered "
                        + "(missing). Use it for who has missing or incomplete timesheets for a week or month. It is not "
                        + "payroll readiness (use get_payroll for that). Required: period (yyyy-MM-dd/yyyy-MM-dd). "
                        + "Optional: person, page.",
                WaviToolArguments.Schema.of(WaviToolArguments.Spec.dateRange("period", true, PAST_DAYS, FUTURE_DAYS,
                        "Range from/to, yyyy-MM-dd/yyyy-MM-dd"), pageSpec()),
                Set.of(UserRole.HR, UserRole.COMPANY_ADMIN),
                // The same permission PayrollReadinessService.rangeCoverage requires of an employee.
                Set.of(OrganizationAccessService.Permission.PAYROLL_READINESS_VIEW),
                (actor, arguments, context) -> {
                    List<String> pages = new ArrayList<>(readinessPages(sources, actor));
                    if (!sources.delegatedCapabilities(actor).isEmpty()) {
                        pages.addAll(pages(actor, MyHrConversationIntents.Page.DELEGATED_ACCESS));
                    }
                    var period = arguments.dateRange("period");
                    if (java.time.temporal.ChronoUnit.DAYS.between(period.from(), period.to()) > 92) {
                        return WaviToolResult.notAvailable("RANGE_TOO_LONG",
                                "Timesheet coverage is computed for at most 93 days at a time; ask for a shorter period.", pages);
                    }
                    List<PayrollReadinessService.RangeCoverage> allPeople = sources.timesheetCoverage(actor, period.from(), period.to());
                    if (allPeople == null) {
                        return WaviToolResult.notAvailable("SOURCE_UNAVAILABLE", "Timesheet coverage can't be read right now.", pages);
                    }
                    List<PayrollReadinessService.RangeCoverage> people = context != null && context.person() != null
                            ? allPeople.stream().filter(row -> matches(context, row.userId(), row.name())).toList()
                            : allPeople;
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
                    text.append(missingDates(sources, actor, people, period));
                    return result(text, pages, people.size(), partial, false, typed);
                });
    }

    /** " | days until cutoff 5", " | cutoff is today" or " | cutoff passed 13 days ago": no negative day counts. */
    static String cutoffTiming(Number days) {
        if (days == null) return "";
        long value = days.longValue();
        if (value > 0) return field("days until cutoff", value);
        if (value == 0) return " | cutoff is today";
        return " | cutoff passed " + (-value) + (value == -1 ? " day ago" : " days ago");
    }

    /** A day Payroll Readiness writes without its year: "Nov 3" in "Required dates without submitted or approved time". */
    private static final java.util.regex.Pattern YEARLESS_DAY = java.util.regex.Pattern
            .compile("\\b(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) (\\d{1,2})\\b(?!,? \\d{4})");
    private static final java.time.format.DateTimeFormatter YEARLESS_READ = java.time.format.DateTimeFormatter
            .ofPattern("MMM d uuuu", java.util.Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final java.time.format.DateTimeFormatter FULL_DAY = java.time.format.DateTimeFormatter
            .ofPattern("EEE MMM d, uuuu", java.util.Locale.US);

    /**
     * A payroll row's reason with each day written in full ("Tue Nov 3, 2026"). Payroll Readiness lists the missing days
     * without a year; each lies in the row's required period, which gives the year, so a missing day can be named as the
     * date it is. A day that is no date of the period is left as written.
     */
    static String datedReason(String reason, LocalDate from, LocalDate to) {
        if (reason == null || from == null || to == null || to.isBefore(from)) return reason;
        java.util.regex.Matcher day = YEARLESS_DAY.matcher(reason);
        StringBuilder out = new StringBuilder();
        while (day.find()) {
            LocalDate found = null;
            for (int year = from.getYear(); year <= to.getYear() && found == null; year++) {
                try {
                    LocalDate candidate = LocalDate.parse(day.group(1) + " " + day.group(2) + " " + year, YEARLESS_READ);
                    if (!candidate.isBefore(from) && !candidate.isAfter(to)) found = candidate;
                } catch (java.time.format.DateTimeParseException noSuchDay) {
                    // not a date of that year
                }
            }
            day.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(found == null ? day.group() : found.format(FULL_DAY)));
        }
        day.appendTail(out);
        return out.toString();
    }

    /** At most this many missing dates are written for one group of people. */
    private static final int MISSING_DATES_LISTED = 31;

    /**
     * The required dates up to today that each person has not covered, grouped when several people miss the same dates.
     * Payroll Readiness counts them but does not list them for a range; they are worked out here from the timesheets the
     * user can see, by the service's own rule ({@link #uncoveredDueDates}), and written only for a person whose dates
     * add up to the service's own counts. Anyone else keeps the count alone.
     */
    static String missingDates(Sources sources, VerifiedMyHrActor actor, List<PayrollReadinessService.RangeCoverage> people,
                               WaviToolArguments.DateRange period) {
        List<PayrollReadinessService.RangeCoverage> missing = people.stream().filter(row -> row.dueMissingDays() > 0).toList();
        if (missing.isEmpty()) return "";
        Map<String, List<TimesheetResponse>> sheets = new LinkedHashMap<>();
        Set<String> seen = new java.util.HashSet<>();
        java.util.function.Consumer<TimesheetResponse> add = sheet -> {
            if (sheet == null || sheet.employeeUserId() == null || (sheet.id() != null && !seen.add(sheet.id()))) return;
            sheets.computeIfAbsent(sheet.employeeUserId(), ignored -> new ArrayList<>()).add(sheet);
        };
        nonNull(sources.timesheets(actor)).forEach(add);
        for (var item : nonNull(sources.delegatedTimesheets(actor))) if (item != null) add.accept(item.timesheet());
        Map<List<LocalDate>, List<String>> groups = new LinkedHashMap<>();
        List<String> countOnly = new ArrayList<>();
        for (var row : missing) {
            List<LocalDate> dates = uncoveredDueDates(sheets.getOrDefault(row.userId(), List.of()), row, period);
            String who = actor.userId().equals(row.userId()) ? "you" : row.name();
            if (dates == null) countOnly.add(who);
            else groups.computeIfAbsent(dates, ignored -> new ArrayList<>()).add(who);
        }
        StringBuilder out = new StringBuilder();
        if (!groups.isEmpty()) {
            out.append("Missing dates (required dates up to today with no SUBMITTED or APPROVED time, by the same rule):\n");
            for (var group : groups.entrySet()) {
                List<LocalDate> dates = group.getKey();
                out.append("- ").append(namesList(group.getValue(), TYPE_PEOPLE_LISTED)).append(": ")
                        .append(dates.stream().limit(MISSING_DATES_LISTED).map(WaviRecordTools::weekdayDate)
                                .collect(java.util.stream.Collectors.joining(", ")))
                        .append(dates.size() > MISSING_DATES_LISTED ? ", and " + (dates.size() - MISSING_DATES_LISTED)
                                + " more" : "").append('\n');
            }
        }
        if (!countOnly.isEmpty()) {
            out.append("Missing dates are not listed for ").append(namesList(countOnly, TYPE_PEOPLE_LISTED))
                    .append(" (only the count above): not every timesheet behind it is visible here.\n");
        }
        return out.toString();
    }

    private static String weekdayDate(LocalDate date) {
        return date.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + date;
    }

    /**
     * A person's required dates up to today without SUBMITTED or APPROVED time, by PayrollReadinessService's own coverage
     * rule (coverageSnapshot): the timesheets touching the range; each record's dates moved by its calendar-day offset;
     * for each date the most recently changed record decides, drafts included, and a rejected one falls back to the most
     * recent approved one. The due required dates are the service's: the first dueRequiredDays required dates from the
     * person's start in the range, required meaning Monday to Friday, or every day where weekend coverage is required
     * (recognised from the service's requiredDays). Null when the result does not reproduce the service's own counts.
     */
    static List<LocalDate> uncoveredDueDates(List<TimesheetResponse> sheets, PayrollReadinessService.RangeCoverage row,
                                             WaviToolArguments.DateRange period) {
        LocalDate start = row.startDate() != null && row.startDate().isAfter(period.from()) ? row.startDate() : period.from();
        if (start.isAfter(period.to())) return null;
        long weekdays = start.datesUntil(period.to().plusDays(1)).filter(WaviRecordTools::weekday).count();
        long everyDay = java.time.temporal.ChronoUnit.DAYS.between(start, period.to()) + 1;
        boolean weekendsRequired;
        if (row.requiredDays() == weekdays) weekendsRequired = false;
        else if (row.requiredDays() == everyDay) weekendsRequired = true;
        else return null;
        List<LocalDate> due = start.datesUntil(period.to().plusDays(1)).filter(date -> weekendsRequired || weekday(date))
                .limit(Math.max(0, row.dueRequiredDays())).toList();
        if (due.size() != row.dueRequiredDays()) return null;
        record Dated(TimesheetStatus status, LocalDateTime recency) {
        }
        Map<LocalDate, List<Dated>> byDate = new LinkedHashMap<>();
        for (TimesheetResponse sheet : sheets) {
            if (sheet.periodStartDate() == null || sheet.periodEndDate() == null
                    || sheet.periodStartDate().isAfter(period.to()) || sheet.periodEndDate().isBefore(period.from())) continue;
            List<TimesheetEntryResponse> entries = sheet.entries() == null ? List.of() : sheet.entries();
            int offset = calendarDayOffset(entries);
            LocalDate first = sheet.periodStartDate().plusDays(offset);
            LocalDate last = sheet.periodEndDate().plusDays(offset);
            LocalDateTime recency = sheet.updatedAt() != null ? sheet.updatedAt()
                    : sheet.submittedAt() != null ? sheet.submittedAt()
                    : sheet.createdAt() != null ? sheet.createdAt() : LocalDateTime.MIN;
            for (TimesheetEntryResponse entry : entries) {
                if (entry == null || entry.workDate() == null) continue;
                LocalDate date = entry.workDate().plusDays(offset);
                if (date.isBefore(first) || date.isAfter(last)) continue;
                byDate.computeIfAbsent(date, ignored -> new ArrayList<>()).add(new Dated(sheet.status(), recency));
            }
        }
        List<LocalDate> uncovered = new ArrayList<>();
        for (LocalDate date : due) {
            List<Dated> candidates = byDate.getOrDefault(date, List.of());
            Dated latest = candidates.stream().max(Comparator.comparing(Dated::recency)).orElse(null);
            if (latest != null && latest.status() == TimesheetStatus.REJECTED) {
                latest = candidates.stream().filter(candidate -> candidate.status() == TimesheetStatus.APPROVED)
                        .max(Comparator.comparing(Dated::recency)).orElse(latest);
            }
            boolean covered = latest != null && (latest.status() == TimesheetStatus.APPROVED
                    || latest.status() == TimesheetStatus.SUBMITTED);
            if (!covered) uncovered.add(date);
        }
        return uncovered.size() == row.dueMissingDays() ? uncovered : null;
    }

    private static boolean weekday(LocalDate date) {
        return date.getDayOfWeek() != java.time.DayOfWeek.SATURDAY && date.getDayOfWeek() != java.time.DayOfWeek.SUNDAY;
    }

    /** PayrollReadinessService.calendarDayOffset: 1 when every entry's weekday is the next day's (a date read one day early). */
    private static int calendarDayOffset(List<TimesheetEntryResponse> entries) {
        if (entries.isEmpty()) return 0;
        for (TimesheetEntryResponse entry : entries) {
            if (entry == null || entry.workDate() == null
                    || !entry.workDate().plusDays(1).getDayOfWeek().name().equalsIgnoreCase(entry.dayOfWeek())) return 0;
        }
        return 1;
    }

    /** The coverage state in the system's own terms; COVERED when every day due so far is covered. */
    static String coverageState(PayrollReadinessService.RangeCoverage row) {
        if (row.dueMissingDays() == 0) return row.dueRequiredDays() == 0 ? "NOT_YET_DUE" : "COVERED";
        return row.timesheetRecords() == 0 ? "MISSING_TIMESHEET" : "INCOMPLETE_TIMESHEET";
    }

    private static WaviTool workforceReport(Sources sources) {
        return tool(GET_WORKFORCE_REPORT, "The Reports page workforce report for the signed-in reviewer. "
                        + "Includes scope, employee and manager counts, employee hours and timesheet statuses (people as "
                        + "handles, employee IDs as values Waypoint fills in). Optional period in days and page.",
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
                    // People in the actor's current scope by name (sent as handles), anyone else as a value Waypoint fills in.
                    Map<String, String> visible = visible(sources, actor);
                    if (!rows.isEmpty()) text.append("Employees (one row per employee profile):\n");
                    boolean partial = appendRows(text, rows, row -> "- " + who(actor, visible, null, row.name())
                            + privateField("employee ID", row.employeeId()) + field("job title", row.designation())
                            + field("employment type", row.employmentType()) + field("status", row.accountStatus())
                            + field("manager", row.reportingManagerName() == null ? null
                                    : who(actor, visible, null, row.reportingManagerName()))
                            + field("hours", row.totalHours()) + field("timesheet status", row.timesheetStatus()),
                            row -> row(who(actor, visible, null, row.name()), null, null, null, "hours", row.totalHours()),
                            typed, arguments);
                    if (!nonNull(report.managerSummary()).isEmpty()) {
                        text.append("Manager summary (one row per reporting manager):\n");
                        boolean managersPartial = appendRows(text, nonNull(report.managerSummary()),
                                row -> "- " + who(actor, visible, null, row.managerName())
                                        + field("direct reports", row.directReportCount()),
                                row -> row(who(actor, visible, null, row.managerName()), null, null, null, "direct reports",
                                        row.directReportCount()),
                                typed, arguments);
                        partial |= managersPartial;
                    }
                    return withTotals(result(text, pages(actor, MyHrConversationIntents.Page.REPORTS),
                            (int) Math.min(Integer.MAX_VALUE, report.totalEmployees()), partial, false, typed));
                });
    }

    /** Workflow details are read through the existing request-level authorization; content remains local. */
    private static WaviTool i983Workflows(Sources sources) {
        return tool(GET_I983_WORKFLOWS, "Authorized I-983 requests and signed I-983 workflow details, including "
                        + "requests whose form has not been uploaded yet, status, next step, review, versions and history. "
                        + "Free-text reasons and details are values Waypoint fills in. Optional person and page filters.",
                WaviToolArguments.Schema.of(pageSpec()), (actor, arguments, context) -> {
                    Set<String> permitted = scope(sources, actor);
                    List<DocumentRequestResponse> requests = nonNull(sources.documentRequests(actor)).stream()
                            .filter(request -> request.documentType() == com.waypoint.enums.RequestedDocumentType.I983
                                    && request.id() != null)
                            .filter(request -> permitted.contains(request.requestedForUserId())
                                    || permitted.contains(request.requestedByUserId()))
                            .filter(request -> context.person() == null
                                    || matches(context, request.requestedForUserId(), request.requestedForName())
                                    || matches(context, request.requestedByUserId(), request.requestedByName()))
                            .toList();
                    // A request whose I-983 form was not uploaded yet has no workflow detail (nothing to review or
                    // version) but is still an open I-983 request at its PREPARE step: counted and listed, not dropped.
                    List<DocumentRequestResponse> notStarted = requests.stream()
                            .filter(request -> request.originalDocumentId() == null).toList();
                    List<DocumentRequestResponse> started = requests.stream()
                            .filter(request -> request.originalDocumentId() != null).toList();
                    String header = i983Summary(actor, requests, notStarted.size());
                    StringBuilder text = new StringBuilder(header).append("\n");
                    if (!notStarted.isEmpty()) {
                        Map<String, String> visible = visible(sources, actor);
                        text.append("I-983 requests whose form has not been uploaded yet:\n");
                        for (DocumentRequestResponse request : notStarted) {
                            text.append("- I-983").append(field("about", who(actor, visible, request.requestedByUserId(), request.requestedByName())))
                                    .append(field("requested by", who(actor, visible, request.requestedByUserId(), request.requestedByName())))
                                    .append(field("assigned to", who(actor, visible, request.requestedForUserId(), request.requestedForName())))
                                    .append(field("status", request.status())).append(field("requested", day(request.requestedAt())))
                                    .append(field("due", request.requiredBy())).append(request.overdue() ? " (overdue)" : "")
                                    .append(documentNextStep(actor, visible, request)).append("\n");
                        }
                    }
                    requests = started;
                    int page = arguments.integer("page") == null ? 1 : arguments.integer("page");
                    // One workflow per page keeps a large history from silently pushing other workflows off the page.
                    int from = Math.min(page - 1, requests.size());
                    int to = Math.min(from + 1, requests.size());
                    text.append("Signed I-983 workflows with an uploaded form: ")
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
                    WaviToolResult value = result(text, pages(actor, MyHrConversationIntents.Page.DOCUMENT_REQUESTS),
                            requests.size() + notStarted.size(), shortened || from > 0 || to < requests.size(), false);
                    return withSummary(value, header);
                });
    }

    private static String i983Row(com.waypoint.dto.myhr.I983WorkflowResponse record) {
        DocumentRequestResponse request = record.request();
        StringBuilder row = new StringBuilder("- I-983")
                .append(field("about", request == null ? null
                        : WaviDataMinimizer.person(request.requestedByUserId(), request.requestedByName())))
                .append(field("assigned to", request == null ? null
                        : WaviDataMinimizer.person(request.requestedForUserId(), request.requestedForName())))
                .append(field("status", request == null ? null : request.status()))
                .append(field("submitted", record.submittedAt()))
                .append(field("reviewed by", record.reviewedByName()))
                .append(field("reviewed", record.reviewedAt()))
                .append(field("approved by", record.approvedByName()))
                .append(field("approved", record.approvedAt()))
                .append(privateField("return reason", record.returnReason()))
                .append(field("signed copy current", record.signedIsCurrent() ? "yes" : "no"))
                .append(field("review available", record.canReview() ? "yes" : "no"))
                .append(field("resubmission available", record.canResubmit() ? "yes" : "no"));
        for (var version : nonNull(record.versions())) {
            row.append(" | version ").append(version.version())
                    .append(field("kind", version.kind())).append(privateField("file", version.fileName()))
                    .append(field("uploaded by", version.uploadedByName())).append(field("uploaded", version.uploadedAt()))
                    .append(field("signatory", version.signatoryName())).append(field("signatory title", version.signatoryTitle()))
                    .append(field("signature date", version.signatureEffectiveDate())).append(field("signature pages", version.signaturePages()));
        }
        for (var event : nonNull(record.history())) {
            row.append(" | history").append(field("action", event.action())).append(field("by", event.actorName()))
                    .append(field("at", event.at())).append(field("from", event.fromStatus()))
                    .append(field("to", event.toStatus())).append(privateField("details", event.detail()));
        }
        return row.toString();
    }

    /** Notification categories Sonnet can search by: the type's own subject, from the notification type alone. */
    static final List<String> NOTIFICATION_CATEGORIES = List.of(ANY, "TIMESHEET", "PAYROLL", "DOCUMENT", "OFFER_LETTER",
            "PROFILE_CHANGE", "REPORTING", "ACCOUNT", "OTHER");

    /** The categories of a notification type (TIMESHEET, DOCUMENT, ...); a payroll timesheet action is both. */
    static Set<String> notificationCategories(com.waypoint.enums.NotificationType type) {
        if (type == null) return Set.of("OTHER");
        String name = type.name();
        Set<String> categories = new LinkedHashSet<>();
        if (name.contains("TIMESHEET")) categories.add("TIMESHEET");
        if (name.contains("PAYROLL")) categories.add("PAYROLL");
        if (name.startsWith("DOCUMENT_")) categories.add("DOCUMENT");
        if (name.startsWith("OFFER_LETTER")) categories.add("OFFER_LETTER");
        if (name.startsWith("PROFILE_CHANGE")) categories.add("PROFILE_CHANGE");
        if (name.startsWith("EMPLOYEE_ASSIGNED") || name.startsWith("EMPLOYEE_REASSIGNED")
                || name.startsWith("REPORTING_MANAGER")) categories.add("REPORTING");
        if (name.startsWith("ACCOUNT_")) categories.add("ACCOUNT");
        if (categories.isEmpty()) categories.add("OTHER");
        return categories;
    }

    /**
     * The notification service scopes both reads to the authenticated recipient. Content stays local: Sonnet chooses
     * the criteria (person, category, read state, period) and Java searches the private titles and messages, so a
     * contextual question ("which notifications mention this?") is answered without the text ever being sent.
     */
    private static WaviTool notifications(Sources sources) {
        return tool(GET_NOTIFICATIONS, "The signed-in user's recent notifications (latest 100) and unread count; "
                        + "title and message are values Waypoint fills in. To find ones about something, filter on the server: "
                        + "person (named in it), category, read, period.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("category", false, NOTIFICATION_CATEGORIES,
                                "ANY by default"),
                        WaviToolArguments.Spec.enumOf("read", false, List.of(ANY, "READ", "UNREAD"), "ANY by default"),
                        WaviToolArguments.Spec.dateRange("period", false, PAST_DAYS, 1, "yyyy-MM-dd/yyyy-MM-dd"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    List<com.waypoint.entity.Notification> items = nonNull(sources.notifications(actor));
                    long unread = sources.unreadNotificationCount(actor);
                    String category = choice(arguments, "category");
                    String read = choice(arguments, "read");
                    WaviToolArguments.DateRange period = arguments.dateRange("period");
                    WaviPersonHandles.Person person = context == null ? null : context.person();
                    String personName = person == null || person.name() == null || person.name().isBlank()
                            ? null : person.name().strip().toLowerCase(java.util.Locale.ROOT);
                    boolean filtered = category != null || read != null || period != null || person != null;
                    List<com.waypoint.entity.Notification> matching = items.stream()
                            .filter(item -> category == null || notificationCategories(item.getNotificationType()).contains(category))
                            .filter(item -> read == null || ("READ".equals(read) == Boolean.TRUE.equals(item.getIsRead())))
                            .filter(item -> period == null || (item.getCreatedAt() != null
                                    && within(item.getCreatedAt().toLocalDate(), period)))
                            .filter(item -> person == null || (personName != null && mentions(item, personName)))
                            .toList();
                    StringBuilder text = new StringBuilder("Your unread notifications: ").append(unread)
                            .append(". Recent notifications searched: ").append(items.size());
                    if (filtered) {
                        text.append("; matching the search").append(person == null ? "" : " (the person's name appears in "
                                + "the title or message)").append(": ").append(matching.size());
                    }
                    text.append(".\n");
                    if (person != null && personName == null) {
                        text.append("The person's name is not available to search, so no notification could be matched to them.\n");
                    }
                    boolean partial = appendRows(text, matching, item -> "- "
                            + "Notification" + field("category", String.join("/", notificationCategories(item.getNotificationType())))
                            + field("type", item.getNotificationType() == null ? null : item.getNotificationType().name())
                            + field("related record type", safeLabel(item.getRelatedEntityType()))
                            + privateField("title", item.getTitle())
                            + privateField("message", item.getMessage()) + field("created", item.getCreatedAt())
                            + field("read", Boolean.TRUE.equals(item.getIsRead()) ? "yes" : "no"), arguments);
                    if (items.size() >= 100) {
                        text.append("The service returns at most the latest 100 notifications; older items may exist and "
                                + "were not searched.\n");
                    }
                    return withSummary(result(text, List.of(), matching.size(), partial || items.size() >= 100, false),
                            notificationSummary(matching, unread));
                });
    }

    /** Whether a notification's own title or message names the person (searched here; the text never leaves). */
    private static boolean mentions(com.waypoint.entity.Notification item, String lowerName) {
        for (String text : new String[]{item.getTitle(), item.getMessage()}) {
            if (text != null && text.toLowerCase(java.util.Locale.ROOT).contains(lowerName)) return true;
        }
        return false;
    }

    // --- People ------------------------------------------------------------------------------------------------------

    private record PersonRow(String userId, String name, boolean you, String role, String jobTitle, String manager,
                             String status, LocalDate start, String employeeId, String workEmail, String personalEmail,
                             String phone, String address, String employmentType, String ownAccount,
                             boolean delegatedDirectory) {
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

    /** Reporting-history entries and direct reports shown on one person's row; the rest are counted, not dropped. */
    private static final int DETAIL_ITEMS = 10;

    /**
     * The rest of the Employees page's detail record for the person asked about (EmployeeManagementService#getDetail,
     * authorized there): since when and by whom the current reporting line was assigned, the reporting history, their
     * own direct reports and when the account was created. People are named as everywhere else (see who()).
     */
    private static String employeeDetail(VerifiedMyHrActor actor, com.waypoint.dto.myhr.EmployeeDetailResponse detail,
                                         Map<String, String> visible) {
        StringBuilder out = new StringBuilder();
        var manager = detail.reportingManager();
        if (manager != null) {
            out.append(field("reporting since", manager.effectiveFrom()));
            if (manager.assignedByName() != null && !manager.assignedByName().isBlank()) {
                out.append(" | reporting line assigned by ").append(who(actor, visible, null, manager.assignedByName()));
            }
        }
        List<com.waypoint.dto.myhr.ReportingAssignmentHistoryItem> history = nonNull(detail.reportingHistory());
        if (!history.isEmpty()) {
            out.append(" | reporting history (").append(history.size()).append("): ");
            List<String> entries = new ArrayList<>();
            for (var item : history.subList(0, Math.min(history.size(), DETAIL_ITEMS))) {
                entries.add((item.managerName() == null || item.managerName().isBlank() ? "manager not recorded"
                        : who(actor, visible, null, item.managerName()))
                        + (item.effectiveFrom() == null ? "" : " from " + item.effectiveFrom())
                        + (item.effectiveTo() == null ? "" : " to " + item.effectiveTo())
                        + (item.active() ? " (current)" : ""));
            }
            out.append(String.join("; ", entries));
            if (history.size() > DETAIL_ITEMS) out.append("; ").append(history.size() - DETAIL_ITEMS).append(" earlier not shown");
        }
        List<com.waypoint.dto.myhr.EmployeeDirectReportItem> reports = nonNull(detail.directReports());
        out.append(" | their direct reports: ").append(reports.size());
        if (!reports.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (var report : reports.subList(0, Math.min(reports.size(), DETAIL_ITEMS))) {
                names.add(who(actor, visible, report.userId(), report.name())
                        + (report.accountStatus() == null ? "" : " (" + label(report.accountStatus()) + ")"));
            }
            out.append(" (").append(String.join(", ", names))
                    .append(reports.size() > DETAIL_ITEMS ? ", " + (reports.size() - DETAIL_ITEMS) + " more" : "").append(')');
        }
        if (detail.createdAt() != null) out.append(field("account created", detail.createdAt().toLocalDate()));
        return out.toString();
    }

    private static WaviTool people(Sources sources) {
        return tool(GET_PEOPLE, "The people the user can see and their work facts. Employee: themselves, "
                        + "their reporting manager's name and role, and anyone granted through Delegated Access directory view. HR: "
                        + "themselves, their direct reports, and anyone granted through Delegated Access directory view. "
                        + "Company Admin: everyone in the organization. The user's own row, marked (you), is their My Profile "
                        + "(+ direct reports for HR/Admin): use it for questions about themselves. Standard rows "
                        + "include role, job title, employment type, "
                        + "reporting manager, account status, start date, employee ID, work e-mail and personal e-mail; "
                        + "delegated directory rows carry employee ID, name, job title and work e-mail only. The user's own "
                        + "row also has their phone, address, sign-in e-mail, login ID and organization (identifiers, contact "
                        + "details and the organization as placeholders Waypoint fills in). HR and Company Admin: with person "
                        + "set, that person's row is their full Employees page record - also phone and address (values "
                        + "Waypoint fills in), since when and by whom their reporting line was assigned, their reporting "
                        + "history, their own direct reports and when their account was created. A field missing from a row is not "
                        + "recorded or not part of delegated directory access; the reporting manager is always stated on the "
                        + "user's own row (a name, assigned with no name recorded, or none assigned). Rows marked 'possible "
                        + "name match' are candidates based on the question, not confirmed identities. Ask the user to "
                        + "distinguish candidates when the name is incomplete, approximate or ambiguous before attributing "
                        + "records. Optional filters: person, kind (role), status, joined (start-date range), "
                        + "groupBy (NONE, ROLE, STATUS, EMPLOYMENT_TYPE, MANAGER, DESIGNATION — server computes complete "
                        + "counts across all matching people), page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("kind", false, withAny(UserRole.values()), "The person's role; ANY by default"),
                        WaviToolArguments.Spec.enumOf("status", false, withAny(AccountStatus.values()), "Account status; ANY by default"),
                        WaviToolArguments.Spec.dateRange("joined", false, PAST_DAYS * 5, FUTURE_DAYS,
                                "Start dates from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        WaviToolArguments.Spec.enumOf("groupBy", false,
                                List.of("NONE", "ROLE", "STATUS", "EMPLOYMENT_TYPE", "MANAGER", "DESIGNATION"),
                                "Optional server-side grouping over all matching people; NONE by default"),
                        WaviToolArguments.Spec.enumOf("reportsTo", false, List.of(ANY, "ME"),
                                "ME: only the user's current direct reports"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    List<PersonRow> rows = new ArrayList<>();
                    Set<String> seenUserIds = new LinkedHashSet<>();
                    MyHrOwnProfileResponse self = quietlyOne(() -> sources.ownProfile(actor));
                    String ownManager = self == null || self.reportingManager() == null ? null : self.reportingManager().name();
                    if (ownManager != null && ownManager.isBlank()) ownManager = null;
                    // The manager is the account on the user's own profile: a reference by that account, never a name
                    // that another person with the same name could take.
                    String ownManagerUserId = self == null || self.reportingManager() == null ? null : self.reportingManager().userId();
                    if (ownManager != null) ownManager = WaviDataMinimizer.person(ownManagerUserId, ownManager);
                    // The own row states the reporting line explicitly: a named manager, a manager assigned whose name
                    // is not on record, or none assigned. A missing field must never be read as "none". A named manager
                    // reads as My Profile shows it, "Name (Role)", so who reviews the user's requests is never guessed.
                    String ownManagerFact = self == null ? null : self.reportingManager() == null ? "none assigned"
                            : ownManager != null ? asOnMyProfile(ownManager, self.reportingManager().roleLabel())
                            : assignedWithoutName(self.reportingManager().roleLabel());
                    // HR and Company Admin: the Employees page's list and its reporting assignments, read once for the
                    // user's own row (their direct reports) and for everyone else's rows.
                    List<EmployeeSummaryResponse> listed = reviewer(actor) ? nonNull(sources.people(actor)) : List.of();
                    Map<String, String> managerIds = reviewer(actor) ? managerIdsOrNull(sources, actor) : null;
                    if (self != null) {
                        String ownName = quietlyOne(() -> sources.ownName(actor, self));
                        String ownWorkEmail = quietlyOne(() -> sources.ownWorkEmail(actor));
                        rows.add(new PersonRow(actor.userId(), ownName == null ? "(no name recorded)" : ownName, true,
                                label(actor.role()), self.designation(), ownManagerFact, label(self.accountStatus()),
                                self.startDate(), self.employeeId(), ownWorkEmail, self.personalEmail(), self.phoneNumber(),
                                address(self), label(self.employmentType()),
                                ownAccount(actor, self) + (reviewer(actor) ? ownDirectReports(actor, listed, managerIds) : ""),
                                false));
                        seenUserIds.add(actor.userId());
                    }
                    String managerLine = null;
                    if (reviewer(actor)) {
                        Map<String, String> listedNames = new LinkedHashMap<>();
                        for (EmployeeSummaryResponse person : listed) {
                            if (person.userId() != null) listedNames.put(person.userId(), person.name());
                        }
                        Map<String, String> assignments = managerIds == null ? Map.of() : managerIds;
                        // A Company Admin reads every assignment in the organization, so each HR person's direct
                        // reports are counted on their row: a list row never leaves "has no direct reports" to be
                        // inferred from a missing field.
                        Map<String, Integer> reportCounts = new HashMap<>();
                        if (actor.role() == UserRole.COMPANY_ADMIN && managerIds != null) {
                            assignments.values().forEach(managerId -> reportCounts.merge(managerId, 1, Integer::sum));
                        }
                        for (EmployeeSummaryResponse person : listed) {
                            if (actor.userId().equals(person.userId())) continue;
                            if (person.userId() != null) seenUserIds.add(person.userId());
                            String manager = managerReference(actor, assignments.get(person.userId()),
                                    person.reportingManagerName(), listedNames);
                            // The person asked about: the Employees page's detail record (EmployeeManagementService
                            // #getDetail, authorized there) adds their phone and address as values Waypoint fills in.
                            com.waypoint.dto.myhr.EmployeeDetailResponse detail = context != null && context.person() != null
                                    && person.userId() != null && person.userId().equals(context.person().userId())
                                    ? quietlyOne(() -> sources.employeeDetail(actor, person.userId())) : null;
                            String address = detail == null ? null : java.util.stream.Stream.of(detail.streetAddress(),
                                            detail.city(), detail.state(), detail.zipCode())
                                    .filter(part -> part != null && !part.isBlank())
                                    .collect(java.util.stream.Collectors.joining(", "));
                            rows.add(new PersonRow(person.userId(), person.name(), false, person.personType(),
                                    person.designation(), manager, label(person.accountStatus()),
                                    person.startDate(), person.employeeId(), person.workEmail(), person.personalEmail(),
                                    detail == null ? null : detail.phoneNumber(),
                                    address == null || address.isEmpty() ? null : address,
                                    label(person.employmentType()), detail != null ? employeeDetail(actor, detail, listedNames)
                                            : actor.role() == UserRole.COMPANY_ADMIN && managerIds != null
                                            && ("HR".equals(person.personType()) || reportCounts.containsKey(person.userId()))
                                            ? " | their direct reports: " + reportCounts.getOrDefault(person.userId(), 0) : "",
                                    false));
                        }
                    } else if (ownManager != null) {
                        managerLine = "- " + asOnMyProfile(ownManager, self.reportingManager().roleLabel())
                                + " | your reporting manager (an Employee sees only the name and role, not their records)";
                    } else if (self != null && self.reportingManager() != null) {
                        managerLine = "- your reporting manager: " + assignedWithoutName(self.reportingManager().roleLabel());
                    }
                    boolean hasDelegatedDirectory = false;
                    for (var entry : nonNull(sources.delegatedDirectory(actor))) {
                        if (entry.userId() != null && seenUserIds.contains(entry.userId())) continue;
                        if (entry.userId() != null) seenUserIds.add(entry.userId());
                        hasDelegatedDirectory = true;
                        rows.add(new PersonRow(entry.userId(), entry.name(), false, null, entry.designation(), null,
                                null, null, entry.employeeId(), entry.workEmail(), null, null, null, null, "", true));
                    }
                    final String manager = ownManager;
                    boolean managerAlreadyListed = ownManagerUserId != null && seenUserIds.contains(ownManagerUserId);
                    String kind = choice(arguments, "kind");
                    String status = choice(arguments, "status");
                    Set<String> team = team(sources, actor, arguments);
                    String groupBy = arguments.text("groupBy");
                    WaviToolArguments.DateRange joined = arguments.dateRange("joined");
                    boolean restrictedFieldFiltered = kind != null || status != null || joined != null;
                    long delegatedRestrictedExcluded = restrictedFieldFiltered
                            ? rows.stream()
                                    .filter(PersonRow::delegatedDirectory)
                                    .filter(row -> matches(context, row.userId(), row.name()))
                                    .count()
                            : 0;
                    List<PersonRow> anyStatus = rows.stream()
                            .filter(row -> matches(context, row.userId(), row.name()))
                            .filter(row -> kind == null || kind.equalsIgnoreCase(row.role()))
                            .filter(row -> joined == null || within(row.start(), joined))
                            .filter(row -> reportsToUser(arguments, row.userId(), team))
                            .toList();
                    List<PersonRow> matching = anyStatus.stream()
                            .filter(row -> status == null || status.equalsIgnoreCase(row.status()))
                            .toList();
                    // The reporting manager an Employee sees by name only: shown (and counted) when the question is
                    // about everyone the user can see, or about that manager (unless already listed via delegated directory).
                    // By account where the profile names one; a name is compared only when no account is on record.
                    boolean managerAsked = context.person() == null || (ownManagerUserId != null
                            ? ownManagerUserId.equals(context.person().userId())
                            : context.person().name() != null && manager != null
                                    && context.person().name().strip().equalsIgnoreCase(WaviDataMinimizer.named(manager).strip()));
                    boolean showManager = managerLine != null && !managerAlreadyListed && managerAsked
                            && kind == null && status == null && joined == null;
                    int total = matching.size() + (showManager ? 1 : 0);
                    StringBuilder text = new StringBuilder("People you can see in Waypoint that match: ")
                            .append(total).append(counts(matching, row -> directoryField(row, row.role()), "by role"))
                            .append(counts(matching, row -> directoryField(row, row.status()), "by status"))
                            .append(counts(matching, row -> directoryField(row, recorded(row.employmentType())), "by employment type"))
                            .append(hasDelegatedDirectory
                                    ? " (including delegated directory access)"
                                    : " (the Employees page's list, plus you)");
                    // The same count without the signed-in user: the figure for "my team", "my employees" or "the
                    // people I manage", stated by the server so it is never an unsupported subtraction.
                    long others = matching.stream().filter(row -> !row.you()).count() + (showManager ? 1 : 0);
                    if (others != total) {
                        text.append("; not counting you: ").append(others)
                                .append(counts(matching.stream().filter(row -> !row.you()).toList(),
                                        row -> directoryField(row, row.status()), "by status"));
                    }
                    text.append(".\n");
                    // People whose status the user may not see are covered by the restricted fields note instead.
                    text.append(leftOut(matching, anyStatus.stream().filter(row -> !row.delegatedDirectory()).toList(),
                            PersonRow::status, "status", "people"));
                    if (delegatedRestrictedExcluded > 0) {
                        text.append("Restricted fields note: ").append(delegatedRestrictedExcluded)
                                .append(delegatedRestrictedExcluded == 1 ? " additional person" : " additional people")
                                .append(" visible only through delegated directory access do not include role, account status, "
                                        + "employment type, start date or reporting manager in delegated directory view, so "
                                        + "they cannot be confirmed or excluded by this filter (this is a field restriction, "
                                        + "not a negative result).\n");
                    }
                    if (groupBy != null && !"NONE".equals(groupBy) && !matching.isEmpty()) {
                        text.append(groupedCounts(matching, switch (groupBy) {
                            case "ROLE" -> row -> directoryField(row, recorded(row.role()));
                            case "STATUS" -> row -> directoryField(row, recorded(row.status()));
                            case "EMPLOYMENT_TYPE" -> row -> directoryField(row, recorded(row.employmentType()));
                            case "MANAGER" -> row -> directoryField(row, recorded(row.manager()));
                            case "DESIGNATION" -> row -> recorded(row.jobTitle());
                            default -> row -> directoryField(row, recorded(row.role()));
                        }, groupBy.toLowerCase(java.util.Locale.ROOT).replace('_', ' ')));
                    }
                    if (self == null) text.append("Your own profile could not be read right now, so your own row is missing.\n");
                    if (total == 0) {
                        text.append(delegatedRestrictedExcluded > 0
                                ? "No full-profile person matches these filters; see the restricted fields note above for delegated directory entries.\n"
                                : context.person() != null
                                ? "That person is not among the people you are permitted to see with these filters.\n"
                                : "No one you are permitted to see matches these filters.\n");
                    }
                    // Which of them the user's own question names, as typed (also lowercase or misspelled). They are
                    // listed first, so a long list that is cut short never loses the person the question is about.
                    Named naming = context.person() == null ? namedInQuestion(context.message(), matching) : Named.NONE;
                    Set<PersonRow> named = naming.rows();
                    List<PersonRow> ordered = new ArrayList<>(named);
                    matching.stream().filter(row -> !named.contains(row)).forEach(ordered::add);
                    // One person the question certainly names (a full name, or a name part as written), read from the
                    // whole list: their row carries the same detail record a person-filtered read gets
                    // (EmployeeManagementService#getDetail, authorized there). A word only one slip from a name is a
                    // possible match: it is listed first and marked, and nothing more about the person is read.
                    PersonRow namedRow = naming.certain() && named.size() == 1 ? named.iterator().next() : null;
                    String namedDetail = "";
                    if (namedRow != null && reviewer(actor) && !namedRow.you() && !namedRow.delegatedDirectory()
                            && namedRow.userId() != null && namedRow.ownAccount().isEmpty()) {
                        var detail = section(() -> sources.employeeDetail(actor, namedRow.userId()));
                        if (detail != null) {
                            Map<String, String> names = new LinkedHashMap<>();
                            for (PersonRow row : rows) if (row.userId() != null && !row.you()) names.put(row.userId(), row.name());
                            String address = java.util.stream.Stream.of(detail.streetAddress(), detail.city(), detail.state(),
                                    detail.zipCode()).filter(part -> part != null && !part.isBlank())
                                    .collect(java.util.stream.Collectors.joining(", "));
                            namedDetail = privateField("phone", detail.phoneNumber())
                                    + privateField("address", address.isEmpty() ? null : address)
                                    + employeeDetail(actor, detail, names);
                        }
                    }
                    final String namedExtra = namedDetail;
                    List<WaviToolResult.Row> typedPeople = new ArrayList<>();
                    if (showManager) {
                        text.append(managerLine).append('\n');
                        typedPeople.add(row(manager, null, null, null));
                    }
                    boolean partial = appendRows(text, ordered, row -> "- " + (row.you() ? row.name() + " (you)"
                                    : WaviDataMinimizer.person(row.userId(), row.name()))
                            + (named.contains(row) ? " | possible name match" : "")
                            + field("role", row.role()) + field("job title", row.jobTitle())
                            + field("employment type", row.employmentType())
                            + field("reporting manager", row.manager()) + field("status", row.status())
                            + field("start date", row.start()) + privateField("employee ID", row.employeeId())
                            + privateField("work email", row.workEmail())
                            + privateField("personal email", row.personalEmail()) + privateField("phone", row.phone())
                            + privateField("address", row.address()) + row.ownAccount()
                            + (row == namedRow ? namedExtra : "")
                            + (row.delegatedDirectory()
                                    ? " | access: delegated directory view (role, status, employment type, start date and manager are not included in delegated directory view)"
                                    : ""),
                            row -> row(row.you() ? row.name() + " (you)" : WaviDataMinimizer.person(row.userId(), row.name()),
                                    row.status(), null, null, "start date", row.start()),
                            typedPeople, arguments);
                    List<String> pageKeys = new ArrayList<>(pages(actor, MyHrConversationIntents.Page.EMPLOYEES));
                    if (hasDelegatedDirectory) {
                        pageKeys.addAll(pages(actor, MyHrConversationIntents.Page.DELEGATED_ACCESS));
                    }
                    return result(text, pageKeys, total, partial, self == null, typedPeople);
                });
    }

    private static String directoryField(PersonRow row, String value) {
        return row.delegatedDirectory() ? "NOT_INCLUDED_IN_DELEGATED_DIRECTORY" : value;
    }

    /** The people a message names, and whether it names them for certain (a full name or a name part as written). */
    private record Named(Set<PersonRow> rows, boolean certain) {
        static final Named NONE = new Named(Set.of(), false);
    }

    /**
     * The people the user's own message names: a full name, else a first or last name, else one typing slip away from
     * one (see MyHrChatService.oneSlipApart). Compared only with people the user may already see. An ordinary word
     * that is also a name part ("grace", "will", "test") names someone only when written with its capital, as a name
     * is; an ordinary word is never a misspelt name ("employees" is not "Employee").
     */
    private static Named namedInQuestion(String message, List<PersonRow> rows) {
        if (message == null || message.isBlank()) return Named.NONE;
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
                boolean ordinary = WaviPersonHandles.ORDINARY_WORDS.contains(piece);
                if (piece.length() >= 3 && text.contains(" " + piece + " ") && (!ordinary || capitalised(message, piece))) {
                    part.add(row);
                }
                if (ordinary) continue;
                for (String word : words) {
                    if (!WaviPersonHandles.ORDINARY_WORDS.contains(word) && MyHrChatService.oneSlipApart(word, piece)) near.add(row);
                }
            }
        }
        return !full.isEmpty() ? new Named(full, true) : !part.isEmpty() ? new Named(part, true) : new Named(near, false);
    }

    /** Whether the message writes this word with a capital first letter, as a name ("Grace", not "grace period"). */
    private static boolean capitalised(String message, String word) {
        String written = Character.toUpperCase(word.charAt(0)) + word.substring(1);
        return java.util.regex.Pattern.compile("(?<![\\p{L}])" + java.util.regex.Pattern.quote(written) + "(?![\\p{L}])")
                .matcher(message).find();
    }

    // --- Timesheets --------------------------------------------------------------------------------------------------

    private static WaviTool timesheets(Sources sources) {
        return tool(GET_TIMESHEETS, "Timesheet records the user can see: their own, HR's direct reports', Company Admin's "
                        + "organization submitted ones, and any timesheets granted through Delegated Access (distinguishing "
                        + "view-only vs review authority). Each record: person, work period, status, total hours, submitted "
                        + "and reviewed dates, reviewer, review comment, change reason, and whether it is awaiting the user's "
                        + "review; detail DAILY adds the hours entered per day. Hours Overview applies Waypoint's overlap "
                        + "and rejected-entry rules (drafts excluded); rejected hours are given as recorded. Optional "
                        + "filters: person, period (yyyy-MM-dd/yyyy-MM-dd: timesheets whose period starts in it, as the "
                        + "Timesheets page filter; hours count the days inside it), week (a date: its Monday-Sunday "
                        + "timesheet week; for dates the user states, as from Dec 1, use period), status (OPEN = still in "
                        + "progress: submitted and awaiting "
                        + "review, a draft, or a rejection not yet resubmitted), "
                        + WAITING_ON_TEXT + ", groupBy (complete counts and hours over all matching records), output (RECORDS lists the records; AGGREGATE gives "
                        + "only the server's totals, averages, groups, ranking and comparison over every matching record - use it "
                        + "for totals, averages, rankings, comparisons and 'who logged most/least'), rank with limit, compareTo, page. "
                        + "Use it for any timesheet or hours question.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.dateRange("period", false, PAST_DAYS, FUTURE_DAYS,
                                "Work dates from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        WaviToolArguments.Spec.date("week", false, PAST_DAYS, FUTURE_DAYS,
                                "Any date: its Monday-Sunday week replaces period"),
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(TimesheetStatus.values()),
                                "ANY by default; OPEN for every timesheet still in progress"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.enumOf("detail", false, List.of("SUMMARY", "DAILY"),
                                "SUMMARY (default) or DAILY for the hours entered per day"),
                        WaviToolArguments.Spec.enumOf("groupBy", false,
                                List.of("NONE", "PERSON", "STATUS", "MONTH", "WEEK", "MANAGER"),
                                "Server-side grouping over all matching timesheets"),
                        WaviToolArguments.Spec.enumOf("reportsTo", false, List.of(ANY, "ME"),
                                "ME: only the user's current direct reports"),
                        WaviToolArguments.Spec.enumOf("output", false, List.of("RECORDS", "AGGREGATE"),
                                "RECORDS (default) lists records; AGGREGATE returns only server-computed aggregates"),
                        WaviToolArguments.Spec.enumOf("rank", false, List.of("NONE", "TOP", "BOTTOM"),
                                "Rank people by Hours Overview, computed over every matching person"),
                        WaviToolArguments.Spec.integer("limit", false, 1, 50, "How many ranked people to show, 5 by default"),
                        WaviToolArguments.Spec.dateRange("compareTo", false, PAST_DAYS, FUTURE_DAYS,
                                "A second period yyyy-MM-dd/yyyy-MM-dd to compare with period, for the same people"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    boolean weekAsked = arguments.date("week") != null;
                    WaviToolArguments.DateRange period = weekAsked ? weekOf(arguments.date("week")) : arguments.dateRange("period");
                    String status = choice(arguments, "status");
                    boolean daily = "DAILY".equals(arguments.text("detail"));
                    Set<String> team = team(sources, actor, arguments);
                    String waitingOn = choice(arguments, WAITING_ON);
                    String groupBy = arguments.text("groupBy");
                    boolean aggregate = "AGGREGATE".equals(arguments.text("output"));
                    String rank = "TOP".equals(arguments.text("rank")) || "BOTTOM".equals(arguments.text("rank"))
                            ? arguments.text("rank") : null;
                    int limit = arguments.integer("limit") == null ? 5 : arguments.integer("limit");
                    WaviToolArguments.DateRange compareTo = arguments.dateRange("compareTo");
                    // The Timesheets page's own list (TimesheetService.listForUser, authorized there) and the approve/
                    // reject rule (WavyRecordReader.reviewableSubmittedIds): no second, chatbot-side filter, so Wavy
                    // shows what the page shows. Sources without the shared rule keep the earlier scope reading.
                    Set<String> reviewable = sources.reviewableTimesheetIds(actor);
                    Set<String> scope = reviewable == null ? scope(sources, actor) : null;
                    Set<String> directReports = new LinkedHashSet<>(scope == null ? Set.of() : scope);
                    directReports.remove(actor.userId());
                    List<TimesheetResponse> visibleSheets = new ArrayList<>();
                    Set<String> roleSheetIds = new LinkedHashSet<>();
                    for (TimesheetResponse sheet : nonNull(sources.timesheets(actor))) {
                        if (scope == null || scope.contains(sheet.employeeUserId())) {
                            visibleSheets.add(sheet);
                            if (sheet.id() != null) roleSheetIds.add(sheet.id());
                        }
                    }
                    Set<String> delegatedReviewable = new LinkedHashSet<>();
                    Set<String> delegatedOnly = new LinkedHashSet<>();
                    for (var item : nonNull(sources.delegatedTimesheets(actor))) {
                        if (item == null || item.timesheet() == null) continue;
                        TimesheetResponse sheet = item.timesheet();
                        if (sheet.id() == null || !roleSheetIds.contains(sheet.id())) {
                            visibleSheets.add(sheet);
                            if (sheet.id() != null) {
                                roleSheetIds.add(sheet.id());
                                delegatedOnly.add(sheet.id());
                            }
                        }
                        if (item.canReview() && sheet.id() != null) {
                            delegatedReviewable.add(sheet.id());
                        }
                    }
                    java.util.function.Function<TimesheetResponse, Waiter> waiter = reviewable != null
                            ? sheet -> reviewWaiter(actor, sheet, visibleSheets, reviewable)
                            : sheet -> timesheetWaiter(actor, sheet, visibleSheets, directReports, delegatedReviewable);
                    java.util.function.Predicate<TimesheetResponse> selected = sheet ->
                            matches(context, sheet.employeeUserId(), sheet.employeeName())
                            && reportsToUser(arguments, sheet.employeeUserId(), team)
                            && (status == null || (OPEN.equals(status) ? openTimesheet(sheet, visibleSheets)
                                    : sheet.status() != null && status.equals(sheet.status().name())))
                            && waitingOn(waitingOn, waiter.apply(sheet));
                    Comparator<TimesheetResponse> newestFirst = Comparator.comparing(TimesheetResponse::periodStartDate,
                            Comparator.nullsLast(Comparator.<LocalDate>reverseOrder()));
                    List<TimesheetResponse> matching = visibleSheets.stream()
                            .filter(selected)
                            .filter(sheet -> startsIn(sheet, period))
                            .sorted(newestFirst)
                            .toList();
                    List<TimesheetResponse> earlier = period == null ? List.of() : visibleSheets.stream()
                            .filter(selected)
                            .filter(sheet -> !startsIn(sheet, period)
                                    && overlaps(sheet.periodStartDate(), sheet.periodEndDate(), period))
                            .sorted(newestFirst)
                            .toList();
                    boolean anyRecords = !matching.isEmpty() || !earlier.isEmpty();
                    // The Timesheets page shows a reviewer's own timesheets apart from the team's (a Company Admin's
                    // list is the organization's): the split is stated so a count is never compared with the wrong list.
                    long own = matching.stream().filter(sheet -> actor.userId().equals(sheet.employeeUserId())).count();
                    StringBuilder text = new StringBuilder("Timesheets you can see that match: ").append(matching.size())
                            .append(counts(matching, sheet -> sheet.status() == null ? null : sheet.status().name(), "by status"))
                            .append(".\n")
                            .append(actor.role() == UserRole.COMPANY_ADMIN || own == 0 || own == matching.size() ? ""
                                    : "Of these, " + own + (own == 1 ? " is" : " are") + " your own and "
                                    + (matching.size() - own) + (matching.size() - own == 1 ? " is" : " are") + " other "
                                    + "people's (the Timesheets page's team list shows the other people's; yours are under "
                                    + "your own timesheets).\n")
                            // Listed timesheets that run past the period's end: counted here over all of them, so a
                            // page of rows is never taken for the whole.
                            .append(pastEnd(matching, period))
                            .append(earlier.isEmpty() ? "" : "Also overlapping the period: " + earlier.size()
                                    + (earlier.size() == 1 ? " timesheet that started" : " timesheets that started") + " before "
                                    + period.from() + " (the Timesheets page lists a timesheet only in the range its period "
                                    + "starts in, so they are not in the count above); their days inside the period count "
                                    + "in Hours Overview below.\n")
                            // Aggregate output: the per-person status breakdown is replaced by the aggregates below.
                            .append(aggregate ? "" : breakdown(matching, waiter,
                                    TimesheetResponse::employeeUserId,
                                    sheet -> actor.userId().equals(sheet.employeeUserId()) ? "you"
                                            : WaviDataMinimizer.person(sheet.employeeUserId(),
                                                    sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName()),
                                    sheet -> sheet.status() == null ? null : sheet.status().name(),
                                    "Timesheets per person, by status"));
                    text.append(population(actor, context, team, !delegatedOnly.isEmpty(), status, waitingOn, period, matching));
                    text.append(reviewable != null ? reviewAuthority(actor, matching, reviewable, delegatedOnly, true)
                            : reviewAuthority(actor, matching, directReports, delegatedReviewable, delegatedOnly));
                    text.append(assignedShare(actor, matching.stream().filter(sheet -> sheet.status() == TimesheetStatus.SUBMITTED
                            && waiter.apply(sheet) == Waiter.ME).map(TimesheetResponse::reportingManagerUserId).toList()));
                    // Use the existing Hours Overview consolidation, separately for each authorized person.
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    Map<String, BigDecimal> hours = new LinkedHashMap<>();
                    Map<String, Integer> sheets = new LinkedHashMap<>();
                    Map<String, String> names = new LinkedHashMap<>();
                    Map<String, List<TimesheetResponse>> byPerson = new LinkedHashMap<>();
                    Set<String> incompletePeople = new LinkedHashSet<>();
                    TimesheetStatus measured = measuredStatus(status);
                    for (TimesheetResponse sheet : matching) {
                        String id = sheet.employeeUserId();
                        names.putIfAbsent(id, WaviDataMinimizer.person(id, sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName()));
                        sheets.merge(id, 1, Integer::sum);
                    }
                    // Hours Overview covers every selected person with a day inside the period, including days of a
                    // timesheet that started before it; so do rejected hours, which are the hours of rejected
                    // timesheets on days inside the period, like every other status.
                    for (TimesheetResponse sheet : earlier) {
                        if (measured == TimesheetStatus.REJECTED && rejectedHoursIn(sheet, period).signum() == 0) continue;
                        names.putIfAbsent(sheet.employeeUserId(), WaviDataMinimizer.person(sheet.employeeUserId(),
                                sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName()));
                    }
                    // Rejected hours per person on days inside the period (no period: each rejected timesheet's total),
                    // over every rejected timesheet with such a day; and, for reference, the rejected timesheets the
                    // Timesheets page lists for the period (those starting in it), each with its own total.
                    Map<String, BigDecimal> recordedRejected = new LinkedHashMap<>();
                    for (TimesheetResponse sheet : period == null ? matching
                            : java.util.stream.Stream.concat(matching.stream(), earlier.stream()).toList()) {
                        if (sheet.status() == TimesheetStatus.REJECTED && rejectedHoursIn(sheet, period).signum() > 0) {
                            recordedRejected.merge(sheet.employeeUserId(), rejectedHoursIn(sheet, period), BigDecimal::add);
                        }
                    }
                    LocalDate from = period == null ? matching.stream().map(TimesheetResponse::periodStartDate)
                            .filter(java.util.Objects::nonNull).min(LocalDate::compareTo).orElse(null) : period.from();
                    LocalDate to = period == null ? matching.stream().map(TimesheetResponse::periodEndDate)
                            .filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null) : period.to();
                    boolean rangeInvalid = anyRecords && (from == null || to == null || from.isAfter(to));
                    // Hours Overview is a per-person view over ALL of that person's records, as the Timesheets page
                    // consolidates them: a status or waiting-on filter chooses whose hours and which rows are listed, but
                    // a day is still decided by the person's latest submission for it. Recomputing over filtered records
                    // only would count superseded entries (an approved day later corrected) that the page never shows.
                    if (!rangeInvalid && from != null && to != null) {
                        LocalDate start = from;
                        LocalDate end = to;
                        for (TimesheetResponse sheet : visibleSheets) {
                            if (!names.containsKey(sheet.employeeUserId())
                                    || !overlaps(sheet.periodStartDate(), sheet.periodEndDate(),
                                    new WaviToolArguments.DateRange(start, end))) continue;
                            byPerson.computeIfAbsent(sheet.employeeUserId(), ignored -> new ArrayList<>()).add(sheet);
                            if (sheet.status() != TimesheetStatus.DRAFT && (sheet.entries() == null || sheet.entries().isEmpty()
                                    || sheet.entries().stream().anyMatch(entry -> entry == null || entry.workDate() == null
                                    || entry.hoursWorked() == null))) {
                                incompletePeople.add(sheet.employeeUserId());
                            }
                        }
                    }
                    BigDecimal all = BigDecimal.ZERO;
                    Map<TimesheetStatus, BigDecimal> allByStatus = new java.util.EnumMap<>(TimesheetStatus.class);
                    Map<String, Map<TimesheetStatus, BigDecimal>> personByStatus = new LinkedHashMap<>();
                    Map<String, TimesheetEffectiveHours.Result> personViews = new LinkedHashMap<>();
                    int overlappingDays = 0;
                    // The measure every figure of this result uses: with a status filter, the hours whose effective
                    // entry (Hours Overview rule) has that status - for REJECTED, the hours recorded on the rejected
                    // timesheets, which Hours Overview never counts; otherwise all of them. One measure for the headline,
                    // statistics, ranking, per-person lines and comparison, so no two figures answer different questions.
                    BigDecimal allStatuses = BigDecimal.ZERO;
                    if (!rangeInvalid && from != null && to != null) {
                        for (var entry : byPerson.entrySet()) {
                            if (incompletePeople.contains(entry.getKey())) continue;
                            TimesheetEffectiveHours.Result view = TimesheetEffectiveHours.computeViewHours(entry.getValue(), from, to);
                            personViews.put(entry.getKey(), view);
                            BigDecimal value = measured == TimesheetStatus.REJECTED
                                    ? recordedRejected.getOrDefault(entry.getKey(), BigDecimal.ZERO) : measure(view, measured);
                            hours.put(entry.getKey(), value);
                            personByStatus.put(entry.getKey(), view.byStatus());
                            view.byStatus().forEach((key, v) -> allByStatus.merge(key, v, BigDecimal::add));
                            overlappingDays += view.overlappingDays();
                            all = all.add(value);
                            allStatuses = allStatuses.add(view.total());
                        }
                    }
                    // What each record supplies to Hours Overview, by the same rule as the totals above: every day is
                    // decided by one record, so these parts add up to each person's Hours Overview exactly. A record whose
                    // days a later submission decides (a correction or resubmission), a rejected one, or a draft supplies
                    // less than its own total, and adding record totals would count those days twice or count rejected
                    // hours. Each listed record states its part; no answer needs to add record totals.
                    Map<TimesheetResponse, BigDecimal> counted = new java.util.IdentityHashMap<>();
                    if (!rangeInvalid && from != null && to != null) {
                        for (var entry : byPerson.entrySet()) {
                            if (incompletePeople.contains(entry.getKey())) continue;
                            counted.putAll(TimesheetEffectiveHours.viewContributions(entry.getValue(), from, to));
                        }
                    }
                    boolean allHoursIncomplete = rangeInvalid || (anyRecords && !incompletePeople.isEmpty() && hours.isEmpty());
                    // Hours groups (person, week, month, manager) cover everyone with days in the period, also when all
                    // of those days come from timesheets that started before it ("Dec 1-6" with weekly timesheets that
                    // start on Nov 30); a count of listed timesheets by status needs listed timesheets.
                    if (groupBy != null && !"NONE".equals(groupBy) && (!matching.isEmpty()
                            || (!"STATUS".equals(groupBy) && anyRecords && !allHoursIncomplete))) {
                        text.append(groupedTimesheets(matching, byPerson, hours, personByStatus, allByStatus,
                                incompletePeople, from, to, groupBy, actor, names, personViews, measured));
                    }
                    if (allHoursIncomplete) {
                        text.append("Hours Overview cannot be calculated completely from the available daily entries.\n");
                    } else if (anyRecords) {
                        if (measured == TimesheetStatus.REJECTED) {
                            text.append("REJECTED hours (hours recorded on rejected timesheets")
                                    .append(period == null ? ", each timesheet's own total" : " on days within " + period.from()
                                            + " to " + period.to() + ", including days of a rejected timesheet that started "
                                            + "before or ends after the period")
                                    .append("; Hours Overview never counts rejected hours): ").append(plain(all))
                                    .append(" h. Every hour figure below (statistics, ranking, per person, comparison) is "
                                            + "REJECTED hours measured this way.\n")
                                    .append(rejectedListed(matching, period, all))
                                    .append("For reference, Hours Overview for the same people: ").append(plain(allStatuses))
                                    .append(" h").append(hoursByStatus(allByStatus));
                        } else if (measured != null) {
                            text.append(measured.name()).append(" hours (Hours Overview days whose effective entry is ")
                                    .append(measured.name()).append(")")
                                    .append(period == null ? "" : " within " + period.from() + " to " + period.to())
                                    .append(": ").append(plain(all)).append(" h. Every hour figure below (statistics, ranking, "
                                            + "per person, comparison) is ").append(measured.name()).append(" hours.\nFor reference, "
                                            + "all statuses for the same people: ").append(plain(allStatuses)).append(" h")
                                    .append(hoursByStatus(allByStatus));
                        } else {
                            text.append("Hours Overview").append(period == null ? "" : " within " + period.from() + " to " + period.to())
                                    .append(": ").append(plain(all)).append(" h in total")
                                    .append(hoursByStatus(allByStatus))
                                    .append(status == null && waitingOn == null ? "" : " (for the people the filters select, over all "
                                            + "their records, as the Timesheets page shows them; the filters choose the rows listed)");
                        }
                        text
                                .append(". ").append(HOURS_OVERVIEW_RULE)
                                .append(overlappingDays > 0 ? " Days entered in more than one submission in this range: "
                                        + overlappingDays + "." : "")
                                .append(" Drafts are excluded, and this is not a payroll total or proof of actual hours worked.\n");
                        if (measured != TimesheetStatus.REJECTED) {
                            Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> types = new LinkedHashMap<>();
                            personViews.forEach((id, view) -> types.put(id, view.byType(measured)));
                            Map<String, String> typeLabels = new LinkedHashMap<>();
                            types.keySet().forEach(id -> typeLabels.put(id,
                                    actor.userId().equals(id) ? "you" : names.getOrDefault(id, "(unnamed)")));
                            text.append(entryTypeSplit(types, measured, typeLabels));
                            if (personViews.size() == 1) {
                                text.append(daysWithHours(personViews.values().iterator().next(), measured, from, to));
                            }
                        }
                        if (measured != TimesheetStatus.REJECTED) text.append(recordedRejected(matching, period));
                        // Listed records state it on their row; aggregate output lists none.
                        if (aggregate) text.append(afterRejections(actor, matching, visibleSheets));
                        if (!incompletePeople.isEmpty()) {
                            text.append("Note: Hours Overview could not be calculated for ")
                                    .append(incompletePeople.stream().map(id -> names.getOrDefault(id, "(unnamed)"))
                                            .collect(java.util.stream.Collectors.joining(", ")))
                                    .append(" because daily entries were missing on one or more non-draft timesheets; "
                                            + "the total above covers the other people with complete daily entries.\n");
                        }
                        if (measured == null && period != null && personViews.size() == 1 && incompletePeople.isEmpty()) {
                            String only = personViews.keySet().iterator().next();
                            text.append(reconciliation(actor.userId().equals(only) ? "you" : names.getOrDefault(only, "(unnamed)"),
                                    byPerson.get(only), counted, period, personViews.get(only).total(), visibleSheets, aggregate));
                        }
                        // A reviewer's list includes their own timesheets: the team figure without them, from the server.
                        if (hours.containsKey(actor.userId()) && hours.size() > 1) {
                            text.append("Hours Overview not counting you (the other people only")
                                    .append(actor.role() == UserRole.EMPLOYEE && !delegatedOnly.isEmpty()
                                            ? ", the people you see through delegated access" : "")
                                    .append(", the figure for a question about them): ")
                                    .append(plain(all.subtract(hours.get(actor.userId())))).append(" h.\n");
                        }
                    }
                    matching.stream().map(TimesheetResponse::submittedAt).filter(java.util.Objects::nonNull)
                            .max(LocalDateTime::compareTo).ifPresent(latest -> text.append("Latest submission date among matching records: ")
                                    .append(day(latest)).append(".\n"));
                    // Names as the user reads them: two accounts with one display name cannot be told apart on screen.
                    boolean ambiguous = names.values().stream().map(name -> WaviDataMinimizer.named(name).strip().toLowerCase(java.util.Locale.ROOT))
                            .distinct().count() != names.size();
                    if (ambiguous) {
                        text.append("Some people have indistinguishable names; individual rows and totals cannot be attributed reliably. Ask for clarification before attributing them.\n");
                    } else if (!allHoursIncomplete && (hours.size() > 1 || (hours.size() == 1 && (reviewer(actor) || !delegatedOnly.isEmpty())))) {
                        List<Map.Entry<String, BigDecimal>> ranked = new ArrayList<>(hours.entrySet());
                        ranked.sort(Comparator.comparing((Map.Entry<String, BigDecimal> e) -> e.getValue()).reversed()
                                .thenComparing(e -> WaviDataMinimizer.named(names.getOrDefault(e.getKey(), "")), String.CASE_INSENSITIVE_ORDER));
                        text.append(aggregateStatistics(ranked, all, names, actor, measured));
                        String rankTies = "";
                        if (rank != null) {
                            List<Map.Entry<String, BigDecimal>> order = new ArrayList<>(ranked);
                            if ("BOTTOM".equals(rank)) java.util.Collections.reverse(order);
                            ranked = order.subList(0, Math.min(limit, order.size()));
                            // People beyond the cut-off with the last listed person's figure: a ranking never hides a tie.
                            BigDecimal edge = ranked.isEmpty() ? null : ranked.getLast().getValue();
                            List<String> tiedAfter = edge == null ? List.of() : order.subList(ranked.size(), order.size())
                                    .stream().filter(entry -> entry.getValue().compareTo(edge) == 0)
                                    .map(entry -> actor.userId().equals(entry.getKey()) ? "you" : names.get(entry.getKey()))
                                    .toList();
                            if (!tiedAfter.isEmpty()) {
                                rankTies = "Also at " + plain(edge) + " h, tied with the last person listed: "
                                        + namesList(tiedAfter, TIED_NAMED) + ".\n";
                            }
                            text.append("Ranking, ").append(rank).append(' ').append(ranked.size()).append(" of ")
                                    .append(order.size()).append(" people by ").append(measured == null ? "Hours Overview" : measured.name() + " hours")
                                    .append(" (computed over all of them):\n");
                        } else if (aggregate) {
                            ranked = List.of();
                        } else {
                            text.append("Per person:\n");
                        }
                        for (var entry : ranked) {
                            String id = entry.getKey();
                            BigDecimal sum = entry.getValue();
                            // The user is "you" here as in every other line of this result (records, groups, statistics):
                            // one person under two references made the model treat the user as two people.
                            String label = actor.userId().equals(id) ? "you" : names.get(id);
                            int rows = sheets.getOrDefault(id, 0);
                            BigDecimal rejectedRecorded = recordedRejected.get(id);
                            text.append("- ").append(label)
                                    .append(": ").append(plain(sum)).append(" h")
                                    .append(splitBeside(personByStatus.getOrDefault(id, Map.of()), measured))
                                    .append(measured == TimesheetStatus.REJECTED || rejectedRecorded == null ? ""
                                            : ", rejected timesheets record " + plain(rejectedRecorded) + " h"
                                            + (period == null ? "" : " on days in the period") + " (not counted)")
                                    .append(personDays(personViews.get(id), measured))
                                    .append(", matching rows: ").append(rows).append(rows == 1 ? " timesheet" : " timesheets")
                                    .append(rows == 0 ? " (hours from a timesheet that started before the period)\n" : "\n");
                            // The person's facts: the result's measure, and each status's hours as its own field, so
                            // "approved 40 h" and the 80 h over all statuses are never the same fact.
                            List<Object> facts = new ArrayList<>(List.of(
                                    measured == null ? "hours" : measured.name().toLowerCase(java.util.Locale.ROOT) + " hours",
                                    sum, "timesheets", rows));
                            if (measured != TimesheetStatus.REJECTED && rejectedRecorded != null) {
                                facts.add("rejected recorded hours");
                                facts.add(rejectedRecorded);
                            }
                            personByStatus.getOrDefault(id, Map.of()).forEach((state, value) -> {
                                if (measured != state) {
                                    facts.add(state.name().toLowerCase(java.util.Locale.ROOT) + " hours");
                                    facts.add(value);
                                }
                            });
                            facts.addAll(personDayFacts(personViews.get(id), measured));
                            typed.add(row(label, null, from, to, facts.toArray()));
                        }
                        text.append(rankTies);
                    }
                    // When daily detail is requested for up to 3 people over a bounded range, emit consolidated
                    // effective daily Hours Overview so overlapping/corrected/rejected dates are never misread.
                    if (daily && !ambiguous && !personViews.isEmpty() && personViews.size() <= 3
                            && from != null && to != null && java.time.temporal.ChronoUnit.DAYS.between(from, to) <= 92) {
                        for (var pv : personViews.entrySet()) {
                            List<TimesheetEffectiveHours.Day> effDays = pv.getValue().days();
                            if (effDays.isEmpty()) continue;
                            String label = actor.userId().equals(pv.getKey()) ? "you" : names.getOrDefault(pv.getKey(), "(unnamed)");
                            text.append("Consolidated effective daily hours (Hours Overview) for ").append(label)
                                    .append(" (a day's entry type is named when it is not Work):\n");
                            for (TimesheetEffectiveHours.Day d : effDays) {
                                // The weekday as the page's calendar shows it: which dates are workdays is read, never worked out.
                                text.append("  - ").append(d.date().getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT,
                                                java.util.Locale.ENGLISH)).append(' ').append(d.date()).append(": ")
                                        .append(plain(d.hours())).append(" h")
                                        .append(d.status() == null ? " (no hours recorded)"
                                                : d.entryType() == null ? " (" + d.status().name() + ", not counted)"
                                                : " (" + d.status().name() + (d.entryType() == TimesheetEntryType.WORK ? ""
                                                        : ", " + entryTypeLabel(d.entryType())) + ")")
                                        .append(d.fallbackFromRejected() ? " [reverted to prior APPROVED after rejection]" : "")
                                        .append(d.submissionsWithEntry() > 1 ? " [consolidated from " + d.submissionsWithEntry() + " submissions]" : "")
                                        .append('\n');
                                typed.add(row(label, d.status() == null ? null : d.status().name(), d.date(), d.date(),
                                        "hours", d.hours()));
                            }
                        }
                    }
                    if (period != null && !weekAsked && !ambiguous && !allHoursIncomplete && !hours.isEmpty()
                            && hours.size() <= 10 && cutsAcrossWeeks(period)) {
                        text.append(wholeWeeks(visibleSheets, names, period, measured, actor, typed));
                    }
                    if (compareTo != null && !ambiguous && period != null) {
                        // The comparison covers the people the other filters select in EITHER range: a range with no
                        // matching record is a real zero, not a reason to compare nothing.
                        Map<String, String> compared = new LinkedHashMap<>();
                        for (TimesheetResponse sheet : visibleSheets) {
                            if (!matches(context, sheet.employeeUserId(), sheet.employeeName())
                                    || !reportsToUser(arguments, sheet.employeeUserId(), team)
                                    || !waitingOn(waitingOn, waiter.apply(sheet))
                                    || !(overlaps(sheet.periodStartDate(), sheet.periodEndDate(), period)
                                        || overlaps(sheet.periodStartDate(), sheet.periodEndDate(), compareTo))) continue;
                            compared.putIfAbsent(sheet.employeeUserId(), WaviDataMinimizer.person(sheet.employeeUserId(),
                                    sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName()));
                        }
                        if (!compared.isEmpty()) {
                            text.append(periodComparison(visibleSheets, compared, period.from(), period.to(), compareTo,
                                    measured, rank, limit, actor, typed));
                        }
                    }
                    boolean partial;
                    if (matching.isEmpty()) {
                        text.append(earlier.isEmpty() ? "No timesheet you are permitted to see matches these filters.\n"
                                : "No timesheet you are permitted to see starts in this period.\n");
                        partial = false;
                    } else if (aggregate) {
                        // Every figure above was computed over all matching records; no record rows are needed.
                        text.append("Individual records are not listed (aggregate output); all ").append(matching.size())
                                .append(" matching records are counted above.\n");
                        partial = false;
                    } else {
                        text.append("Records (newest first)")
                                .append(counted.isEmpty() ? "" : "; a record whose \"counted in Hours Overview\" figure differs "
                                        + "from its own hours supplies only that much to the totals above")
                                .append(":\n");
                        partial = appendRows(text, matching, sheet -> firstLineNote(timesheetRow(actor, sheet, daily, period,
                                        directReports, delegatedReviewable, delegatedOnly, reviewable),
                                        countedNote(sheet, counted.get(sheet), period) + rejectionNote(sheet, visibleSheets)),
                                sheet -> acting(timesheetTyped(actor, sheet, daily, period, counted.get(sheet)),
                                        WaviToolResult.Module.TIMESHEET,
                                        null, waiter.apply(sheet) == Waiter.ME,
                                        actor.userId().equals(sheet.employeeUserId()) ? "COMPLETE" : "REVIEW"),
                                typed, arguments);
                    }
                    if (!earlier.isEmpty() && !aggregate) {
                        text.append("Timesheets that started before ").append(period.from())
                                .append(" and overlap the period (only their days inside it count above):\n");
                        for (TimesheetResponse sheet : earlier.subList(0, Math.min(10, earlier.size()))) {
                            text.append(firstLineNote(timesheetRow(actor, sheet, daily, period, directReports,
                                    delegatedReviewable, delegatedOnly, reviewable), countedNote(sheet, counted.get(sheet), period)
                                    + rejectionNote(sheet, visibleSheets)))
                                    .append('\n');
                            typed.add(acting(timesheetTyped(actor, sheet, daily, period, counted.get(sheet)),
                                    WaviToolResult.Module.TIMESHEET, null, waiter.apply(sheet) == Waiter.ME,
                                    actor.userId().equals(sheet.employeeUserId()) ? "COMPLETE" : "REVIEW"));
                        }
                        if (earlier.size() > 10) text.append("...and ").append(earlier.size() - 10).append(" more.\n");
                    }
                    List<String> pageKeys = new ArrayList<>(pages(actor, MyHrConversationIntents.Page.TIMESHEETS));
                    if ((!delegatedOnly.isEmpty() || !delegatedReviewable.isEmpty())
                            && !sources.delegatedCapabilities(actor).isEmpty()) {
                        pageKeys.addAll(pages(actor, MyHrConversationIntents.Page.DELEGATED_ACCESS));
                    }
                    return result(text, pageKeys, matching.size(), partial, false, typed);
                });
    }

    /** Server-computed statistics over every person's Hours Overview: count, average, highest and lowest. */
    static String aggregateStatistics(List<Map.Entry<String, BigDecimal>> ranked, BigDecimal all, Map<String, String> names,
                                      VerifiedMyHrActor actor) {
        return aggregateStatistics(ranked, all, names, actor, null);
    }

    /** The status a filter measures hours by (APPROVED, SUBMITTED, REJECTED); null for no filter, OPEN or DRAFT. */
    static TimesheetStatus measuredStatus(String status) {
        if (status == null) return null;
        try {
            TimesheetStatus parsed = TimesheetStatus.valueOf(status);
            return parsed == TimesheetStatus.DRAFT ? null : parsed;
        } catch (IllegalArgumentException notAStatus) {
            return null;
        }
    }

    /** One person's hours by the result's measure: all effective hours, or only those whose effective entry has the status. */
    static BigDecimal measure(TimesheetEffectiveHours.Result view, TimesheetStatus measured) {
        if (measured == null) return view.total();
        BigDecimal value = view.byStatus().get(measured);
        return value == null ? BigDecimal.ZERO : value;
    }

    static String aggregateStatistics(List<Map.Entry<String, BigDecimal>> ranked, BigDecimal all, Map<String, String> names,
                                      VerifiedMyHrActor actor, TimesheetStatus measured) {
        if (ranked.isEmpty()) return "";
        BigDecimal average = all.divide(BigDecimal.valueOf(ranked.size()), 2, java.math.RoundingMode.HALF_UP);
        java.util.function.Function<String, String> label = id -> actor.userId().equals(id) ? "you"
                : names.getOrDefault(id, "(unnamed)");
        return (measured == null ? "People with Hours Overview: " : "People counted (" + measured.name() + " hours): ")
                + ranked.size() + "; average per person " + plain(average) + " h; highest "
                + atValue(ranked, ranked.getFirst().getValue(), label) + "; lowest "
                + atValue(ranked, ranked.getLast().getValue(), label) + ".\n";
    }

    /** At most this many people are named for one tied figure. */
    private static final int TIED_NAMED = 6;

    /** "Mei Chen 160 h", or every person with that figure when several share it: "Mei Chen and TEST HR, 160 h each (tied)". */
    static String atValue(List<Map.Entry<String, BigDecimal>> ranked, BigDecimal value,
                          java.util.function.Function<String, String> label) {
        List<String> who = ranked.stream().filter(entry -> entry.getValue().compareTo(value) == 0)
                .map(entry -> label.apply(entry.getKey())).toList();
        return who.size() == 1 ? who.getFirst() + " " + plain(value) + " h"
                : namesList(who, TIED_NAMED) + ", " + plain(value) + " h each (tied)";
    }

    /** "A", "A and B", "A, B and C", or "A, B, ... and 3 more". */
    static String namesList(List<String> names, int named) {
        if (names.size() > named) {
            return String.join(", ", names.subList(0, named)) + " and " + (names.size() - named) + " more";
        }
        if (names.size() <= 2) return String.join(" and ", names);
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    /**
     * The same people's Hours Overview over a second range, by the same shared rule (TimesheetEffectiveHours), with the
     * change from the main range. Per-person changes are listed only for a ranking (largest changes) or a small group.
     */
    /** Each person's hours in a range by the measure; null when some non-draft timesheet lacks daily entries. */
    private static Map<String, BigDecimal> hoursIn(List<TimesheetResponse> visibleSheets, Map<String, String> names,
                                                   WaviToolArguments.DateRange range, TimesheetStatus measured) {
        Map<String, List<TimesheetResponse>> byPerson = new LinkedHashMap<>();
        for (TimesheetResponse sheet : visibleSheets) {
            if (!names.containsKey(sheet.employeeUserId())
                    || !overlaps(sheet.periodStartDate(), sheet.periodEndDate(), range)) continue;
            if (sheet.status() != TimesheetStatus.DRAFT && (sheet.entries() == null || sheet.entries().isEmpty()
                    || sheet.entries().stream().anyMatch(entry -> entry == null || entry.workDate() == null
                    || entry.hoursWorked() == null))) return null;
            byPerson.computeIfAbsent(sheet.employeeUserId(), ignored -> new ArrayList<>()).add(sheet);
        }
        Map<String, BigDecimal> hours = new LinkedHashMap<>();
        for (String id : names.keySet()) {
            if (measured == TimesheetStatus.REJECTED) {
                hours.put(id, byPerson.getOrDefault(id, List.of()).stream()
                        .filter(sheet -> sheet.status() == TimesheetStatus.REJECTED)
                        .map(sheet -> rejectedHoursIn(sheet, range)).reduce(BigDecimal.ZERO, BigDecimal::add));
                continue;
            }
            hours.put(id, byPerson.containsKey(id)
                    ? measure(TimesheetEffectiveHours.computeViewHours(byPerson.get(id), range.from(), range.to()), measured)
                    : BigDecimal.ZERO);
        }
        return hours;
    }

    /** The people's Hours Overview in a range by the status its hours come from (approved, awaiting review). */
    private static Map<TimesheetStatus, BigDecimal> byStatusIn(List<TimesheetResponse> visibleSheets, Map<String, String> names,
                                                              WaviToolArguments.DateRange range) {
        Map<String, List<TimesheetResponse>> byPerson = new LinkedHashMap<>();
        for (TimesheetResponse sheet : visibleSheets) {
            if (names.containsKey(sheet.employeeUserId()) && overlaps(sheet.periodStartDate(), sheet.periodEndDate(), range)) {
                byPerson.computeIfAbsent(sheet.employeeUserId(), ignored -> new ArrayList<>()).add(sheet);
            }
        }
        Map<TimesheetStatus, BigDecimal> total = new java.util.EnumMap<>(TimesheetStatus.class);
        for (List<TimesheetResponse> records : byPerson.values()) {
            TimesheetEffectiveHours.computeViewHours(records, range.from(), range.to()).byStatus()
                    .forEach((status, hours) -> total.merge(status, hours, BigDecimal::add));
        }
        total.putIfAbsent(TimesheetStatus.APPROVED, BigDecimal.ZERO);
        return total;
    }

    /** The Monday-Sunday week containing a date: Waypoint's weekly timesheet period and Hours Overview week. */
    static WaviToolArguments.DateRange weekOf(LocalDate date) {
        LocalDate monday = date.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        return new WaviToolArguments.DateRange(monday, monday.plusDays(6));
    }

    /** The Timesheets page's date filter: a timesheet is in a range when its period starts in it. */
    static boolean startsIn(TimesheetResponse sheet, WaviToolArguments.DateRange range) {
        if (range == null) return true;
        if (sheet.periodStartDate() == null) return overlaps(sheet.periodStartDate(), sheet.periodEndDate(), range);
        return within(sheet.periodStartDate(), range);
    }

    /** Opens the list of hours that do not count, each with its reason, separated by semicolons. */
    static final String NOT_COUNTED = "Not counted: ";

    /**
     * How one person's Hours Overview relates to their timesheets added together: the full hours of every timesheet
     * overlapping the period, less the parts that do not count, each for its reason and with the timesheets that cause
     * it, so an answer names all of them and not the one it happens to see. Computed from the same per-record
     * contributions as the rows ({@link TimesheetEffectiveHours#viewContributions}), so the parts always add up; empty
     * when every recorded hour counts.
     */
    private static String reconciliation(String who, List<TimesheetResponse> records,
                                         Map<TimesheetResponse, BigDecimal> counted,
                                         WaviToolArguments.DateRange period, BigDecimal total,
                                         List<TimesheetResponse> visibleSheets, boolean noRows) {
        BigDecimal recorded = BigDecimal.ZERO;
        Uncounted outside = new Uncounted();
        Uncounted rejected = new Uncounted(sheet -> afterRejection(sheet, visibleSheets));
        Uncounted replaced = new Uncounted();
        int timesheets = 0;
        for (TimesheetResponse sheet : records == null ? List.<TimesheetResponse>of() : records) {
            if (sheet.status() == null || sheet.status() == TimesheetStatus.DRAFT) continue;
            BigDecimal full = BigDecimal.ZERO;
            BigDecimal inside = BigDecimal.ZERO;
            for (var entry : sheet.entries()) {
                full = full.add(entry.hoursWorked());
                if (within(entry.workDate(), period)) inside = inside.add(entry.hoursWorked());
            }
            BigDecimal uncounted = inside.subtract(counted.getOrDefault(sheet, BigDecimal.ZERO));
            timesheets++;
            recorded = recorded.add(full);
            outside.add(sheet, full.subtract(inside));
            (sheet.status() == TimesheetStatus.REJECTED ? rejected : replaced).add(sheet, uncounted);
        }
        // Only a difference that is fully explained is stated. When no rows are listed (aggregate output), the plain sum
        // of the timesheets and the difference are stated too, both computed here: the answer cannot see the timesheets'
        // own totals to add them up, and adding the parts itself went wrong. Labelled as what it is, never a figure of
        // hours worked (it counts days twice and rejected hours). With rows, each total is on its row.
        if (recorded.compareTo(total) == 0
                || recorded.subtract(outside.hours).subtract(rejected.hours).subtract(replaced.hours).compareTo(total) != 0) return "";
        List<String> parts = new ArrayList<>();
        outside.describe("on days outside the period", parts);
        rejected.describe("inside the period on rejected timesheets", parts);
        replaced.describe("inside the period on days another submission of the same days decides", parts);
        return "Why Hours Overview for " + who + " is less than " + ("you".equals(who) ? "your " : "their ")
                + timesheets + (timesheets == 1 ? " timesheet" : " timesheets") + " overlapping the period added together"
                + (noRows ? " (" + plain(recorded) + " h, each timesheet's own total, not a figure of hours worked): "
                        + plain(recorded.subtract(total)) + " h on those timesheets do not count. "
                        : ": some hours on those timesheets do not count. ")
                + NOT_COUNTED + String.join("; ", parts) + ".\n";
    }

    /** The hours that do not count for one reason, and the timesheets they are on. */
    private static final class Uncounted {
        private static final int LISTED = 8;
        private BigDecimal hours = BigDecimal.ZERO;
        private final List<Map.Entry<TimesheetResponse, BigDecimal>> timesheets = new ArrayList<>();
        /** What is said of each timesheet beside its hours (no parentheses or semicolons: the list is split on them). */
        private final Function<TimesheetResponse, String> note;

        Uncounted() {
            this(sheet -> "");
        }

        Uncounted(Function<TimesheetResponse, String> note) {
            this.note = note;
        }

        void add(TimesheetResponse sheet, BigDecimal part) {
            if (part.signum() == 0) return;
            hours = hours.add(part);
            timesheets.add(Map.entry(sheet, part));
        }

        void describe(String reason, List<String> parts) {
            if (timesheets.isEmpty()) return;
            timesheets.sort(Comparator.comparing(entry -> entry.getKey().periodStartDate(), Comparator.nullsLast(Comparator.naturalOrder())));
            String listed = timesheets.stream().limit(LISTED).map(entry -> {
                        String said = note.apply(entry.getKey());
                        return plain(entry.getValue()) + " h of the timesheet " + entry.getKey().periodStartDate() + " to "
                                + entry.getKey().periodEndDate() + (said.isEmpty() ? "" : " - " + said);
                    })
                    .collect(java.util.stream.Collectors.joining(", "));
            parts.add(plain(hours) + " h " + reason + " (" + listed + (timesheets.size() > LISTED
                    ? ", and " + (timesheets.size() - LISTED) + " more timesheets" : "") + ")");
        }
    }

    /** A timesheet's own total hours, as its row on the Timesheets page shows them. */
    static BigDecimal recordedHours(TimesheetResponse sheet) {
        if (sheet.totalHours() != null) return sheet.totalHours();
        BigDecimal sum = BigDecimal.ZERO;
        for (var entry : nonNull(sheet.entries())) {
            if (entry != null && entry.hoursWorked() != null) sum = sum.add(entry.hoursWorked());
        }
        return sum;
    }

    /**
     * The hours recorded on the listed rejected timesheets, each one's own total as its row shows it, and the part on days
     * inside the period when a timesheet crosses it: Hours Overview never counts rejected hours, so a question about
     * rejected hours is answered from these.
     */
    static String recordedRejected(List<TimesheetResponse> listed, WaviToolArguments.DateRange period) {
        BigDecimal hours = BigDecimal.ZERO;
        BigDecimal inside = BigDecimal.ZERO;
        int count = 0;
        for (TimesheetResponse sheet : listed) {
            if (sheet.status() != TimesheetStatus.REJECTED) continue;
            hours = hours.add(recordedHours(sheet));
            inside = inside.add(rejectedHoursIn(sheet, period));
            count++;
        }
        if (count == 0) return "";
        return "Rejected timesheets among the listed ones: " + count + "; rejected hours recorded on them: " + plain(hours) + " h in total (each "
                + "rejected timesheet's own hours, as its row on the Timesheets page shows them"
                + (inside.compareTo(hours) == 0 ? "" : ", of which " + plain(inside) + " h on days in the period")
                + "; Hours Overview never counts rejected hours).\n";
    }

    /** A rejected timesheet's hours on days inside a range (no range: its own total), the measure of rejected hours. */
    static BigDecimal rejectedHoursIn(TimesheetResponse sheet, WaviToolArguments.DateRange period) {
        BigDecimal inside = hoursInsidePeriod(sheet, period);
        return inside != null ? inside : recordedHours(sheet);
    }

    /**
     * Beside the rejected hours of a period: the Timesheets page lists only the rejected timesheets starting in it, with
     * their own totals, so its figure differs when a rejected timesheet crosses the period's start or end.
     */
    private static String rejectedListed(List<TimesheetResponse> matching, WaviToolArguments.DateRange period, BigDecimal measured) {
        if (period == null) return "";
        BigDecimal listed = BigDecimal.ZERO;
        int count = 0;
        for (TimesheetResponse sheet : matching) {
            if (sheet.status() != TimesheetStatus.REJECTED) continue;
            listed = listed.add(recordedHours(sheet));
            count++;
        }
        if (listed.compareTo(measured) == 0) return "";
        return "For reference, the Timesheets page lists " + count + (count == 1 ? " rejected timesheet" : " rejected timesheets")
                + " for " + period.from() + " to " + period.to() + " (those whose period starts in it), whose own totals add up to "
                + plain(listed) + " h including their days outside the period; the rejected hours on days in the period "
                + "are the " + plain(measured) + " h above.\n";
    }

    /** At most this many rejected timesheets have what became of their days stated in a summary. */
    private static final int REJECTED_FOLLOWED = 8;

    /** What became of the days of each listed rejected timesheet (see {@link #afterRejection}). */
    static String afterRejections(VerifiedMyHrActor actor, List<TimesheetResponse> listed, List<TimesheetResponse> visibleSheets) {
        List<TimesheetResponse> rejected = listed.stream().filter(sheet -> sheet.status() == TimesheetStatus.REJECTED).toList();
        if (rejected.isEmpty()) return "";
        StringBuilder out = new StringBuilder("What became of each rejected timesheet's days:\n");
        for (TimesheetResponse sheet : rejected.subList(0, Math.min(REJECTED_FOLLOWED, rejected.size()))) {
            out.append("- ").append(actor.userId().equals(sheet.employeeUserId()) ? "you" : WaviDataMinimizer.person(
                            sheet.employeeUserId(), sheet.employeeName() == null ? "(unnamed)" : sheet.employeeName()))
                    .append(" | ").append(sheet.periodStartDate()).append(" to ").append(sheet.periodEndDate()).append(": ")
                    .append(afterRejection(sheet, visibleSheets)).append('\n');
        }
        if (rejected.size() > REJECTED_FOLLOWED) {
            out.append("- and ").append(rejected.size() - REJECTED_FOLLOWED).append(" more rejected timesheets\n");
        }
        return out.toString();
    }

    /**
     * Whether the person submitted the days of a rejected timesheet again after it (a correction or resubmission), and
     * with what status: that later submission decides those days in Hours Overview, so a rejected timesheet's days count
     * again through it (already while it awaits review), and only days nobody resubmitted count 0 or fall back to an
     * earlier approved entry. Without it, an answer could only guess ("they won't count until you resubmit").
     */
    static String afterRejection(TimesheetResponse rejected, List<TimesheetResponse> visibleSheets) {
        Set<LocalDate> days = new java.util.TreeSet<>();
        for (TimesheetEntryResponse entry : nonNull(rejected.entries())) {
            if (entry != null && entry.workDate() != null) days.add(entry.workDate());
        }
        LocalDateTime after = orderKey(rejected);
        List<TimesheetResponse> later = new ArrayList<>();
        Set<LocalDate> covered = new java.util.TreeSet<>();
        for (TimesheetResponse other : visibleSheets == null ? List.<TimesheetResponse>of() : visibleSheets) {
            if (other == rejected || other.status() == null || other.status() == TimesheetStatus.DRAFT
                    || !java.util.Objects.equals(other.employeeUserId(), rejected.employeeUserId())) continue;
            LocalDateTime when = orderKey(other);
            if (after != null && (when == null || !when.isAfter(after))) continue;
            Set<LocalDate> shared = new java.util.TreeSet<>();
            for (TimesheetEntryResponse entry : nonNull(other.entries())) {
                if (entry != null && days.contains(entry.workDate())) shared.add(entry.workDate());
            }
            if (shared.isEmpty()) continue;
            later.add(other);
            covered.addAll(shared);
        }
        // Said without commas, semicolons or parentheses: it is also written inside the not-counted list.
        if (later.isEmpty()) {
            return "not resubmitted - its days count 0 h in Hours Overview or the latest earlier approved entry for the same "
                    + "day until the person corrects and resubmits them";
        }
        later.sort(Comparator.comparing(WaviRecordTools::orderKey, Comparator.nullsFirst(Comparator.naturalOrder())));
        TimesheetResponse latest = later.getLast();
        String listed = later.stream().map(other -> "the timesheet " + other.periodStartDate() + " to " + other.periodEndDate()
                        + (other.submittedAt() == null ? "" : " submitted " + day(other.submittedAt())) + " which is "
                        + other.status().name() + (other.status() == TimesheetStatus.SUBMITTED ? " awaiting review" : ""))
                .collect(java.util.stream.Collectors.joining(" and then "));
        String share = covered.size() == days.size() ? "all " + days.size() + " of its days were"
                : covered.size() + " of its " + days.size() + " days were";
        return "resubmitted - " + share + " submitted again in " + listed
                + (latest.status() == TimesheetStatus.REJECTED
                ? " - rejected too so they count 0 h or the latest earlier approved entry for the same day"
                : latest.status() == TimesheetStatus.SUBMITTED
                ? " - that submission already counts them in Hours Overview while it awaits review"
                : " - that submission counts them in Hours Overview")
                + (covered.size() == days.size() ? "" : " - its other days were not resubmitted");
    }

    /** On a rejected record's row: what became of its days (see {@link #afterRejection}). */
    static String rejectionNote(TimesheetResponse sheet, List<TimesheetResponse> visibleSheets) {
        return sheet.status() == TimesheetStatus.REJECTED ? " | days after rejection: " + afterRejection(sheet, visibleSheets) : "";
    }

    /** The order Hours Overview decides a day by: updated, else submitted, else created (as TimesheetEffectiveHours). */
    private static LocalDateTime orderKey(TimesheetResponse sheet) {
        return sheet.updatedAt() != null ? sheet.updatedAt() : sheet.submittedAt() != null ? sheet.submittedAt() : sheet.createdAt();
    }

    /** A range of up to three weeks that is neither whole Monday-Sunday weeks nor whole calendar months. */
    /** "Of these, 8 run past 2026-11-30 (ending 2026-12-06); only their days up to 2026-11-30 count here." */
    static String pastEnd(List<TimesheetResponse> matching, WaviToolArguments.DateRange period) {
        if (period == null) return "";
        List<TimesheetResponse> past = matching.stream()
                .filter(sheet -> sheet.periodEndDate() != null && sheet.periodEndDate().isAfter(period.to())).toList();
        if (past.isEmpty()) return "";
        String ends = past.stream().map(TimesheetResponse::periodEndDate).distinct().sorted().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(", "));
        return "Of these, " + past.size() + (past.size() == 1 ? " runs" : " run") + " past " + period.to() + " (ending "
                + ends + "); only their days up to " + period.to() + " count in Hours Overview below.\n";
    }

    static boolean cutsAcrossWeeks(WaviToolArguments.DateRange period) {
        long days = java.time.temporal.ChronoUnit.DAYS.between(period.from(), period.to()) + 1;
        if (days <= 1 || days > 21) return false;
        boolean wholeWeeks = period.from().getDayOfWeek() == java.time.DayOfWeek.MONDAY
                && period.to().getDayOfWeek() == java.time.DayOfWeek.SUNDAY;
        boolean wholeMonths = period.from().getDayOfMonth() == 1
                && period.to().equals(period.to().with(java.time.temporal.TemporalAdjusters.lastDayOfMonth()));
        return !wholeWeeks && !wholeMonths;
    }

    /**
     * Each person's hours for every whole Monday-Sunday week a short range touches, by the same rule and measure: a
     * "week" in a question is Waypoint's weekly timesheet period, which a calendar range such as the 1st to the 7th
     * cuts across.
     */
    static String wholeWeeks(List<TimesheetResponse> visibleSheets, Map<String, String> names,
                             WaviToolArguments.DateRange period, TimesheetStatus measured, VerifiedMyHrActor actor,
                             List<WaviToolResult.Row> typed) {
        StringBuilder out = new StringBuilder("Weeks: Waypoint's weekly timesheets and the Hours Overview weekly view run "
                + "Monday to Sunday, and ").append(period.from()).append(" to ").append(period.to())
                .append(" cuts across them. ").append(measured == null ? "Hours Overview" : measured.name() + " hours")
                .append(" for each whole week it touches:\n");
        for (LocalDate monday = weekOf(period.from()).from(); !monday.isAfter(period.to()); monday = monday.plusWeeks(1)) {
            WaviToolArguments.DateRange week = new WaviToolArguments.DateRange(monday, monday.plusDays(6));
            Map<String, BigDecimal> hours = hoursIn(visibleSheets, names, week, measured);
            if (hours == null) return "";
            List<String> parts = new ArrayList<>();
            for (var entry : hours.entrySet()) {
                String label = actor.userId().equals(entry.getKey()) ? "you" : names.getOrDefault(entry.getKey(), "(unnamed)");
                parts.add(label + " " + plain(entry.getValue()) + " h");
                typed.add(row(label, null, week.from(), week.to(),
                        measured == null ? "hours" : measured.name().toLowerCase(java.util.Locale.ROOT) + " hours",
                        entry.getValue()));
            }
            out.append("- ").append(week.from()).append(" to ").append(week.to()).append(": ")
                    .append(String.join(", ", parts)).append('\n');
        }
        return out.toString();
    }

    /**
     * The same people's hours over the main range and a second range, both computed here by the same shared rule
     * (TimesheetEffectiveHours) and the same measure, with the change. A person with no record in a range has 0 h there.
     */
    static String periodComparison(List<TimesheetResponse> visibleSheets, Map<String, String> names, LocalDate from,
                                   LocalDate to, WaviToolArguments.DateRange compareTo, TimesheetStatus measured,
                                   String rank, int limit, VerifiedMyHrActor actor, List<WaviToolResult.Row> typed) {
        Map<String, BigDecimal> mainHours = hoursIn(visibleSheets, names, new WaviToolArguments.DateRange(from, to), measured);
        Map<String, BigDecimal> other = hoursIn(visibleSheets, names, compareTo, measured);
        if (mainHours == null || other == null) {
            return "Comparison of " + from + " to " + to + " with " + compareTo.from() + " to " + compareTo.to()
                    + " cannot be calculated completely: daily entries are missing on some timesheets in those ranges.\n";
        }
        BigDecimal mainTotal = mainHours.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal otherTotal = other.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        String mainRange = from + " to " + to;
        String otherRange = compareTo.from() + " to " + compareTo.to();
        StringBuilder out = new StringBuilder("Comparison (same people, same Hours Overview rule")
                .append(measured == null ? "" : ", " + measured.name() + " hours only").append("): ")
                .append(mainRange).append(' ').append(plain(mainTotal)).append(" h; ")
                .append(otherRange).append(' ').append(plain(otherTotal)).append(" h; ")
                .append(difference(mainRange, mainTotal, otherRange, otherTotal)).append(".\n");
        if (measured == null) {
            // Each range's own status split: a status stated for one range is never carried over to the other.
            out.append("By status: ").append(from).append(" to ").append(to)
                    .append(hoursByStatus(byStatusIn(visibleSheets, names, new WaviToolArguments.DateRange(from, to))))
                    .append("; ").append(compareTo.from()).append(" to ").append(compareTo.to())
                    .append(hoursByStatus(byStatusIn(visibleSheets, names, compareTo))).append(".\n");
        }
        List<Map.Entry<String, BigDecimal>> changes = new ArrayList<>();
        for (String id : names.keySet()) {
            changes.add(Map.entry(id, mainHours.getOrDefault(id, BigDecimal.ZERO).subtract(other.get(id))));
        }
        changes.sort(Comparator.comparing((Map.Entry<String, BigDecimal> e) -> e.getValue().abs()).reversed()
                .thenComparing(e -> WaviDataMinimizer.named(names.getOrDefault(e.getKey(), "")), String.CASE_INSENSITIVE_ORDER));
        out.append(contributions(changes, mainRange));
        // Without a ranking every person's change is listed (up to MAX_COMPARISON_PEOPLE), so who contributed most to
        // the difference is read from the server's figures, never worked out from two separate lists.
        List<Map.Entry<String, BigDecimal>> shown = changes.subList(0,
                Math.min(rank == null ? Math.max(limit, MAX_COMPARISON_PEOPLE) : limit, changes.size()));
        out.append("Per person change (").append(shown.size()).append(" of ").append(changes.size())
                .append(", largest first):\n");
        for (var entry : shown) {
            String label = actor.userId().equals(entry.getKey()) ? "you" : names.getOrDefault(entry.getKey(), "(unnamed)");
            out.append("- ").append(label).append(": ").append(plain(mainHours.getOrDefault(entry.getKey(), BigDecimal.ZERO)))
                    .append(" h in ").append(mainRange).append(" vs ").append(plain(other.get(entry.getKey()))).append(" h in ")
                    .append(otherRange).append(entry.getValue().signum() == 0 ? ", the same"
                            : ", " + plain(entry.getValue().abs()) + " h " + (entry.getValue().signum() > 0 ? "higher" : "lower")
                            + " in " + mainRange).append('\n');
            typed.add(row(label, null, compareTo.from(), compareTo.to(), "hours", other.get(entry.getKey()),
                    "change", entry.getValue()));
        }
        if (shown.size() < changes.size()) {
            out.append("(").append(changes.size() - shown.size()).append(" more people with smaller changes are not listed.)\n");
        }
        return out.toString();
    }

    /** People listed in a comparison without a ranking. */
    private static final int MAX_COMPARISON_PEOPLE = 15;

    /**
     * Where a difference between two ranges comes from, over everyone compared: how many people have more hours in the
     * first range and by how much together, how many fewer, how many the same (no signed figures).
     */
    static String contributions(List<Map.Entry<String, BigDecimal>> changes, String mainRange) {
        BigDecimal more = BigDecimal.ZERO;
        BigDecimal fewer = BigDecimal.ZERO;
        int up = 0;
        int down = 0;
        for (var entry : changes) {
            if (entry.getValue().signum() > 0) {
                up++;
                more = more.add(entry.getValue());
            } else if (entry.getValue().signum() < 0) {
                down++;
                fewer = fewer.add(entry.getValue().abs());
            }
        }
        int same = changes.size() - up - down;
        return "Where the difference comes from (" + changes.size() + (changes.size() == 1 ? " person" : " people")
                + "): " + up + (up == 1 ? " person has " : " people have ") + "more hours in " + mainRange + " ("
                + plain(more) + " h more together), " + down + (down == 1 ? " has" : " have") + " fewer (" + plain(fewer)
                + " h fewer together)" + (same > 0 ? ", " + same + " the same" : "") + ".\n";
    }

    /**
     * How two ranges' hours differ, in words and in both directions, with no signed figure whose direction depends on which
     * range was asked for first: which range is higher and by how many hours, and the change as a share of each.
     */
    static String difference(String firstRange, BigDecimal first, String secondRange, BigDecimal second) {
        int order = first.compareTo(second);
        if (order == 0) return "the same in both ranges";
        String higherRange = order > 0 ? firstRange : secondRange;
        String lowerRange = order > 0 ? secondRange : firstRange;
        BigDecimal higher = first.max(second);
        BigDecimal lower = first.min(second);
        BigDecimal gap = higher.subtract(lower);
        String shares = lower.signum() <= 0 ? ""
                : " (" + plain(gap.multiply(BigDecimal.valueOf(100)).divide(lower, 2, java.math.RoundingMode.HALF_UP))
                + "% more than " + lowerRange + "; " + lowerRange + " is "
                + plain(gap.multiply(BigDecimal.valueOf(100)).divide(higher, 2, java.math.RoundingMode.HALF_UP))
                + "% less)";
        return "difference " + plain(gap) + " h: " + higherRange + " is " + plain(gap) + " h higher than " + lowerRange + shares;
    }

    private static String timesheetRow(VerifiedMyHrActor actor, TimesheetResponse sheet, boolean daily,
                                       WaviToolArguments.DateRange period, Set<String> directReports,
                                       Set<String> delegatedReviewable, Set<String> delegatedOnly, Set<String> reviewable) {
        boolean own = actor.userId().equals(sheet.employeeUserId());
        boolean awaiting = reviewable != null && !own && sheet.status() == TimesheetStatus.SUBMITTED
                && sheet.id() != null && reviewable.contains(sheet.id());
        boolean delegatedReview = reviewable != null ? awaiting && delegatedOnly.contains(sheet.id())
                : !own && sheet.status() == TimesheetStatus.SUBMITTED && sheet.id() != null && delegatedReviewable.contains(sheet.id());
        boolean directReview = reviewable != null ? awaiting && !delegatedReview
                : !own && sheet.status() == TimesheetStatus.SUBMITTED && (actor.role() == UserRole.COMPANY_ADMIN
                || (actor.role() == UserRole.HR && directReports.contains(sheet.employeeUserId())));
        boolean delegatedViewOnly = !own && !directReview && !delegatedReview
                && sheet.id() != null && delegatedOnly.contains(sheet.id());
        BigDecimal hoursInsidePeriod = hoursInsidePeriod(sheet, period);
        int docCount = sheet.supportingDocuments() == null ? 0 : sheet.supportingDocuments().size();
        StringBuilder row = new StringBuilder("- ").append(own ? "you" : WaviDataMinimizer.person(sheet.employeeUserId(), sheet.employeeName()))
                .append(" | ").append(sheet.periodStartDate()).append(" to ").append(sheet.periodEndDate())
                .append(" | ").append(sheet.status() == null ? "UNKNOWN" : sheet.status().name())
                .append(" | ").append(plain(sheet.totalHours())).append(" h")
                .append(hoursInsidePeriod == null ? "" : " (inside period: " + plain(hoursInsidePeriod) + " h)")
                .append(field("submitted", day(sheet.submittedAt())))
                .append(sheet.reviewedAt() == null ? "" : " | reviewed " + day(sheet.reviewedAt()) + " by "
                        + reviewer(actor, sheet.reviewedByUserId(), sheet.reportingManagerUserId(), sheet.reportingManagerName()))
                .append(field("review comment", sheet.reviewComment()))
                .append(field("change reason", sheet.changeReason()))
                .append(sheet.status() == TimesheetStatus.SUBMITTED
                        ? (docCount > 0 ? " | supporting documents: " + docCount
                                : " | no supporting document attached (required before approval)")
                        : "")
                .append(directReview ? " | awaiting your review" + assignedElsewhere(actor, sheet.reportingManagerUserId())
                        : delegatedReview ? " | awaiting your review (delegated access)"
                                + (sheet.reportingManagerName() == null || actor.userId().equals(sheet.reportingManagerUserId()) ? ""
                                        : " | assigned reviewer " + WaviDataMinimizer.person(sheet.reportingManagerUserId(),
                                                sheet.reportingManagerName()))
                        : delegatedViewOnly ? " | access: delegated view only" : "");
        if (daily && sheet.entries() != null) {
            List<String> days = new ArrayList<>();
            for (TimesheetEntryResponse entry : sheet.entries()) {
                if (entry == null || entry.workDate() == null) continue;
                if (period != null && !within(entry.workDate(), period)) continue;
                days.add(entry.workDate() + " " + plain(entry.hoursWorked()) + " h"
                        + (entry.entryType() == null || entry.entryType() == TimesheetEntryType.WORK ? ""
                                : " (" + entryTypeLabel(entry.entryType()) + ")"));
            }
            if (!days.isEmpty()) row.append("\n    daily: ").append(String.join("; ", days));
        }
        return row.toString();
    }

    /** The typed fields of {@link #timesheetRow}: the same record, the same figures and dates. */
    private static WaviToolResult.Row timesheetTyped(VerifiedMyHrActor actor, TimesheetResponse sheet, boolean daily,
                                                     WaviToolArguments.DateRange period, BigDecimal counted) {
        boolean own = actor.userId().equals(sheet.employeeUserId());
        List<Object> values = new ArrayList<>(List.of("hours", sheet.totalHours() == null ? BigDecimal.ZERO : sheet.totalHours()));
        BigDecimal inside = hoursInsidePeriod(sheet, period);
        if (inside != null) values.addAll(List.of(INSIDE_PERIOD_HOURS, inside));
        if (counted != null) values.addAll(List.of(COUNTED_HOURS, counted));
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
        return row(own ? "you" : WaviDataMinimizer.person(sheet.employeeUserId(), sheet.employeeName()),
                sheet.status() == null ? "UNKNOWN" : sheet.status().name(),
                sheet.periodStartDate(), sheet.periodEndDate(), values.toArray());
    }

    // --- Profile change requests -------------------------------------------------------------------------------------

    private static WaviTool profileChanges(Sources sources) {
        return tool(GET_PROFILE_CHANGE_REQUESTS, "Profile change requests the user can see: their own (Employee and HR), "
                        + "and for HR and Company Admin the ones they review. Each request: person, field, status, requested "
                        + "date, reason, when and by whom it was processed, the comment, and whether it is awaiting the "
                        + "user's review. The old and new values are never available in chat (they are on the Profile Change "
                        + "Requests page). A pending request states who it is waiting on. Optional filters: person, "
                        + "whose (MINE, OTHERS or ALL), status (OPEN = still awaiting a decision), "
                        + WAITING_ON_TEXT + ", requested (date range), groupBy (NONE, STATUS, FIELD, WAITING_ON, PERSON — "
                        + "server computes complete counts across all matching requests), page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("whose", false, List.of("ALL", "MINE", "OTHERS"), "ALL by default"),
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(ProfileChangeStatus.values()),
                                "ANY by default; OPEN for every request still awaiting a decision"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.dateRange("requested", false, PAST_DAYS, 0, "Requested from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        WaviToolArguments.Spec.enumOf("groupBy", false,
                                List.of("NONE", "STATUS", "FIELD", "WAITING_ON", "PERSON"),
                                "Optional server-side grouping over all matching profile change requests; NONE by default"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    String waitingOn = choice(arguments, WAITING_ON);
                    String whose = arguments.text("whose") == null ? "ALL" : arguments.text("whose");
                    String groupBy = arguments.text("groupBy");
                    if (actor.role() == UserRole.COMPANY_ADMIN && "MINE".equals(whose)) {
                        StringBuilder note = new StringBuilder("Profile change requests you can see that match: 0.\n")
                                .append("Company Admin accounts do not have an employee profile or own profile change requests; ")
                                .append("use whose=OTHERS or whose=ALL to view organization profile change requests.\n");
                        return result(note, pages(actor, MyHrConversationIntents.Page.PROFILE_CHANGE_REQUESTS), 0, false, false, List.of());
                    }
                    Map<String, ProfileChangeRequestResponse> byId = new LinkedHashMap<>();
                    // ProfileChangeRequestService.listMine is only for EMPLOYEE and HR (Company Admin has no employee profile).
                    if (!"OTHERS".equals(whose) && actor.role() != UserRole.COMPANY_ADMIN) {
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
                    // Who may decide a pending request now: ProfileChangeRequestService's own rule (the one its approve
                    // and reject enforce), not a chatbot copy of it. Only reviewer roles may decide any.
                    Set<String> decidable = reviewer(actor) ? sources.decidableProfileChangeIds(actor) : Set.of();
                    List<ProfileChangeRequestResponse> anyStatus = byId.values().stream()
                            .filter(request -> scope.contains(request.requesterUserId()) || reviewable.contains(request))
                            .filter(request -> matches(context, request.requesterUserId(), request.employeeName()))
                            .filter(request -> waitingOn(waitingOn, profileChangeWaiter(actor, request, decidable)))
                            .filter(request -> requested == null || within(day(request.requestedAt()), requested))
                            .toList();
                    List<ProfileChangeRequestResponse> matching = anyStatus.stream()
                            .filter(request -> status == null || (request.status() != null && status.equals(request.status().name())))
                            .filter(request -> requested == null || within(day(request.requestedAt()), requested))
                            .sorted(Comparator.comparing(ProfileChangeRequestResponse::requestedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    StringBuilder text = new StringBuilder("Profile change requests you can see that match: ")
                            .append(matching.size())
                            .append(counts(matching, request -> request.status() == null ? null : request.status().name(), "by status"))
                            .append(counts(matching, request -> request.fieldName() == null ? null : request.fieldName().name(), "by field"))
                            .append(".\n")
                            .append(leftOut(matching, anyStatus, request -> request.status() == null ? null
                                    : request.status().name(), "status", "requests"))
                            .append(breakdown(matching, request -> profileChangeWaiter(actor, request, decidable),
                                    ProfileChangeRequestResponse::requesterUserId,
                                    request -> requester(actor, request, scope),
                                    request -> request.status() == null ? null : request.status().name(),
                                    "Requests per person who asked, by status"))
                            .append(assignedShare(actor, matching.stream()
                                    .filter(request -> profileChangeWaiter(actor, request, decidable) == Waiter.ME)
                                    .map(ProfileChangeRequestResponse::assignedToUserId).toList()));
                    if (groupBy != null && !"NONE".equals(groupBy) && !matching.isEmpty()) {
                        text.append(groupedCounts(matching, switch (groupBy) {
                            case "STATUS" -> req -> recorded(req.status() == null ? null : req.status().name());
                            case "FIELD" -> req -> recorded(req.fieldName() == null ? null : req.fieldName().name());
                            case "WAITING_ON" -> req -> waiterLabel(profileChangeWaiter(actor, req, decidable));
                            case "PERSON" -> req -> recorded(requester(actor, req, scope));
                            default -> req -> recorded(req.status() == null ? null : req.status().name());
                        }, groupBy.toLowerCase(java.util.Locale.ROOT).replace('_', ' ')));
                    }
                    if (matching.isEmpty()) text.append("No profile change request you are permitted to see matches these filters.\n");
                    List<WaviToolResult.Row> typed = new ArrayList<>();
                    boolean partial = appendRows(text, matching, request -> profileChangeRow(actor, request, scope, decidable),
                            request -> acting(row(requester(actor, request, scope),
                                    request.status() == null ? "UNKNOWN" : request.status().name(), null, null,
                                    "requested", request.requestedAt(), "processed", request.processedAt()),
                                    WaviToolResult.Module.PROFILE_CHANGE,
                                    request.fieldName() == null ? null : request.fieldName().name(),
                                    profileChangeWaiter(actor, request, decidable) == Waiter.ME, "REVIEW"), typed, arguments);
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
        if (scope.contains(request.requesterUserId())) return WaviDataMinimizer.person(request.requesterUserId(), request.employeeName());
        String masked = WaviDataMinimizer.privateValue(request.employeeName());
        return masked == null ? "someone" : masked;
    }

    private static String profileChangeRow(VerifiedMyHrActor actor, ProfileChangeRequestResponse request, Set<String> scope,
                                           Set<String> decidable) {
        boolean own = actor.userId().equals(request.requesterUserId());
        boolean awaiting = profileChangeWaiter(actor, request, decidable) == Waiter.ME;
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
                + (awaiting ? " | awaiting your review" + assignedElsewhere(actor, request.assignedToUserId())
                        : request.status() == ProfileChangeStatus.PENDING
                        ? " | waiting on: " + reviewer(actor, request.assignedToUserId(), managerId, managerName) : "");
    }

    // --- Document requests -------------------------------------------------------------------------------------------

    private static WaviTool documentRequests(Sources sources) {
        return tool(GET_DOCUMENT_REQUESTS, "Document requests and delegated released documents the user can see (their own; "
                        + "HR: also direct reports'; Company Admin: the organization's; plus released documents granted via "
                        + "Delegated Access, distinguishing view-only vs download permission). Each request: who it is about, "
                        + "who requested it and who prepares or provides it, document type and title, documents asked for, category, priority, direction, status, "
                        + "due date and whether it is overdue, requested, fulfilled and rejected dates, who rejected it and "
                        + "why; for a Company Admin also each offer letter's approval: status, who submitted and who reviewed "
                        + "it, whether it awaits the user's approval (respecting signatory-only approval rules), and the offer's "
                        + "recorded terms as the Offer Letter Approvals page shows them (job title, offer type, category, "
                        + "joining date, and the offered pay rate as a value Waypoint fills in). An offered pay rate is the "
                        + "offer's recorded compensation, not earnings or a payment. Each "
                        + "open request states its next step and who it is waiting on. Optional filters: person, "
                        + "status (OPEN = every request not yet fulfilled, rejected or cancelled, in any step), "
                        + WAITING_ON_TEXT + ", requested (date range), groupBy (NONE, STATUS, TYPE, CATEGORY, PRIORITY, "
                        + "DIRECTION, WAITING_ON, PERSON — server computes complete counts across all matching records), page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.enumOf("status", false, withAnyAndOpen(DocumentRequestStatus.values()),
                                "ANY by default; OPEN for every request still in progress"),
                        waitingOnSpec(),
                        WaviToolArguments.Spec.dateRange("requested", false, PAST_DAYS, 0, "Requested from/to, yyyy-MM-dd/yyyy-MM-dd"),
                        WaviToolArguments.Spec.enumOf("groupBy", false,
                                List.of("NONE", "STATUS", "TYPE", "CATEGORY", "PRIORITY", "DIRECTION", "WAITING_ON", "PERSON"),
                                "Optional server-side grouping over all matching document requests; NONE by default"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    String status = choice(arguments, "status");
                    String waitingOn = choice(arguments, WAITING_ON);
                    String groupBy = arguments.text("groupBy");
                    WaviToolArguments.DateRange requested = arguments.dateRange("requested");
                    // Read Offer Letter Approvals first so signatory-only approval rules govern waiting-on filtering too.
                    OfferLetterApprovalListResponse approvalList = actor.role() == UserRole.COMPANY_ADMIN
                            ? quietlyOne(() -> sources.offerLetterApprovals(actor)) : null;
                    Map<String, OfferLetterApprovalResponse> approvals = new HashMap<>();
                    // Null when the approval list could not be read: what the user may approve is then not known from it.
                    Map<String, OfferLetterApprovalResponse> knownApprovals = approvalList == null ? null : approvals;
                    if (approvalList != null) {
                        for (OfferLetterApprovalResponse item : nonNull(approvalList.items())) {
                            if (item.requestId() != null) approvals.put(item.requestId(), item);
                        }
                    }
                    // The page's own list, authorized by its service; people outside the user's visible set are named
                    // only as values Waypoint fills in (see who()).
                    List<DocumentRequestResponse> roleRequests = nonNull(sources.documentRequests(actor));
                    Set<String> roleIds = new LinkedHashSet<>();
                    for (DocumentRequestResponse req : roleRequests) {
                        if (req.id() != null) roleIds.add(req.id());
                    }
                    List<DocumentRequestResponse> anyStatus = roleRequests.stream()
                            .filter(request -> context.person() == null
                                    || matches(context, request.requestedForUserId(), request.requestedForName())
                                    || matches(context, request.requestedByUserId(), request.requestedByName()))
                            .filter(request -> waitingOn(waitingOn, documentWaiter(actor, request, knownApprovals)))
                            .filter(request -> requested == null || within(day(request.requestedAt()), requested))
                            .toList();
                    List<DocumentRequestResponse> matching = anyStatus.stream()
                            .filter(request -> status == null || (OPEN.equals(status)
                                    ? DocumentRequestWorkflow.isOpen(documentStep(request))
                                    : request.status() != null && status.equals(request.status().name())))
                            .sorted(Comparator.comparing(DocumentRequestResponse::requestedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    // Delegated released documents (DOCUMENT_VIEW / DOCUMENT_DOWNLOAD): deduplicated against role list.
                    List<WavyRecordReader.DelegatedDocumentRecord> allDelegatedDocs = nonNull(sources.delegatedDocuments(actor)).stream()
                            .filter(doc -> doc.requestId() == null || !roleIds.contains(doc.requestId()))
                            .filter(doc -> context.person() == null || matches(context, doc.subjectUserId(), doc.employeeName()))
                            .toList();
                    List<WavyRecordReader.DelegatedDocumentRecord> delegatedMatching = allDelegatedDocs.stream()
                            .filter(doc -> status == null || (!OPEN.equals(status) && doc.status() != null && status.equals(doc.status().name())))
                            .filter(doc -> waitingOn(waitingOn, Waiter.NONE))
                            .filter(doc -> requested == null || within(day(doc.requestedAt()), requested))
                            .toList();
                    Map<String, String> visible = visible(sources, actor);
                    long overdue = matching.stream().filter(DocumentRequestResponse::overdue).count();
                    int totalMatching = matching.size() + delegatedMatching.size();
                    record DocEntry(DocumentRequestResponse roleReq, WavyRecordReader.DelegatedDocumentRecord delegatedDoc) {}
                    List<DocEntry> allEntries = new ArrayList<>(totalMatching);
                    for (DocumentRequestResponse req : matching) allEntries.add(new DocEntry(req, null));
                    for (var doc : delegatedMatching) allEntries.add(new DocEntry(null, doc));
                    StringBuilder text = new StringBuilder("Document requests you can see that match: ").append(totalMatching)
                            .append(counts(allEntries, entry -> entry.roleReq() != null
                                    ? (entry.roleReq().status() == null ? null : entry.roleReq().status().name())
                                    : (entry.delegatedDoc().status() == null ? null : entry.delegatedDoc().status().name()), "by status"))
                            .append(counts(allEntries, entry -> entry.roleReq() != null
                                    ? (entry.roleReq().documentType() == null ? null : entry.roleReq().documentType().name())
                                    : (entry.delegatedDoc().documentType() == null ? null : entry.delegatedDoc().documentType().name()), "by type"))
                            .append(counts(matching, request -> recorded(request.priority()), "by priority"))
                            .append(counts(matching, request -> recorded(request.category()), "by category"))
                            .append(matching.isEmpty() ? "" : "; overdue " + overdue)
                            .append(delegatedMatching.isEmpty() ? "" : "; delegated released documents " + delegatedMatching.size())
                            .append(".\n")
                            .append(breakdown(allEntries, entry -> entry.roleReq() != null
                                            ? documentWaiter(actor, entry.roleReq(), knownApprovals) : Waiter.NONE,
                                    entry -> entry.roleReq() != null
                                            ? (employeeSide(entry.roleReq()) ? entry.roleReq().requestedForUserId() : entry.roleReq().requestedByUserId())
                                            : entry.delegatedDoc().subjectUserId(),
                                    entry -> entry.roleReq() != null
                                            ? (employeeSide(entry.roleReq())
                                                    ? who(actor, visible, entry.roleReq().requestedForUserId(), entry.roleReq().requestedForName())
                                                    : who(actor, visible, entry.roleReq().requestedByUserId(), entry.roleReq().requestedByName()))
                                            : who(actor, visible, entry.delegatedDoc().subjectUserId(), entry.delegatedDoc().employeeName()),
                                    entry -> entry.roleReq() != null
                                            ? (entry.roleReq().status() == null ? null : entry.roleReq().status().name())
                                            : (entry.delegatedDoc().status() == null ? null : entry.delegatedDoc().status().name()),
                                    "Requests per person they are about, by status"));
                    text.append(documentSteps(actor, matching, knownApprovals));
                    text.append(leftOut(matching, anyStatus, request -> request.status() == null ? null
                            : request.status().name(), "status", "requests"));
                    // The pages' own figures, whatever the filters: a count of one kind is then never given for another.
                    if (context.person() == null) text.append(documentFigures(actor, roleRequests, knownApprovals).text());
                    if ((OPEN.equals(status) || waitingOn != null) && !allDelegatedDocs.isEmpty()) {
                        text.append("Delegated access note: delegated document access exposes released (APPROVED/FULFILLED) "
                                + "documents only; pending or open document requests for other employees are not included in "
                                + "delegated document access.\n");
                    }
                    if (groupBy != null && !"NONE".equals(groupBy) && !allEntries.isEmpty()) {
                        text.append(groupedCounts(allEntries, switch (groupBy) {
                            case "STATUS" -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().status() == null ? null : entry.roleReq().status().name())
                                    : recorded(entry.delegatedDoc().status() == null ? null : entry.delegatedDoc().status().name());
                            case "TYPE" -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().documentType() == null ? null : entry.roleReq().documentType().name())
                                    : recorded(entry.delegatedDoc().documentType() == null ? null : entry.delegatedDoc().documentType().name());
                            case "CATEGORY" -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().category()) : "NOT_INCLUDED_IN_DELEGATED_VIEW";
                            case "PRIORITY" -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().priority()) : "NOT_INCLUDED_IN_DELEGATED_VIEW";
                            case "DIRECTION" -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().requestDirection())
                                    : recorded(entry.delegatedDoc().direction());
                            case "WAITING_ON" -> entry -> entry.roleReq() != null
                                    ? waiterLabel(documentWaiter(actor, entry.roleReq(), knownApprovals)) : "CLOSED";
                            case "PERSON" -> entry -> entry.roleReq() != null
                                    ? recorded(employeeSide(entry.roleReq())
                                            ? who(actor, visible, entry.roleReq().requestedForUserId(), entry.roleReq().requestedForName())
                                            : who(actor, visible, entry.roleReq().requestedByUserId(), entry.roleReq().requestedByName()))
                                    : recorded(who(actor, visible, entry.delegatedDoc().subjectUserId(), entry.delegatedDoc().employeeName()));
                            default -> entry -> entry.roleReq() != null
                                    ? recorded(entry.roleReq().status() == null ? null : entry.roleReq().status().name())
                                    : recorded(entry.delegatedDoc().status() == null ? null : entry.delegatedDoc().status().name());
                        }, groupBy.toLowerCase(java.util.Locale.ROOT).replace('_', ' ')));
                    }
                    if (approvalList != null && !approvals.isEmpty()) {
                        long approvableByYou = approvals.values().stream()
                                .filter(OfferLetterApprovalResponse::canApprove).count();
                        text.append("Offer letter approvals in the organization: ").append(approvalList.pending())
                                .append(" pending, ").append(approvalList.approved()).append(" approved or sent, ")
                                .append(approvalList.rejected()).append(" rejected.");
                        if (approvableByYou != approvalList.pending()) {
                            text.append(" Approvable by you: ").append(approvableByYou).append('.');
                        }
                        text.append('\n');
                    }
                    if (totalMatching == 0) text.append("No document request you are permitted to see matches these filters.\n");
                    List<WaviToolResult.Row> typedRequests = new ArrayList<>();
                    boolean partial = appendRows(text, allEntries, entry -> {
                        if (entry.roleReq() != null) {
                            DocumentRequestResponse request = entry.roleReq();
                            return parties(actor, visible, request)
                                    + field("type", request.documentType() == null ? null : request.documentType().name())
                                    + field("title", request.requestTitle())
                                    + field("documents", request.requestedDocuments() == null || request.requestedDocuments().isEmpty()
                                            ? null : String.join(", ", request.requestedDocuments()))
                                    + " | category " + recorded(request.category()) + " | priority " + recorded(request.priority())
                                    + field("direction", request.requestDirection())
                                    + " | " + (request.status() == null ? "UNKNOWN" : request.status().name())
                                    + field("due", request.requiredBy()) + (request.overdue() ? " (overdue)" : "")
                                    + field("requested", day(request.requestedAt())) + field("fulfilled", day(request.fulfilledAt()))
                                    + (request.rejectedAt() == null ? "" : " | rejected " + day(request.rejectedAt())
                                            + (request.rejectedByUserId() == null ? ""
                                            : " by " + who(actor, visible, request.rejectedByUserId(), null)))
                                    + field("rejection reason", request.rejectionReason())
                                    + approval(actor, visible, approvals.get(request.id()))
                                    + (approvals.get(request.id()) == null
                                    && request.documentType() == com.waypoint.enums.RequestedDocumentType.OFFER_LETTER
                                    ? offerTerms(quietlyOne(() -> sources.offerLetter(actor, request.id()))) : "")
                                    + documentNextStep(actor, visible, request, approvals.get(request.id()), knownApprovals != null);
                        }
                        var doc = entry.delegatedDoc();
                        return "- about " + who(actor, visible, doc.subjectUserId(), doc.employeeName())
                                + field("type", doc.documentType() == null ? null : doc.documentType().name())
                                + field("title", doc.title())
                                + field("direction", doc.direction())
                                + " | " + (doc.status() == null ? "UNKNOWN" : doc.status().name())
                                + field("requested", day(doc.requestedAt())) + field("fulfilled", day(doc.fulfilledAt()))
                                + " | access: delegated released document ("
                                + (doc.canDownload() ? "view and download permitted" : "view only; download not granted") + ")";
                    }, entry -> {
                        if (entry.roleReq() != null) {
                            DocumentRequestResponse request = entry.roleReq();
                            WaviToolResult.Row record = row(employeeSide(request) || !managerPrepares(request)
                                            ? who(actor, visible, request.requestedForUserId(), request.requestedForName())
                                            : who(actor, visible, request.requestedByUserId(), request.requestedByName()),
                                    request.status() == null ? "UNKNOWN" : request.status().name(), null, null,
                                    "due", request.requiredBy(), "requested", request.requestedAt(),
                                    "fulfilled", request.fulfilledAt(), "rejected", request.rejectedAt());
                            String type = request.documentType() == null ? null : request.documentType().name();
                            boolean theirs = documentWaiter(actor, request, knownApprovals) == Waiter.ME;
                            // Assigned to someone else, but a Company Admin may handle it too: neither "the user's step"
                            // nor "nothing for the user" would be true, so its actions are left undecided.
                            if (!theirs && needsActionOnPage(actor, request)) return record.asRecord(null, type, Set.of());
                            return acting(record, WaviToolResult.Module.DOCUMENT_REQUEST, type, theirs,
                                    documentStep(request).name());
                        }
                        var doc = entry.delegatedDoc();
                        return row(who(actor, visible, doc.subjectUserId(), doc.employeeName()),
                                doc.status() == null ? "UNKNOWN" : doc.status().name(), null, null,
                                "requested", doc.requestedAt(), "fulfilled", doc.fulfilledAt());
                    }, typedRequests, arguments);
                    List<String> pages = new ArrayList<>(pages(actor, MyHrConversationIntents.Page.DOCUMENT_REQUESTS));
                    if (!approvals.isEmpty()) pages.addAll(pages(actor, MyHrConversationIntents.Page.DOCUMENT_APPROVALS));
                    if (!delegatedMatching.isEmpty() && !sources.delegatedCapabilities(actor).isEmpty()) {
                        pages.addAll(pages(actor, MyHrConversationIntents.Page.DELEGATED_ACCESS));
                    }
                    boolean approvalsUnread = actor.role() == UserRole.COMPANY_ADMIN && approvalList == null;
                    if (approvalsUnread) text.append("Offer letter approvals could not be read right now.\n");
                    return result(text, pages, totalMatching, partial, approvalsUnread, typedRequests);
                });
    }

    /**
     * An offer letter's terms as its Offer Letter page shows them to this user (OfferLetterService authorizes the read).
     * The offered amount is a value Waypoint fills in; it is the offer's compensation, not earnings or a payment.
     */
    private static String offerTerms(com.waypoint.dto.myhr.OfferLetterResponse letter) {
        if (letter == null) return "";
        return field("offered job title", letter.designation()) + field("offer type", letter.offerType())
                + field("employment category", letter.employmentCategory()) + field("start date", letter.startDate())
                + field("compensation type", letter.compensationType())
                + privateField("offered compensation", letter.compensationAmount())
                + field("pay frequency", letter.payFrequency()) + field("offer letter status", letter.status());
    }

    /**
     * One offer letter's approval and recorded terms, as the Company Admin's Offer Letter Approvals page lists them. The
     * offered pay rate is a value Waypoint fills in (never sent as text); the form contents are never read.
     */
    private static String approval(VerifiedMyHrActor actor, Map<String, String> visible, OfferLetterApprovalResponse item) {
        if (item == null || item.approvalStatus() == null || "NONE".equals(item.approvalStatus())) return "";
        return " | approval " + item.approvalStatus()
                + (item.submittedAt() == null ? "" : " | submitted for approval " + day(item.submittedAt()) + " by "
                        + who(actor, visible, item.submittedByUserId(), item.submittedByName()))
                + (item.reviewedAt() == null ? "" : " | approval reviewed " + day(item.reviewedAt()) + " by "
                        + who(actor, visible, null, item.reviewedByName()))
                + (item.canApprove() ? " | awaiting your approval" : "")
                + field("offered job title", item.designation()) + field("offer type", item.offerType())
                + field("employment category", item.employmentCategory()) + field("joining date", item.joiningDate())
                + privateField("offered pay rate", item.payRate());
    }

    // --- Payroll ------------------------------------------------------------------------------------------------------

    private static WaviTool payroll(Sources sources) {
        return tool(GET_PAYROLL, "The organization's payroll schedule; for HR, Company Admin and readiness delegates also a payroll period's "
                        + "readiness (cutoff, who is not ready and why) - the current period, or the month given. month is the payroll "
                        + "month, which covers the previous month's work (December payroll: November work); for a month's work "
                        + "pass workMonth. Waypoint "
                        + "records no payroll payments, payslips or paid amounts, and no estimated earnings: never compute "
                        + "earnings from hours or a rate (recorded hourly rates: get_compensation, Company Admin). Optional filters: person, month, "
                        + "workMonth, readiness, responsibility, page.",
                WaviToolArguments.Schema.of(
                        WaviToolArguments.Spec.month("month", false, 24, 3, "Payroll month yyyy-MM; the current period by default"),
                        WaviToolArguments.Spec.month("workMonth", false, 24, 3,
                                "Work month yyyy-MM; reads the payroll month covering it"),
                        WaviToolArguments.Spec.enumOf("readiness", false,
                                List.of(ANY, "READY", "PARTIALLY_APPROVED", "AWAITING_APPROVAL",
                                        "MISSING_TIMESHEET", "INCOMPLETE_TIMESHEET", "CORRECTION_REQUIRED",
                                        "ACTION_REQUIRED", "MONTH_SUBMITTED"),
                                "Readiness state filter; ANY by default"),
                        WaviToolArguments.Spec.enumOf("responsibility", false,
                                List.of(ANY, "NONE", "EMPLOYEE_ACTION_REQUIRED", "HR_ADMIN_FOLLOW_UP"),
                                "Responsibility filter (PayrollReadinessResponsibility); ANY by default"),
                        pageSpec()),
                (actor, arguments, context) -> {
                    StringBuilder text = new StringBuilder();
                    String readinessFilter = choice(arguments, "readiness");
                    String responsibilityFilter = choice(arguments, "responsibility");
                    WaviPersonHandles.Person person = context == null ? null : context.person();
                    String search = person == null ? null : person.name();
                    var first = reviewer(actor) ? readPayrollPage(sources, actor, payrollMonth(arguments),
                            search, readinessFilter, responsibilityFilter, 0, PAYROLL_PAGE)
                            : readinessViewer(sources, actor) ? delegatedPayrollPage(sources, actor,
                            payrollMonth(arguments), search, readinessFilter, responsibilityFilter) : null;
                    if (first != null) return payrollReadiness(sources, actor, arguments, context,
                            search, readinessFilter, responsibilityFilter, text, first);
                    String schedule = quietlyOne(() -> sources.payrollSchedule(actor));
                    if (schedule != null) text.append(schedule.strip());
                    if (reviewer(actor)) {
                        String readiness = sources.payrollReadiness(actor, payrollMonth(arguments));
                        if (readiness != null && !readiness.isBlank()) text.append("\n\nPayroll readiness:\n").append(readiness.strip());
                    }
                    String result = text.toString().strip();
                    return WaviToolResult.answer(result.isEmpty() ? "No payroll schedule is recorded in Waypoint." : result,
                            readinessPages(sources, actor));
                });
    }

    /**
     * The payroll month asked for: month as given, or the month after workMonth (payroll month M covers the work of
     * month M-1, PayrollReadinessPeriodResolver); null for the current period.
     */
    static YearMonth payrollMonth(WaviToolArguments.Validated arguments) {
        YearMonth month = arguments.month("month");
        if (month != null) return month;
        YearMonth work = arguments.month("workMonth");
        return work == null ? null : work.plusMonths(1);
    }

    /** Readiness rows read per request, and the most requests one answer makes (backend-coordinated, bounded). */
    static final int PAYROLL_PAGE = 100;
    static final int PAYROLL_MAX_READS = 5;
    private static final int PAYROLL_LARGE_ORG_PAGE_SIZE = 25;

    /**
     * The Payroll Readiness page's data as it computes it: the period, cutoff and the service's own summary over everyone
     * in scope (never recounted here), then every person's state, the required period and how much of it is covered,
     * submitted and approved, with their hours, each also as a typed row.
     */
    private static WaviToolResult payrollReadiness(Sources sources, VerifiedMyHrActor actor,
                                                   WaviToolArguments.Validated arguments, WaviTool.Context context,
                                                   String search, String readinessFilter, String responsibilityFilter,
                                                   StringBuilder text,
                                                   com.waypoint.dto.myhr.PayrollReadinessResponse first) {
        var period = first.period();
        if (text.length() > 0) text.append("\n\n");
        text.append("Payroll readiness");
        if (period != null) {
            text.append(field("payroll month", period.payrollMonthLabel()))
                    .append(field("required period", period.requiredPeriodStart() + " to " + period.requiredPeriodEnd()))
                    .append(field("covers work done in", period.requiredPeriodStart() == null ? null
                            : YearMonth.from(period.requiredPeriodStart()).format(
                                    java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.ENGLISH))))
                    .append(field("cutoff", period.payrollCutoffDate()))
                    .append(cutoffTiming(period.daysUntilCutoff()));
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
        WaviPersonHandles.Person person = context == null ? null : context.person();
        Integer askedPage = arguments.integer("page");
        int requestedPage = askedPage == null ? 1 : askedPage;
        List<com.waypoint.dto.myhr.PayrollReadinessRowResponse> rows = new ArrayList<>();
        boolean directServicePaging = false;
        int directTotalPages = 1;
        long totalElements = first.totalElements();

        boolean notAllRead = false;
        if (person != null) {
            // Find the specific person even in organizations larger than PAYROLL_MAX_READS * PAYROLL_PAGE.
            for (var row : nonNull(first.content())) {
                if (matches(context, row.employeeUserId(), row.employeeName())
                        && matchesPayrollFilters(row, readinessFilter, responsibilityFilter)) {
                    rows.add(row);
                }
            }
            for (int read = 1; rows.isEmpty() && read < first.totalPages() && read < MAX_PAGES; read++) {
                var next = readPayrollPage(sources, actor, payrollMonth(arguments),
                        search, readinessFilter, responsibilityFilter, read, PAYROLL_PAGE);
                if (next == null) throw new IllegalStateException("Payroll readiness source unavailable");
                for (var row : nonNull(next.content())) {
                    if (matches(context, row.employeeUserId(), row.employeeName())
                            && matchesPayrollFilters(row, readinessFilter, responsibilityFilter)) {
                        rows.add(row);
                    }
                }
            }
            totalElements = rows.size();
        } else if (first.totalPages() <= PAYROLL_MAX_READS) {
            rows.addAll(nonNull(first.content()));
            for (int read = 1; read < first.totalPages(); read++) {
                var next = readPayrollPage(sources, actor, payrollMonth(arguments),
                        null, readinessFilter, responsibilityFilter, read, PAYROLL_PAGE);
                if (next == null) throw new IllegalStateException("Payroll readiness source unavailable");
                rows.addAll(nonNull(next.content()));
            }
            rows = rows.stream()
                    .filter(row -> matchesPayrollFilters(row, readinessFilter, responsibilityFilter))
                    .toList();
            totalElements = (readinessFilter != null || responsibilityFilter != null) ? rows.size() : first.totalElements();
        } else if (requestedPage == 1) {
            // First batch up to PAYROLL_MAX_READS pages (500 people); call with page > 1 or filter by person/readiness/responsibility for further rows.
            rows.addAll(nonNull(first.content()));
            for (int read = 1; read < PAYROLL_MAX_READS; read++) {
                var next = readPayrollPage(sources, actor, payrollMonth(arguments),
                        null, readinessFilter, responsibilityFilter, read, PAYROLL_PAGE);
                if (next == null) throw new IllegalStateException("Payroll readiness source unavailable");
                rows.addAll(nonNull(next.content()));
            }
            rows = rows.stream()
                    .filter(row -> matchesPayrollFilters(row, readinessFilter, responsibilityFilter))
                    .toList();
            notAllRead = rows.size() < first.totalElements();
            if (notAllRead) {
                text.append("Only the first ").append(rows.size()).append(" of ").append(first.totalElements())
                        .append(" people could be listed; the summary above covers everyone. ")
                        .append("Call get_payroll with page 2 or higher, or filter by person, readiness or responsibility, to reach further people.\n");
            }
        } else {
            // Large organization (> 500 rows), page > 1: fetch the requested service page directly so every person is reachable.
            directServicePaging = true;
            var paged = readPayrollPage(sources, actor, payrollMonth(arguments),
                    null, readinessFilter, responsibilityFilter, requestedPage - 1, PAYROLL_LARGE_ORG_PAGE_SIZE);
            if (paged == null) throw new IllegalStateException("Payroll readiness source unavailable");
            rows.addAll(nonNull(paged.content()).stream()
                    .filter(row -> matchesPayrollFilters(row, readinessFilter, responsibilityFilter))
                    .toList());
            totalElements = paged.totalElements();
            directTotalPages = Math.max(1, paged.totalPages());
        }

        if (rows.isEmpty()) {
            text.append(person != null
                    ? "That person has no matching payroll readiness row for these filters.\n"
                    : "No payroll readiness rows match these filters on this page.\n");
        } else {
            text.append("People (state | required period | days required, covered, missing, approved, submitted | hours):\n");
        }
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
                        + field("responsibility", row.responsibility())
                        + field("reason", datedReason(row.reason(), row.requiredPeriodStart(), row.requiredPeriodEnd())),
                row -> row(row.employeeName(), row.readinessState() == null ? null : row.readinessState().name(),
                        row.requiredPeriodStart(), row.requiredPeriodEnd(),
                        "required days", row.requiredDays(), "covered days", row.coveredDays(),
                        "missing days", row.missingDays(), "approved days", row.approvedCoveredDays(),
                        "submitted days", row.submittedCoveredDays(),
                        "coverage percent", BigDecimal.valueOf(row.coveragePercentage()),
                        "approved hours", row.approvedHours(), "worked hours", row.workedHours(),
                        "overtime hours", row.overtimeHours(), "leave hours", row.leaveHours()),
                typed, directServicePaging ? null : arguments);
        if (directServicePaging && directTotalPages > 1) {
            text.append("(Page ").append(requestedPage).append(" of ").append(directTotalPages)
                    .append("; total matching people: ").append(totalElements)
                    .append(". The summary above covers everyone in scope. ")
                    .append(requestedPage < directTotalPages
                            ? "Call get_payroll with page " + (requestedPage + 1) + ", or filter by person, readiness or responsibility.)\n"
                            : "This is the last page.)\n");
            partial = true;
        }
        int matching = (int) Math.min(Integer.MAX_VALUE, totalElements);
        return result(text, readinessPages(sources, actor), matching,
                partial || notAllRead, false, typed);
    }

    private static com.waypoint.dto.myhr.PayrollReadinessResponse readPayrollPage(
            Sources sources, VerifiedMyHrActor actor, YearMonth month, String search,
            String readiness, String responsibility, int page, int size) {
        if (search == null && readiness == null && responsibility == null) {
            return sources.payrollReadinessPage(actor, month, page, size);
        }
        var filtered = sources.payrollReadinessPage(actor, month, search, readiness, responsibility, page, size);
        return filtered != null ? filtered : sources.payrollReadinessPage(actor, month, page, size);
    }

    private static boolean matchesPayrollFilters(com.waypoint.dto.myhr.PayrollReadinessRowResponse row,
                                                 String readinessFilter, String responsibilityFilter) {
        if (readinessFilter != null) {
            if ("ACTION_REQUIRED".equalsIgnoreCase(readinessFilter)) {
                if (row.readinessState() == null || row.readinessState() == com.waypoint.enums.PayrollReadinessState.READY) {
                    return false;
                }
            } else if ("MONTH_SUBMITTED".equalsIgnoreCase(readinessFilter)) {
                if (!row.monthSubmissionComplete()) return false;
            } else if (row.readinessState() == null || !readinessFilter.equalsIgnoreCase(row.readinessState().name())) {
                return false;
            }
        }
        if (responsibilityFilter != null && (row.responsibility() == null || !responsibilityFilter.equalsIgnoreCase(row.responsibility().name()))) {
            return false;
        }
        return true;
    }

    // --- Audit History (Company Admin) -----------------------------------------------------------------------------------

    private static WaviTool auditHistory(Sources sources) {
        return tool(GET_AUDIT_HISTORY, "Company Admin: the organization's Audit History, newest first - what was done, "
                        + "when, by whom and to whom or what (accounts created, activated or deactivated, role and "
                        + "reporting changes, timesheet, profile, document and policy actions, sign-ins and more). With a "
                        + "person: only events by or about them, plus when their account record was created. Changed "
                        + "values and descriptions are not available in chat (they are on the Audit History page). "
                        + "Optional filters: person, category, period (yyyy-MM-dd/yyyy-MM-dd), page (1 = newest, "
                        + "2+ fetches older events directly from the audit trail).",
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
                    Integer askedPage = arguments.integer("page");
                    int requestedPage = askedPage == null ? 1 : askedPage;
                    int servicePage = requestedPage - 1;
                    Map<String, String> visible = visible(sources, actor);
                    WaviPersonHandles.Person person = context == null ? null : context.person();
                    String personId = person == null ? null : person.userId();
                    if (person != null && (personId == null || !visible.containsKey(personId))) {
                        return new WaviToolResult(WaviToolResult.Kind.ANSWER,
                                "No Audit History events can be matched to that person.", pages, NONE, null);
                    }
                    // The Audit History page's own reads, directly paginated in MongoDB so older events are reachable.
                    List<AuditHistoryResponse> reads = new ArrayList<>();
                    if (personId == null) {
                        reads.add(sources.auditHistory(actor, auditQuery(category, period, servicePage, AUDIT_DISPLAY_PAGE).build()));
                    } else {
                        reads.add(sources.auditHistory(actor, auditQuery(category, period, servicePage, AUDIT_DISPLAY_PAGE).entityId(personId).build()));
                        reads.add(sources.auditHistory(actor, auditQuery(category, period, servicePage, AUDIT_DISPLAY_PAGE).actorUserId(personId).build()));
                    }
                    if (reads.stream().anyMatch(Objects::isNull)) {
                        return WaviToolResult.notAvailable("SOURCE_UNAVAILABLE", "The Audit History can't be read right now.", pages);
                    }
                    Map<String, AuditLogEntryResponse> byId = new LinkedHashMap<>();
                    boolean more = false;
                    int totalPages = 1;
                    for (AuditHistoryResponse read : reads) {
                        List<AuditLogEntryResponse> items = nonNull(read.items());
                        for (AuditLogEntryResponse event : items) byId.putIfAbsent(key(event.id(), byId.size()), event);
                        long pageEnd = (long) requestedPage * AUDIT_DISPLAY_PAGE;
                        more |= read.totalElements() > Math.max(items.size(), pageEnd) || read.totalPages() > requestedPage || requestedPage > 1;
                        int readPages = read.totalPages() > 0 ? read.totalPages()
                                : (int) Math.max(1, (read.totalElements() + AUDIT_DISPLAY_PAGE - 1) / AUDIT_DISPLAY_PAGE);
                        totalPages = Math.max(totalPages, readPages);
                    }
                    List<AuditLogEntryResponse> events = byId.values().stream()
                            .sorted(Comparator.comparing(AuditLogEntryResponse::performedAt,
                                    Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                            .toList();
                    long total = personId == null ? reads.getFirst().totalElements() : events.size();
                    StringBuilder text = new StringBuilder("Audit History events that match: ").append(total);
                    if (totalPages > 1) {
                        text.append(personId == null ? "" : " on this page").append("; showing page ").append(requestedPage)
                                .append(" of ").append(totalPages).append(" (").append(events.size())
                                .append(" events on this page, newest first)");
                    }
                    text.append(counts(events, event -> event.category() == null ? null : event.category().name(),
                            totalPages > 1 ? "this page by category" : "by category")).append(".\n");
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
                    if (events.isEmpty()) text.append("No Audit History event matches these filters on this page.\n");
                    List<WaviToolResult.Row> typedEvents = new ArrayList<>();
                    boolean partial = appendRows(text, events, event -> "- " + (event.performedAt() == null ? "date not recorded" : day(event.performedAt()))
                            + " | " + (event.actionLabel() != null ? event.actionLabel()
                                    : event.actionType() == null ? "action" : readable(event.actionType().name()))
                            + field("category", event.category() == null ? null : event.category().name())
                            + " | by " + (event.actorUserId() == null && event.actorName() == null ? "Waypoint"
                                    : who(actor, visible, event.actorUserId(), event.actorName()))
                            + field("role", event.actorRole())
                            + about(actor, visible, event)
                            + accountStatusChange(event)
                            + field("outcome", event.outcome()),
                            event -> row(null, null, null, null, "performed", event.performedAt()), typedEvents, null);
                    if (requestedPage < totalPages) {
                        text.append("(For older audit events, call get_audit_history with page ").append(requestedPage + 1)
                                .append(", or narrow by person, category or period.)\n");
                    }
                    int matchingCount = (int) Math.min(Integer.MAX_VALUE, Math.max(total, events.size()));
                    return result(text, pages, matchingCount, partial || more, false, typedEvents);
                });
    }

    private static AuditQueryService.AuditHistoryQuery.AuditHistoryQueryBuilder auditQuery(String category,
                                                                                         WaviToolArguments.DateRange period,
                                                                                         int page, int size) {
        return AuditQueryService.AuditHistoryQuery.builder().page(page).size(size)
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
        return tool(name, description, schema, roles, Set.of(), executor);
    }

    private static WaviTool tool(String name, String description, WaviToolArguments.Schema schema, Set<UserRole> roles,
                                 Set<OrganizationAccessService.Permission> delegatedPermissions, WaviTools.Executor executor) {
        return new WaviAgentTools.AgentTool(new WaviTools.Definition(name, description, schema, roles,
                WaviTool.DataClass.ORG_AGGREGATE, false, null, executor, null, delegatedPermissions));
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
        for (var person : nonNull(sources.delegatedHandlePeople(actor))) {
            if (person.id() != null) names.putIfAbsent(person.id(), person.name());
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
        // The record's account, carried as such: the agent resolves it to a handle within the current scope.
        if (userId != null && visible.get(userId) != null) return WaviDataMinimizer.person(userId, visible.get(userId));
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
        // A person filter is an account: a reference without one matches no record, never a search by name.
        return person.userId() != null && !person.userId().isBlank() && person.userId().equals(userId);
    }

    private static String reviewer(VerifiedMyHrActor actor, String reviewerId, String managerId, String managerName) {
        if (reviewerId != null && reviewerId.equals(actor.userId())) return "you";
        if (reviewerId != null && reviewerId.equals(managerId) && managerName != null) return WaviDataMinimizer.person(reviewerId, managerName);
        return "another reviewer";
    }

    /** The optional page of a long list (1 = the first rows). */
    private static WaviToolArguments.Spec pageSpec() {
        return WaviToolArguments.Spec.integer("page", false, 1, MAX_PAGES,
                "Page of a long list, 1 by default");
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

    /** A request the requester sent to their reporting manager, who prepares the document about the requester. */
    private static boolean managerPrepares(DocumentRequestResponse request) {
        return "TO_MANAGER".equals(request.requestDirection());
    }

    /**
     * Who a request is about, who requested it and who prepares or provides it (DocumentRequestService.subject): an
     * employee asked to provide documents (TO_EMPLOYEE), or the requester whose document their reporting manager
     * prepares (TO_MANAGER). An offer letter's terms and dates belong to the person it is about, never to its preparer.
     */
    static String parties(VerifiedMyHrActor actor, Map<String, String> visible, DocumentRequestResponse request) {
        String by = who(actor, visible, request.requestedByUserId(), request.requestedByName());
        String to = who(actor, visible, request.requestedForUserId(), request.requestedForName());
        if (employeeSide(request)) return "- about " + to + " | requested by " + by + " | assigned to " + to + " (provides the documents)";
        if (managerPrepares(request)) return "- about " + by + " | requested by " + by + " | assigned to " + to + " (prepares the document)";
        return "- requested by " + by + " | assigned to " + to;
    }

    /** People listed one per line in a breakdown; beyond this the result says how many more there are. */
    static final int MAX_BREAKDOWN_PEOPLE = 60;
    private static final int MAX_MONTH_GROUPS = 36;
    private static final int MAX_WEEK_GROUPS = 53;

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
                    .append(" | nobody (closed or no next step) ").append(waits.getOrDefault(Waiter.NONE, 0))
                    .append(" | all together ").append(rows.size()).append(".\n");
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
                    .thenComparing(entry -> WaviDataMinimizer.named(shown.get(entry.getKey())), Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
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

    /**
     * What a status (or role) filter left out, so a filtered read is never taken for all there is: the records that
     * match everything else asked, by status. Empty when the filter left nothing out.
     */
    private static <T> String leftOut(Collection<T> matching, Collection<T> withoutFilter, Function<T, String> by,
                                      String filters, String noun) {
        int more = withoutFilter.size() - matching.size();
        if (more <= 0) return "";
        Set<T> listed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        listed.addAll(matching);
        List<T> rest = withoutFilter.stream().filter(row -> !listed.contains(row)).toList();
        return "The " + filters + " filter leaves out " + more + " more " + noun + counts(rest, by, "by status")
                + " (not listed here; read without that filter for all of them).\n";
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
        String text = readable(String.valueOf(value).strip());
        return text.isEmpty() ? "" : " | " + label + " " + text.replace('\n', ' ');
    }

    /** An internal code joined with underscores that contains a digit, such as PENDING_APPROVAL_3_DAYS. */
    private static final java.util.regex.Pattern NUMBERED_CODE =
            java.util.regex.Pattern.compile("\\b(?=[A-Z0-9_]*\\d)[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\\b");

    /**
     * Internal codes written as words ("PENDING APPROVAL 3 DAYS"). Joined, such a code has the shape of an opaque
     * identifier, so the outbound guard refuses to send the whole request and the user gets no answer at all.
     */
    static String readable(String text) {
        if (text == null || text.indexOf('_') < 0) return text;
        return NUMBERED_CODE.matcher(text).replaceAll(match -> match.group().replace('_', ' '));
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
     * A Company Admin may decide every submission of the organization, so "waiting on you" holds for all of them: how many
     * are assigned to the Admin and how many to another reviewer. For every other role what waits on them is theirs.
     */
    private static String assignedShare(VerifiedMyHrActor actor, List<String> reviewers) {
        if (actor.role() != UserRole.COMPANY_ADMIN || reviewers.isEmpty()) return "";
        long mine = reviewers.stream().filter(reviewer -> actor.userId().equals(reviewer)).count();
        long others = reviewers.size() - mine;
        return "Of the " + reviewers.size() + " you may decide as Company Admin, " + mine + (mine == 1 ? " is" : " are")
                + " assigned to you and " + others + " to " + (others == 1 ? "another reviewer" : "other reviewers") + ".\n";
    }

    private static String assignedElsewhere(VerifiedMyHrActor actor, String reviewerUserId) {
        return actor.role() != UserRole.COMPANY_ADMIN || actor.userId().equals(reviewerUserId) ? ""
                : " as Company Admin (assigned to another reviewer)";
    }

    /**
     * A timesheet in progress waits on its owner while it is a draft or a rejection not yet resubmitted, and on its
     * reviewer (the reporting manager or a Company Admin, as on the review page) once submitted.
     */
    /**
     * Who may decide the submitted timesheets, as TimesheetService.canReview and review() enforce it: a Company Admin may
     * review any organization timesheet, HR only those of people they are the reporting manager of through an active
     * reporting assignment (whatever the employee's account status), and approval needs an attached supporting document.
     * States assigned versus authorized, so an answer never confuses "assigned to me" with "allowed to decide".
     */
    /** Review authority from Waypoint's approve/reject rule: which submitted timesheets this user may decide now. */
    static String reviewAuthority(VerifiedMyHrActor actor, List<TimesheetResponse> matching, Set<String> reviewable,
                                  Set<String> delegatedOnly, boolean authoritative) {
        List<TimesheetResponse> submitted = matching.stream()
                .filter(sheet -> sheet.status() == TimesheetStatus.SUBMITTED
                        && !actor.userId().equals(sheet.employeeUserId())).toList();
        if (submitted.isEmpty()) return "";
        long mine = submitted.stream().filter(sheet -> sheet.id() != null && reviewable.contains(sheet.id())).count();
        long viaDelegation = submitted.stream().filter(sheet -> sheet.id() != null && reviewable.contains(sheet.id())
                && delegatedOnly.contains(sheet.id())).count();
        long viewOnly = submitted.stream().filter(sheet -> sheet.id() != null && !reviewable.contains(sheet.id())
                && delegatedOnly.contains(sheet.id())).count();
        StringBuilder line = new StringBuilder("Review authority (Waypoint's approval rule): you may approve or reject ")
                .append(mine).append(" of these ").append(submitted.size()).append(" submitted timesheet(s) now");
        if (viaDelegation > 0) line.append(", ").append(viaDelegation).append(" of them through delegated access");
        long others = submitted.size() - mine;
        if (others > 0) {
            line.append("; ").append(others).append(" wait for another reviewer");
            if (viewOnly > 0) line.append(" (").append(viewOnly).append(" visible to you through view-only delegated access)");
        }
        return line.append(".\n").toString();
    }

    static String reviewAuthority(VerifiedMyHrActor actor, List<TimesheetResponse> matching) {
        return reviewAuthority(actor, matching, null, Set.of(), Set.of());
    }

    static String reviewAuthority(VerifiedMyHrActor actor, List<TimesheetResponse> matching,
                                  Set<String> delegatedReviewable, Set<String> delegatedOnly) {
        return reviewAuthority(actor, matching, null, delegatedReviewable, delegatedOnly);
    }

    static String reviewAuthority(VerifiedMyHrActor actor, List<TimesheetResponse> matching,
                                  Set<String> directReports, Set<String> delegatedReviewable, Set<String> delegatedOnly) {
        List<TimesheetResponse> submitted = matching.stream()
                .filter(sheet -> sheet.status() == TimesheetStatus.SUBMITTED
                        && !actor.userId().equals(sheet.employeeUserId())).toList();
        if (submitted.isEmpty()) return "";
        if (!reviewer(actor) && delegatedReviewable.isEmpty()) {
            long viewOnly = submitted.stream()
                    .filter(sheet -> sheet.id() != null && delegatedOnly.contains(sheet.id()))
                    .count();
            if (viewOnly == 0) return "";
            return "Review authority: you have view-only delegated access to these " + viewOnly
                    + " submitted timesheet(s) and may not approve or reject them.\n";
        }
        long assigned = submitted.stream().filter(sheet -> actor.userId().equals(sheet.reportingManagerUserId())).count();
        long directAllowed = actor.role() == UserRole.COMPANY_ADMIN ? submitted.size()
                : actor.role() == UserRole.HR
                ? submitted.stream().filter(sheet -> directReports != null
                        ? directReports.contains(sheet.employeeUserId())
                        : actor.userId().equals(sheet.reportingManagerUserId())).count()
                : 0;
        long viaDelegation = submitted.stream()
                .filter(sheet -> !(actor.role() == UserRole.COMPANY_ADMIN
                        || (actor.role() == UserRole.HR && (directReports != null
                                ? directReports.contains(sheet.employeeUserId())
                                : actor.userId().equals(sheet.reportingManagerUserId()))))
                        && sheet.id() != null && delegatedReviewable.contains(sheet.id()))
                .count();
        long decidable = actor.role() == UserRole.COMPANY_ADMIN ? submitted.size() : directAllowed + viaDelegation;
        long withoutDocument = submitted.stream()
                .filter(sheet -> sheet.supportingDocuments() == null || sheet.supportingDocuments().isEmpty()).count();
        StringBuilder line = new StringBuilder("Review authority: of ").append(submitted.size())
                .append(" submitted timesheet(s) of other people here, you may approve or reject ").append(decidable);
        if (reviewer(actor)) {
            line.append("; you are the reporting manager for ").append(assigned).append(" of them");
        }
        if (viaDelegation > 0) {
            line.append(reviewer(actor) ? " and have delegated review access for " : "; you have delegated review access for ")
                    .append(viaDelegation).append(" of them");
        }
        line.append(". ");
        line.append(actor.role() == UserRole.COMPANY_ADMIN
                ? "A Company Admin may review any organization timesheet, whether or not they are the reporting manager."
                : actor.role() == UserRole.HR
                ? "HR may review timesheets of employees with an active reporting assignment to them, whatever the employee's account status, as well as any additional employees covered by delegated timesheet review access."
                : "With delegated timesheet review access, you may review submitted timesheets for employees within your granted scope.");
        if (withoutDocument > 0) {
            line.append(" ").append(withoutDocument).append(" of them have no supporting document; Waypoint requires one "
                    + "before approval, so the employee must attach one and resubmit (rejecting remains possible).");
        }
        return line.append("\n").toString();
    }

    /**
     * Open requests by their DocumentRequestWorkflow next step, and those waiting on the user by step, marking which
     * steps are approvals (a decision on submitted work) rather than preparing, revising, providing or sending.
     */
    static String documentSteps(VerifiedMyHrActor actor, List<DocumentRequestResponse> matching) {
        return documentSteps(actor, matching, null);
    }

    /** The Document Requests page's "Needs action" rule for this reviewer (WavyDocumentWork#needsActionOnPage). */
    static boolean needsActionOnPage(VerifiedMyHrActor actor, DocumentRequestResponse request) {
        return reviewer(actor) && WavyDocumentWork.needsActionOnPage(actor.role() == UserRole.COMPANY_ADMIN,
                actor.userId().equals(request.requestedForUserId()), request.requestDirection(), request.documentType(),
                request.status());
    }

    /**
     * The document figures Waypoint's pages show this reviewer, beside the requests whose step is personally theirs.
     *
     * @param needsAction      the Document Requests page's "Needs action" list and the dashboard's "Document requests"
     * @param assigned         those of them whose current step is this user's own
     * @param pending          every visible request in status PENDING (the page's "Pending" filter)
     * @param personal         every request whose current step is this user's own, on any page
     * @param awaitingApproval the Document Approvals page's pending count (Company Admin); null when not known
     */
    record DocumentFigures(UserRole role, int needsAction, int assigned, int pending, int personal, Integer awaitingApproval) {
        /** One line per figure, each named by the page that shows it; empty for a role without these pages. */
        String text() {
            boolean admin = role == UserRole.COMPANY_ADMIN;
            if (!admin && role != UserRole.HR) return "";
            StringBuilder out = new StringBuilder("Waypoint's own document figures, whatever the filters above:\n")
                    .append("Needs action (Document Requests page and the dashboard): ").append(needsAction)
                    .append(needsActionSplit()).append(".\n")
                    .append("Status Pending (Document Requests page, ").append(admin ? "the whole organization"
                            : "your requests and your direct reports'").append("): ").append(pending)
                    .append(" (includes requests waiting for an employee to provide a document).\n");
            if (awaitingApproval != null) {
                out.append("Awaiting Company Admin approval (Document Approvals page): ").append(awaitingApproval).append(".\n");
            }
            return out.append("Requiring your own action (the current step is yours): ").append(personal)
                    .append(personal == 1 ? " document request.\n" : " document requests.\n").toString();
        }

        /** The figures stated, for the answer check of results that carry them as plain facts. */
        List<Long> facts() {
            List<Long> facts = new ArrayList<>(List.of((long) needsAction, (long) assigned, (long) needsAction - assigned,
                    (long) pending, (long) personal));
            if (awaitingApproval != null) facts.add((long) awaitingApproval);
            return facts;
        }

        /** " (3 assigned to you; 9 assigned to others, which you can also handle as Company Admin)"; HR: assigned to them. */
        String needsActionSplit() {
            if (needsAction == 0) return "";
            int others = needsAction - assigned;
            return role != UserRole.COMPANY_ADMIN ? " (assigned to you)" : " (" + assigned + " assigned to you; " + others
                    + " assigned to " + (others == 1 ? "someone else" : "others") + ", which you can also handle as Company Admin)";
        }
    }

    static DocumentFigures documentFigures(VerifiedMyHrActor actor, List<DocumentRequestResponse> visible,
                                           Map<String, OfferLetterApprovalResponse> approvals) {
        int needsAction = 0;
        int assigned = 0;
        int pending = 0;
        int personal = 0;
        for (DocumentRequestResponse request : nonNull(visible)) {
            if (request == null) continue;
            boolean mine = documentWaiter(actor, request, approvals) == Waiter.ME;
            if (mine) personal++;
            if (request.status() == DocumentRequestStatus.PENDING) pending++;
            if (needsActionOnPage(actor, request)) {
                needsAction++;
                if (mine) assigned++;
            }
        }
        Integer awaiting = actor.role() != UserRole.COMPANY_ADMIN || approvals == null ? null
                : (int) approvals.values().stream().filter(item -> "PENDING_APPROVAL".equals(item.approvalStatus())).count();
        return new DocumentFigures(actor.role(), needsAction, assigned, pending, personal, awaiting);
    }

    static String documentSteps(VerifiedMyHrActor actor, List<DocumentRequestResponse> matching,
                                Map<String, OfferLetterApprovalResponse> approvals) {
        Map<DocumentRequestWorkflow.Step, Integer> open = new java.util.EnumMap<>(DocumentRequestWorkflow.Step.class);
        Map<DocumentRequestWorkflow.Step, Integer> mine = new java.util.EnumMap<>(DocumentRequestWorkflow.Step.class);
        for (DocumentRequestResponse request : matching) {
            DocumentRequestWorkflow.Step step = documentStep(request);
            if (!DocumentRequestWorkflow.isOpen(step)) continue;
            open.merge(step, 1, Integer::sum);
            if (documentWaiter(actor, request, approvals) == Waiter.ME) mine.merge(step, 1, Integer::sum);
        }
        if (open.isEmpty()) return "";
        StringBuilder line = new StringBuilder("Open requests by next step: ").append(steps(open)).append(".\n");
        int mineTotal = mine.values().stream().mapToInt(Integer::intValue).sum();
        line.append("Waiting on you: ").append(mineTotal);
        if (mineTotal > 0) {
            int approvalsCount = mine.entrySet().stream().filter(entry -> DocumentRequestWorkflow.isApproval(entry.getKey()))
                    .mapToInt(Map.Entry::getValue).sum();
            line.append(" (").append(steps(mine)).append("); ").append(approvalsCount).append(" of them are approvals or reviews "
                    + "of submitted work, and ").append(mineTotal - approvalsCount)
                    .append(" need you to provide, prepare, revise, correct or send something");
        }
        // The rest by their own next step, so what they wait on (a document from the requester, preparation, sending,
        // an approval, or no further step) is stated rather than inferred.
        Map<DocumentRequestWorkflow.Step, Integer> others = new java.util.EnumMap<>(DocumentRequestWorkflow.Step.class);
        open.forEach((step, count) -> {
            int rest = count - mine.getOrDefault(step, 0);
            if (rest > 0) others.put(step, rest);
        });
        int othersTotal = others.values().stream().mapToInt(Integer::intValue).sum();
        if (othersTotal > 0) {
            line.append(". Not waiting on you: ").append(othersTotal).append(" (").append(steps(others)).append(")");
        }
        return line.append(".\n").toString();
    }

    private static String steps(Map<DocumentRequestWorkflow.Step, Integer> bySteps) {
        return bySteps.entrySet().stream()
                .map(entry -> DocumentRequestWorkflow.describe(entry.getKey()) + " " + entry.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    static Waiter timesheetWaiter(VerifiedMyHrActor actor, TimesheetResponse sheet, List<TimesheetResponse> all) {
        return timesheetWaiter(actor, sheet, all, null, Set.of());
    }

    static Waiter timesheetWaiter(VerifiedMyHrActor actor, TimesheetResponse sheet, List<TimesheetResponse> all,
                                  Set<String> delegatedReviewable) {
        return timesheetWaiter(actor, sheet, all, null, delegatedReviewable);
    }

    static Waiter timesheetWaiter(VerifiedMyHrActor actor, TimesheetResponse sheet, List<TimesheetResponse> all,
                                  Set<String> directReports, Set<String> delegatedReviewable) {
        if (!openTimesheet(sheet, all)) return Waiter.NONE;
        boolean own = actor.userId().equals(sheet.employeeUserId());
        if (sheet.status() != TimesheetStatus.SUBMITTED) return own ? Waiter.ME : Waiter.OTHER;
        boolean direct = actor.role() == UserRole.COMPANY_ADMIN
                || (actor.role() == UserRole.HR && (directReports != null
                        ? directReports.contains(sheet.employeeUserId())
                        : actor.userId().equals(sheet.reportingManagerUserId())));
        boolean delegated = sheet.id() != null && delegatedReviewable != null && delegatedReviewable.contains(sheet.id());
        return (!own && (direct || delegated)) ? Waiter.ME : Waiter.OTHER;
    }

    /**
     * Waypoint's own rule: an open timesheet waits on its owner until submitted; a submitted one waits on this user
     * exactly when TimesheetService would let them approve or reject it now ({@code reviewable}).
     */
    static Waiter reviewWaiter(VerifiedMyHrActor actor, TimesheetResponse sheet, List<TimesheetResponse> all,
                               Set<String> reviewable) {
        if (!openTimesheet(sheet, all)) return Waiter.NONE;
        boolean own = actor.userId().equals(sheet.employeeUserId());
        if (sheet.status() != TimesheetStatus.SUBMITTED) return own ? Waiter.ME : Waiter.OTHER;
        return !own && sheet.id() != null && reviewable.contains(sheet.id()) ? Waiter.ME : Waiter.OTHER;
    }

    /**
     * A pending profile change waits on this user exactly when ProfileChangeRequestService would let them approve or
     * reject it now ({@code decidable}, its own rule). Sources without that rule (null) keep the earlier reading: the
     * reviewer it is assigned to, or any Company Admin.
     */
    static Waiter profileChangeWaiter(VerifiedMyHrActor actor, ProfileChangeRequestResponse request, Set<String> decidable) {
        if (request.status() != ProfileChangeStatus.PENDING) return Waiter.NONE;
        if (decidable != null) return request.id() != null && decidable.contains(request.id()) ? Waiter.ME : Waiter.OTHER;
        boolean own = actor.userId().equals(request.requesterUserId());
        return !own && (actor.role() == UserRole.COMPANY_ADMIN || actor.userId().equals(request.assignedToUserId()))
                ? Waiter.ME : Waiter.OTHER;
    }

    /** An open document request waits on the party of its workflow step (DocumentRequestWorkflow). */
    static Waiter documentWaiter(VerifiedMyHrActor actor, DocumentRequestResponse request) {
        return documentWaiter(actor, request, null);
    }

    /**
     * As above, for a Company Admin with the Document Approvals page's own list ({@code approvals}, by request; null when
     * it was not read): an approval waits on them exactly when that page lets them approve it. A submitted request the
     * page does not hold has no document submitted for approval - OfferLetterApprovalService refuses to approve or
     * reject it - so it waits on no one yet, and one reserved for the signatory waits on the signatory.
     */
    static Waiter documentWaiter(VerifiedMyHrActor actor, DocumentRequestResponse request,
                                 Map<String, OfferLetterApprovalResponse> approvals) {
        DocumentRequestWorkflow.Step step = documentStep(request);
        if (!DocumentRequestWorkflow.isOpen(step)) return Waiter.NONE;
        return switch (DocumentRequestWorkflow.party(step)) {
            case NOBODY -> Waiter.NONE;
            case ANY_COMPANY_ADMIN -> {
                if (actor.role() != UserRole.COMPANY_ADMIN) yield Waiter.OTHER;
                if (approvals == null || request.id() == null) yield Waiter.ME;
                OfferLetterApprovalResponse item = approvals.get(request.id());
                yield item == null ? Waiter.NONE : item.canApprove() ? Waiter.ME : Waiter.OTHER;
            }
            default -> actor.userId().equals(DocumentRequestWorkflow.actingUserId(step, request.requestedByUserId(),
                    request.requestedForUserId())) ? Waiter.ME : Waiter.OTHER;
        };
    }

    /**
     * The record with the action the signed-in user may take on it now, when the service rule behind the waiting-on
     * check (TimesheetService's review rule, the profile change reviewer, the document workflow step) says it is theirs.
     */
    /**
     * A record of a module whose service rule decides what the user may do on it now: its module and category, and the
     * action when the rule says the next step is the user's (otherwise none, as a known fact).
     */
    private static WaviToolResult.Row acting(WaviToolResult.Row row, WaviToolResult.Module module, String category,
                                             boolean theirs, String action) {
        return row.asRecord(module, category, theirs ? Set.of(action) : Set.of());
    }

    /** One timesheet of the user's review queue: every one listed there is theirs to review (the shared approval rule). */
    static WaviToolResult.Row queueRow(TimesheetResponse sheet) {
        return acting(row(WaviDataMinimizer.person(sheet.employeeUserId(), sheet.employeeName()), statusName(sheet.status()),
                        sheet.periodStartDate(), sheet.periodEndDate(), "submitted", sheet.submittedAt()),
                WaviToolResult.Module.TIMESHEET, null, true, "REVIEW");
    }

    /** One profile change of the user's review queue. */
    static WaviToolResult.Row queueRow(com.waypoint.dto.myhr.ProfileChangeRequestResponse request) {
        return acting(row(WaviDataMinimizer.person(request.requesterUserId(), request.employeeName()),
                        statusName(request.status()), null, null, "requested", request.requestedAt()),
                WaviToolResult.Module.PROFILE_CHANGE, statusName(request.fieldName()), true, "REVIEW");
    }

    /**
     * One document request of the user's queue. One assigned to someone else that a Company Admin may also handle has
     * its actions left undecided, as in the document request records.
     */
    static WaviToolResult.Row queueRow(DocumentRequestResponse request, boolean yours) {
        boolean aboutRecipient = employeeSide(request);
        WaviToolResult.Row record = row(WaviDataMinimizer.person(
                        aboutRecipient ? request.requestedForUserId() : request.requestedByUserId(),
                        aboutRecipient ? request.requestedForName() : request.requestedByName()),
                statusName(request.status()), null, null, "due", request.requiredBy(), "requested", request.requestedAt());
        String type = statusName(request.documentType());
        return yours ? acting(record, WaviToolResult.Module.DOCUMENT_REQUEST, type, true, documentStep(request).name())
                : record.asRecord(null, type, Set.of());
    }

    private static String statusName(Enum<?> value) {
        return value == null ? null : value.name();
    }

    /** The document request's workflow step (DocumentRequestWorkflow), shared with the review-queue counts. */
    private static DocumentRequestWorkflow.Step documentStep(DocumentRequestResponse request) {
        return DocumentRequestWorkflow.step(request.requestDirection(), request.documentType(), request.status());
    }

    /**
     * " | next step: ... | waiting on: ..." for an open document request: which step it is in and who has to take it
     * (the user, a named person they can see, any Company Admin, the signatory Company Admin, or no one), so an open
     * request is never presented as the user's to-do when it waits on someone else.
     */
    private static String documentNextStep(VerifiedMyHrActor actor, Map<String, String> visible,
                                           DocumentRequestResponse request) {
        return documentNextStep(actor, visible, request, null);
    }

    private static String documentNextStep(VerifiedMyHrActor actor, Map<String, String> visible,
                                           DocumentRequestResponse request, OfferLetterApprovalResponse approvalItem) {
        return documentNextStep(actor, visible, request, approvalItem, false);
    }

    private static String documentNextStep(VerifiedMyHrActor actor, Map<String, String> visible,
                                           DocumentRequestResponse request, OfferLetterApprovalResponse approvalItem,
                                           boolean approvalsKnown) {
        DocumentRequestWorkflow.Step step = documentStep(request);
        if (!DocumentRequestWorkflow.isOpen(step)) return "";
        String waiting = switch (DocumentRequestWorkflow.party(step)) {
            case RECIPIENT -> who(actor, visible, request.requestedForUserId(), request.requestedForName());
            case REQUESTER -> who(actor, visible, request.requestedByUserId(), request.requestedByName());
            case ANY_COMPANY_ADMIN -> {
                if (actor.role() != UserRole.COMPANY_ADMIN) yield "a Company Admin";
                if (approvalItem == null && approvalsKnown) {
                    yield "no one yet (no document was submitted for approval, so it is not on the Document Approvals "
                            + "page and cannot be approved there)";
                }
                yield approvalItem != null && !approvalItem.canApprove()
                        ? "the signatory Company Admin (only the designated signatory may approve this document)"
                        : "you (Company Admin approval)";
            }
            case NOBODY -> "no one (no further workflow step is defined)";
        };
        // What kind of action the step is, so a decision is never listed as preparation work (or the reverse).
        WavyDocumentWork.Work work = WavyDocumentWork.work(step);
        return " | next step: " + DocumentRequestWorkflow.describe(step) + field("action type", work == null ? null : work.label())
                + " | waiting on: " + waiting
                + (actor.role() == UserRole.COMPANY_ADMIN && needsActionOnPage(actor, request)
                        && !actor.userId().equals(request.requestedForUserId())
                        ? " (you can also handle it as Company Admin)" : "");
    }

    private static String waiterLabel(Waiter waiter) {
        return switch (waiter) {
            case ME -> "YOU";
            case OTHER -> "SOMEONE_ELSE";
            case NONE -> "CLOSED";
        };
    }

    /** Bounded server-side grouping over ALL matching records before pagination (counts only). */
    private static <T> String groupedCounts(Collection<T> rows, Function<T, String> keyFn, String label) {
        Map<String, Integer> groups = new LinkedHashMap<>();
        for (T row : rows) {
            groups.merge(recorded(keyFn.apply(row)), 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(groups.entrySet());
        sorted.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> -e.getValue())
                .thenComparing(entry -> WaviDataMinimizer.named(entry.getKey()), String.CASE_INSENSITIVE_ORDER));
        StringBuilder out = new StringBuilder("Grouped by ").append(label)
                .append(" (all ").append(rows.size()).append(" matching records):\n");
        int limit = Math.min(sorted.size(), MAX_BREAKDOWN_PEOPLE);
        for (int i = 0; i < limit; i++) {
            var entry = sorted.get(i);
            out.append("- ").append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        if (sorted.size() > limit) {
            out.append("(").append(sorted.size() - limit).append(" more groups not listed here.)\n");
        }
        return out.toString();
    }

    /**
     * Bounded server-side grouping for timesheets using authoritative Hours Overview consolidation
     * ({@link TimesheetEffectiveHours#computeViewHours}), so overlapping/corrected/rejected/draft submissions are
     * never double-counted and cross-month timesheets are sliced accurately by workDate.
     */
    private static String groupedTimesheets(List<TimesheetResponse> rows,
                                            Map<String, List<TimesheetResponse>> byPerson,
                                            Map<String, BigDecimal> personHours,
                                            Map<String, Map<TimesheetStatus, BigDecimal>> personByStatus,
                                            Map<TimesheetStatus, BigDecimal> allByStatus,
                                            Set<String> incompletePeople,
                                            LocalDate from, LocalDate to,
                                            String groupBy, VerifiedMyHrActor actor,
                                            Map<String, String> names,
                                            Map<String, TimesheetEffectiveHours.Result> personViews,
                                            TimesheetStatus measured) {
        StringBuilder out = new StringBuilder("Grouped by ").append(groupBy.toLowerCase(java.util.Locale.ROOT))
                .append(rows.isEmpty() ? " (no timesheet starts in the period, so these are the days inside it of "
                        + "timesheets that started before it" : " (all " + rows.size() + " matching timesheets")
                .append("; consolidated Hours Overview, excluding drafts and double-counted overlapping dates):\n");
        if ("STATUS".equals(groupBy)) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (TimesheetResponse sheet : rows) {
                counts.merge(recorded(sheet.status() == null ? null : sheet.status().name()), 1, Integer::sum);
            }
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
            sorted.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> -e.getValue())
                    .thenComparing(entry -> WaviDataMinimizer.named(entry.getKey()), String.CASE_INSENSITIVE_ORDER));
            for (var entry : sorted) {
                String statusName = entry.getKey();
                BigDecimal eff = null;
                try {
                    TimesheetStatus ts = TimesheetStatus.valueOf(statusName);
                    if (ts == TimesheetStatus.APPROVED || ts == TimesheetStatus.SUBMITTED) {
                        eff = allByStatus.getOrDefault(ts, BigDecimal.ZERO);
                    }
                } catch (IllegalArgumentException ignored) {}
                out.append("- ").append(statusName).append(": ").append(entry.getValue())
                        .append(entry.getValue() == 1 ? " timesheet" : " timesheets");
                if (eff != null) {
                    out.append(", effective Hours Overview ").append(plain(eff)).append(" h");
                } else if ("DRAFT".equals(statusName) || "REJECTED".equals(statusName)) {
                    out.append(", effective Hours Overview 0 h (not counted in Hours Overview)");
                }
                out.append('\n');
            }
            return out.toString();
        }
        if (("MONTH".equals(groupBy) || "WEEK".equals(groupBy)) && from != null && to != null && !from.isAfter(to)) {
            // Calendar months, or the Monday-Sunday weeks timesheets are entered in, each clipped to the period and
            // measured by the same Hours Overview rule as the period's total, so the slices add up to that total.
            boolean weeks = "WEEK".equals(groupBy);
            LocalDate start = weeks
                    ? from.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
                    : from.withDayOfMonth(1);
            for (int listed = 0; !start.isAfter(to) && listed < (weeks ? MAX_WEEK_GROUPS : MAX_MONTH_GROUPS); listed++) {
                LocalDate end = weeks ? start.plusDays(6) : YearMonth.from(start).atEndOfMonth();
                LocalDate mStart = start.isBefore(from) ? from : start;
                LocalDate mEnd = end.isAfter(to) ? to : end;
                var mRange = new WaviToolArguments.DateRange(mStart, mEnd);
                long sheetCount = rows.stream()
                        .filter(s -> overlaps(s.periodStartDate(), s.periodEndDate(), mRange)).count();
                BigDecimal mTotal = BigDecimal.ZERO;
                int mDays = 0;
                Map<TimesheetStatus, BigDecimal> mStatus = new java.util.EnumMap<>(TimesheetStatus.class);
                for (var person : byPerson.entrySet()) {
                    if (incompletePeople.contains(person.getKey())) continue;
                    var view = TimesheetEffectiveHours.computeViewHours(person.getValue(), mStart, mEnd);
                    mTotal = mTotal.add(view.total());
                    mDays += view.daysWithHours(null);
                    view.byStatus().forEach((k, v) -> mStatus.merge(k, v, BigDecimal::add));
                }
                // Every slice is listed, so a week or month with no timesheet shows as one rather than going missing.
                out.append("- ").append(weeks ? mStart + " to " + mEnd : YearMonth.from(start).toString());
                if (weeks && (!mStart.equals(start) || !mEnd.equals(end))) {
                    out.append(" (the part inside the period of the week ").append(start).append(" to ").append(end)
                            .append(')');
                }
                out.append(": ").append(plain(mTotal)).append(" h").append(hoursByStatus(mStatus));
                if (byPerson.size() == 1) out.append(", ").append(days(mDays)).append(" with hours");
                out.append(", ").append(sheetCount).append(sheetCount == 1 ? " timesheet" : " timesheets")
                        .append(sheetCount == 0 && mTotal.signum() > 0
                                ? " (hours from a timesheet that started before the period)" : "")
                        .append('\n');
                start = end.plusDays(1);
            }
            if (!start.isAfter(to)) {
                out.append("(Not listed: the ").append(weeks ? "weeks" : "months").append(" from ").append(start)
                        .append(" to ").append(to).append("; ask again with a period starting ").append(start).append(".)\n");
            }
            return out.toString();
        }
        if ("PERSON".equals(groupBy)) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (TimesheetResponse sheet : rows) {
                if (sheet.employeeUserId() != null) counts.merge(sheet.employeeUserId(), 1, Integer::sum);
            }
            // Everyone the total counts: a person whose hours in the range all come from a timesheet that started
            // before it (a week running into a new month) is in the total, so in the groups too.
            personHours.forEach((id, value) -> {
                if (value.signum() > 0) counts.putIfAbsent(id, 0);
            });
            List<String> ids = new ArrayList<>(counts.keySet());
            ids.sort(Comparator.comparing((String id) -> personHours.getOrDefault(id, BigDecimal.ZERO)).reversed()
                    .thenComparing(id -> WaviDataMinimizer.named(names.getOrDefault(id, "")), String.CASE_INSENSITIVE_ORDER));
            int limit = Math.min(ids.size(), MAX_BREAKDOWN_PEOPLE);
            for (int i = 0; i < limit; i++) {
                String id = ids.get(i);
                String label = actor.userId().equals(id) ? "you" : recorded(names.get(id));
                int c = counts.getOrDefault(id, 0);
                out.append("- ").append(label).append(": ");
                if (incompletePeople.contains(id)) {
                    out.append("Hours Overview unavailable (missing daily entries)");
                } else {
                    out.append(plain(personHours.getOrDefault(id, BigDecimal.ZERO))).append(" h")
                            .append(splitBeside(personByStatus.getOrDefault(id, Map.of()), measured))
                            .append(personDays(personViews.get(id), measured));
                }
                out.append(", ").append(c).append(c == 1 ? " timesheet" : " timesheets")
                        .append(c == 0 ? " (hours from a timesheet that started before the period)\n" : "\n");
            }
            if (ids.size() > limit) {
                out.append("(").append(ids.size() - limit).append(" more groups not listed here.)\n");
            }
            return out.toString();
        }
        // MANAGER (or fallback): aggregate each employee's consolidated Hours Overview under their reporting manager.
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, String> employeeManager = new LinkedHashMap<>();
        for (TimesheetResponse sheet : rows) {
            String bucket = actor.userId().equals(sheet.reportingManagerUserId()) ? "you"
                    : recorded(sheet.reportingManagerName());
            counts.merge(bucket, 1, Integer::sum);
            if (sheet.employeeUserId() != null) employeeManager.putIfAbsent(sheet.employeeUserId(), bucket);
        }
        // People counted only through a timesheet that started before the range, under their latest manager there.
        for (var person : personHours.entrySet()) {
            if (employeeManager.containsKey(person.getKey()) || person.getValue().signum() <= 0) continue;
            TimesheetResponse latest = byPerson.getOrDefault(person.getKey(), List.of()).stream()
                    .filter(sheet -> sheet.periodStartDate() != null)
                    .max(Comparator.comparing(TimesheetResponse::periodStartDate)).orElse(null);
            if (latest == null) continue;
            String bucket = actor.userId().equals(latest.reportingManagerUserId()) ? "you"
                    : recorded(latest.reportingManagerName());
            employeeManager.put(person.getKey(), bucket);
            counts.putIfAbsent(bucket, 0);
        }
        Map<String, BigDecimal> managerHours = new LinkedHashMap<>();
        Map<String, Map<TimesheetStatus, BigDecimal>> managerByStatus = new LinkedHashMap<>();
        for (var entry : employeeManager.entrySet()) {
            String empId = entry.getKey();
            String mgr = entry.getValue();
            if (incompletePeople.contains(empId)) continue;
            managerHours.merge(mgr, personHours.getOrDefault(empId, BigDecimal.ZERO), BigDecimal::add);
            var statuses = personByStatus.getOrDefault(empId, Map.of());
            var agg = managerByStatus.computeIfAbsent(mgr, ignored -> new java.util.EnumMap<>(TimesheetStatus.class));
            statuses.forEach((k, v) -> agg.merge(k, v, BigDecimal::add));
        }
        List<String> managers = new ArrayList<>(counts.keySet());
        managers.sort(Comparator.comparing((String m) -> managerHours.getOrDefault(m, BigDecimal.ZERO)).reversed()
                .thenComparing(String::compareToIgnoreCase));
        int limit = Math.min(managers.size(), MAX_BREAKDOWN_PEOPLE);
        for (int i = 0; i < limit; i++) {
            String mgr = managers.get(i);
            int c = counts.getOrDefault(mgr, 0);
            out.append("- ").append(mgr).append(": ")
                    .append(plain(managerHours.getOrDefault(mgr, BigDecimal.ZERO))).append(" h")
                    .append(hoursByStatus(managerByStatus.getOrDefault(mgr, Map.of())))
                    .append(", ").append(c).append(c == 1 ? " timesheet\n" : " timesheets\n");
        }
        if (managers.size() > limit) {
            out.append("(").append(managers.size() - limit).append(" more groups not listed here.)\n");
        }
        return out.toString();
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

    /** A typed timesheet row's figure: the hours Hours Overview counts from this record (see {@link #countedNote}). */
    static final String COUNTED_HOURS = "counted hours";
    /** A typed timesheet row's figure: the record's hours on the days inside the requested period. */
    static final String INSIDE_PERIOD_HOURS = "hours inside period";

    /** A record's hours on the days inside the period, when its own period reaches outside it; otherwise null. */
    static BigDecimal hoursInsidePeriod(TimesheetResponse sheet, WaviToolArguments.DateRange period) {
        if (period == null || sheet.entries() == null || !((sheet.periodStartDate() != null
                && sheet.periodStartDate().isBefore(period.from()))
                || (sheet.periodEndDate() != null && sheet.periodEndDate().isAfter(period.to())))) return null;
        BigDecimal slice = BigDecimal.ZERO;
        for (TimesheetEntryResponse entry : sheet.entries()) {
            if (entry != null && entry.workDate() != null && within(entry.workDate(), period) && entry.hoursWorked() != null) {
                slice = slice.add(entry.hoursWorked());
            }
        }
        return slice;
    }

    /**
     * What a listed record supplies to Hours Overview when that differs from the hours it shows (its total, or its
     * hours inside the period): a draft supplies nothing; a rejected record nothing (a rejected day falls back to an
     * earlier approved entry, otherwise counts 0); a record whose days a later submission also covers supplies only the
     * days it still decides. Stated on the record itself, so its hours are never added in full to the others'.
     */
    static String countedNote(TimesheetResponse sheet, BigDecimal counted, WaviToolArguments.DateRange period) {
        if (counted == null) return "";
        BigDecimal inside = hoursInsidePeriod(sheet, period);
        BigDecimal shown = inside != null ? inside : sheet.totalHours() == null ? BigDecimal.ZERO : sheet.totalHours();
        if (counted.compareTo(shown) == 0) return "";
        String why = sheet.status() == TimesheetStatus.DRAFT ? "a draft is not counted"
                : sheet.status() == TimesheetStatus.REJECTED ? "rejected hours are not counted"
                : "its other days are decided by another submission";
        return " | counted in Hours Overview: " + plain(counted) + " h (" + why + ")";
    }

    /** The note added to the end of a rendered record's first line (its daily lines follow unchanged). */
    static String firstLineNote(String rendered, String note) {
        if (note == null || note.isEmpty()) return rendered;
        int end = rendered.indexOf('\n');
        return end < 0 ? rendered + note : rendered.substring(0, end) + note + rendered.substring(end);
    }

    static final String HOURS_OVERVIEW_RULE = "Rule: for each date, the person's most recently updated submission "
            + "containing that date decides its hours; if that entry was rejected, the latest approved entry for the date "
            + "counts instead, otherwise 0; a date covered by several submissions is never counted twice. A rejected "
            + "timesheet that is corrected counts again as soon as it is resubmitted, before it is approved.";

    /**
     * The status split beside a person's figure. Without a status filter the figure is their Hours Overview and the split
     * is its parts. With one, the figure is that status's hours only, so the split is labelled as the all-status Hours
     * Overview it belongs to: "45 h (approved 35 h, submitted awaiting review 45 h)" read as one sum that does not add up.
     */
    static String splitBeside(Map<TimesheetStatus, BigDecimal> byStatus, TimesheetStatus measured) {
        if (measured == null) return hoursByStatus(byStatus);
        if (byStatus == null || byStatus.isEmpty()) return "";
        BigDecimal approved = byStatus.getOrDefault(TimesheetStatus.APPROVED, BigDecimal.ZERO);
        BigDecimal submitted = byStatus.getOrDefault(TimesheetStatus.SUBMITTED, BigDecimal.ZERO);
        return " " + measured.name() + " (their Hours Overview over all statuses: " + plain(approved.add(submitted))
                + " h = approved " + plain(approved) + " h + submitted awaiting review " + plain(submitted) + " h)";
    }

    static String hoursByStatus(Map<TimesheetStatus, BigDecimal> byStatus) {
        if (byStatus == null || byStatus.isEmpty()) return "";
        BigDecimal approved = byStatus.getOrDefault(TimesheetStatus.APPROVED, BigDecimal.ZERO);
        BigDecimal submitted = byStatus.getOrDefault(TimesheetStatus.SUBMITTED, BigDecimal.ZERO);
        return " (approved " + plain(approved) + " h, submitted awaiting review " + plain(submitted) + " h)";
    }

    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    /** The Timesheets page's label for an entry type (TIMESHEET_ENTRY_TYPE_OPTIONS in TimesheetsPage.jsx). */
    static String entryTypeLabel(TimesheetEntryType type) {
        return switch (type) {
            case WORK -> "Work";
            case SICK_LEAVE -> "Sick leave";
            case PLANNED_LEAVE -> "Planned leave";
            case UNPLANNED_LEAVE -> "Unplanned leave";
            case COMP_OFF -> "Comp off";
            case HOLIDAY -> "Holiday";
            case NON_WORKING_DAY -> "Non-working day";
        };
    }

    /** At most this many dates of one entry type are written out for one person. */
    private static final int TYPE_DATES_LISTED = 10;

    private static String days(int count) {
        return count + (count == 1 ? " day" : " days");
    }

    /**
     * How the hours split by the type of the entry deciding each day (Work, leave, comp off, holiday, non-working day),
     * over every person of the result: empty when every counted day is a Work day. Hours Overview, like the page's Total
     * hours, adds the hours of every entry type, so leave or holiday hours entered for a day are inside the total; this
     * states them and the Work hours alone, so hours worked are never answered with leave inside them unnoticed. For one
     * person the dates of each type other than Work are listed too; for several, how many people each type concerns.
     */
    static String entryTypeSplit(Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> perPerson,
                                 TimesheetStatus measured) {
        return entryTypeSplit(perPerson, measured, Map.of());
    }

    /** People listed by name for each entry type other than Work, so "who had holiday hours" needs no daily listing. */
    private static final int TYPE_PEOPLE_LISTED = 12;
    private static final int TYPE_PERSON_DATES_LISTED = 5;

    /**
     * Hours by entry type over everyone the result covers; with several people, each type other than Work also names
     * every person with such days (up to TYPE_PEOPLE_LISTED), with their hours and dates, computed over all of their
     * records like the totals, so the answer never depends on which page of records was listed.
     */
    static String entryTypeSplit(Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> perPerson,
                                 TimesheetStatus measured, Map<String, String> labels) {
        Map<TimesheetEntryType, BigDecimal> hours = new java.util.EnumMap<>(TimesheetEntryType.class);
        Map<TimesheetEntryType, Integer> dayCount = new java.util.EnumMap<>(TimesheetEntryType.class);
        Map<TimesheetEntryType, Integer> people = new java.util.EnumMap<>(TimesheetEntryType.class);
        Map<TimesheetEntryType, List<LocalDate>> dates = new java.util.EnumMap<>(TimesheetEntryType.class);
        for (var shares : perPerson.values()) {
            shares.forEach((type, share) -> {
                hours.merge(type, share.hours(), BigDecimal::add);
                dayCount.merge(type, share.dates().size(), Integer::sum);
                people.merge(type, 1, Integer::sum);
                dates.computeIfAbsent(type, ignored -> new ArrayList<>()).addAll(share.dates());
            });
        }
        if (hours.isEmpty()) return "";
        boolean one = perPerson.size() == 1;
        if (hours.keySet().stream().allMatch(type -> type == TimesheetEntryType.WORK)) {
            // Stated, not left out: an absent split was read as "the entry type is unknown".
            return "By entry type" + (measured == null ? "" : " (" + measured.name() + " hours only)") + ": every counted "
                    + "day is a Work entry (Work " + plain(hours.get(TimesheetEntryType.WORK)) + " h on "
                    + days(dayCount.get(TimesheetEntryType.WORK)) + "); no leave, comp off, holiday or non-working day "
                    + "hours" + (one ? "" : " for anyone here") + ".\n";
        }
        BigDecimal otherHours = BigDecimal.ZERO;
        List<String> parts = new ArrayList<>();
        for (var entry : hours.entrySet()) {
            TimesheetEntryType type = entry.getKey();
            if (type != TimesheetEntryType.WORK) otherHours = otherHours.add(entry.getValue());
            List<LocalDate> listed = dates.get(type);
            parts.add(entryTypeLabel(type) + " " + plain(entry.getValue()) + " h on " + days(dayCount.get(type))
                    + (type == TimesheetEntryType.WORK ? ""
                    : one ? " (" + listed.stream().sorted().limit(TYPE_DATES_LISTED).map(String::valueOf)
                            .collect(java.util.stream.Collectors.joining(", "))
                            + (listed.size() > TYPE_DATES_LISTED ? ", and " + (listed.size() - TYPE_DATES_LISTED) + " more" : "") + ")"
                    : " across " + people.get(type) + (people.get(type) == 1 ? " person" : " people")
                            + whoHadType(perPerson, type, labels)));
        }
        BigDecimal work = hours.getOrDefault(TimesheetEntryType.WORK, BigDecimal.ZERO);
        return "By entry type (the type of the entry that decides each day"
                + (measured == null ? "" : ", " + measured.name() + " hours only") + "): " + String.join("; ", parts) + ". "
                + (one ? "" : onlyWork(perPerson, labels))
                + (otherHours.signum() > 0
                ? "Hours Overview counts the hours of every entry type, as the page's Total hours does, so the "
                        + plain(otherHours) + " h entered as leave, comp off, holiday or non-working day are inside it; "
                        + "hours of Work entries alone: " + plain(work) + " h.\n"
                : "Those other days have no hours, so they add nothing to the hours above.\n");
    }

    /** "Everyone else here has only Work entries: A and B. " - so a person missing from the types is never read as unknown. */
    private static String onlyWork(Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> perPerson,
                                   Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return "";
        List<String> work = new ArrayList<>();
        perPerson.forEach((id, shares) -> {
            if (!shares.isEmpty() && shares.keySet().stream().allMatch(type -> type == TimesheetEntryType.WORK)) {
                work.add(labels.getOrDefault(id, "(unnamed)"));
            }
        });
        if (work.isEmpty()) return "";
        work.sort(Comparator.comparing(WaviDataMinimizer::named, String.CASE_INSENSITIVE_ORDER));
        return "Everyone else here has only Work entries: " + namesList(work, TYPE_PEOPLE_LISTED) + ". ";
    }

    /** ": [P1] 8 h (2026-11-26); [P2] 0 h (2026-11-11)" - each person with days of one entry type, largest first. */
    private static String whoHadType(Map<String, Map<TimesheetEntryType, TimesheetEffectiveHours.TypeShare>> perPerson,
                                     TimesheetEntryType type, Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return "";
        List<Map.Entry<String, TimesheetEffectiveHours.TypeShare>> holders = new ArrayList<>();
        perPerson.forEach((id, shares) -> {
            TimesheetEffectiveHours.TypeShare share = shares.get(type);
            if (share != null && !share.dates().isEmpty()) holders.add(Map.entry(id, share));
        });
        holders.sort(Comparator.comparing((Map.Entry<String, TimesheetEffectiveHours.TypeShare> e) -> e.getValue().hours())
                .reversed().thenComparing(e -> WaviDataMinimizer.named(labels.getOrDefault(e.getKey(), "")),
                        String.CASE_INSENSITIVE_ORDER));
        List<String> parts = new ArrayList<>();
        for (var holder : holders.subList(0, Math.min(holders.size(), TYPE_PEOPLE_LISTED))) {
            List<LocalDate> sorted = holder.getValue().dates().stream().sorted().toList();
            parts.add(labels.getOrDefault(holder.getKey(), "(unnamed)") + " " + plain(holder.getValue().hours()) + " h ("
                    + sorted.stream().limit(TYPE_PERSON_DATES_LISTED).map(String::valueOf)
                            .collect(java.util.stream.Collectors.joining(", "))
                    + (sorted.size() > TYPE_PERSON_DATES_LISTED ? ", and " + (sorted.size() - TYPE_PERSON_DATES_LISTED)
                            + " more" : "") + ")");
        }
        return ": " + String.join(", ", parts) + (holders.size() > TYPE_PEOPLE_LISTED
                ? ", and " + (holders.size() - TYPE_PEOPLE_LISTED) + " more people" : "");
    }

    /** One person's days with hours (the page's "worked days") in the range, by the result's measure. */
    static String daysWithHours(TimesheetEffectiveHours.Result view, TimesheetStatus measured, LocalDate from, LocalDate to) {
        long inRange = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
        return "Days with hours (the page's \"worked days\", any entry type" + (measured == null ? "" : ", "
                + measured.name() + " hours only") + "): " + view.daysWithHours(measured) + " of the " + inRange
                + " days from " + from + " to " + to + ".\n";
    }

    /** On a person's line: their days with hours and, when any day is not Work, their split by entry type. */
    static String personDays(TimesheetEffectiveHours.Result view, TimesheetStatus measured) {
        if (view == null || measured == TimesheetStatus.REJECTED) return "";
        var shares = view.byType(measured);
        String split = shares.isEmpty() ? ""
                : shares.keySet().stream().allMatch(type -> type == TimesheetEntryType.WORK) ? ", all Work entries"
                : ", by entry type: " + shares.entrySet().stream()
                        .map(entry -> entryTypeLabel(entry.getKey()) + " " + plain(entry.getValue().hours()) + " h on "
                                + days(entry.getValue().dates().size()))
                        .collect(java.util.stream.Collectors.joining(", "));
        return ", " + days(view.daysWithHours(measured)) + " with hours" + split;
    }

    /** The typed facts of {@link #personDays}: days with hours, and each entry type's hours and days when not all Work. */
    static List<Object> personDayFacts(TimesheetEffectiveHours.Result view, TimesheetStatus measured) {
        if (view == null || measured == TimesheetStatus.REJECTED) return List.of();
        List<Object> facts = new ArrayList<>(List.of("days with hours", view.daysWithHours(measured)));
        var shares = view.byType(measured);
        if (shares.keySet().stream().allMatch(type -> type == TimesheetEntryType.WORK)) {
            TimesheetEffectiveHours.TypeShare work = shares.get(TimesheetEntryType.WORK);
            if (work != null) facts.addAll(List.of("work hours", work.hours(), "work days", work.dates().size()));
            return facts;
        }
        shares.forEach((type, share) -> {
            String label = entryTypeLabel(type).toLowerCase(java.util.Locale.ROOT);
            facts.addAll(List.of(label + " hours", share.hours(), label + " days", share.dates().size()));
        });
        return facts;
    }

    /**
     * Which people, period and statuses a read covered, stated by the server so an answer never presents one person's
     * figure as the organization's (or a team's), or one period or status as another. Matching records of one person
     * under an organization-wide search are the organization's result for those filters, not an individual read.
     */
    static String population(VerifiedMyHrActor actor, WaviTool.Context context, Set<String> team, boolean delegated,
                             String status, String waitingOn, WaviToolArguments.DateRange period,
                             List<TimesheetResponse> matching) {
        String who;
        if (context != null && context.person() != null) {
            who = "one person (the person filter)";
        } else if (team != null) {
            who = "your current direct reports only (" + team.size() + (team.size() == 1 ? " person" : " people") + ")";
        } else if (actor.role() == UserRole.COMPANY_ADMIN) {
            who = "the whole organization (every employee's submitted timesheets) and your own";
        } else if (actor.role() == UserRole.HR) {
            who = "your own and your current direct reports'" + (delegated ? ", plus timesheets granted through Delegated Access" : "");
        } else {
            who = "your own" + (delegated ? ", plus timesheets granted through Delegated Access" : "");
        }
        long people = matching.stream().map(TimesheetResponse::employeeUserId).filter(java.util.Objects::nonNull).distinct().count();
        return "Population searched: " + who + "; period: " + (period == null ? "all periods" : period.from() + " to " + period.to()
                + " (timesheets whose period starts in it, as the Timesheets page filter)") + "; status: " + (status == null ? "any" : status)
                + (waitingOn == null ? "" : "; waiting on: " + waitingOn) + ". People with matching records: " + people
                + " - a figure below covers exactly this population, period and status, and a calendar-month Hours "
                + "Overview is not a payroll period total.\n";
    }

    /**
     * The user's own team: people whose current reporting manager (the Employees page's assignment) is the user. Applied
     * only when the question asks for it (reportsTo ME); otherwise the tool's full role scope stands.
     */
    private static Set<String> team(Sources sources, VerifiedMyHrActor actor, WaviToolArguments.Validated arguments) {
        if (!"ME".equals(arguments.text("reportsTo"))) return null;
        Set<String> team = new LinkedHashSet<>();
        managerIds(sources, actor).forEach((employee, manager) -> {
            if (actor.userId().equals(manager)) team.add(employee);
        });
        return team;
    }

    private static boolean reportsToUser(WaviToolArguments.Validated arguments, String userId, Set<String> team) {
        return team == null || (userId != null && team.contains(userId));
    }

    private static Map<String, String> managerIds(Sources sources, VerifiedMyHrActor actor) {
        Map<String, String> ids = managerIdsOrNull(sources, actor);
        return ids == null ? Map.of() : ids;
    }

    /** The reporting assignments of the people the user can see; null when they could not be read. */
    private static Map<String, String> managerIdsOrNull(Sources sources, VerifiedMyHrActor actor) {
        try {
            return sources.managerUserIds(actor);
        } catch (RuntimeException unreadable) {
            log.warn("MYHR_WAVI_RECORD_OPTIONAL read=managerUserIds failed={} at={} request={}",
                    unreadable.getClass().getSimpleName(), WaviAgentLoop.origin(unreadable), MyHrChatService.requestId());
            return null;
        }
    }

    /**
     * " | your direct reports: N (...)" on the user's own row: the people whose current reporting manager (the Employees
     * page's assignment) is the user, so a question about the user themself never reads a missing list as "none". HR's
     * list is their direct reports by definition (EmployeeManagementService#list); a Company Admin's are those whose
     * assignment names them. Unreadable assignments are said to be unreadable, never zero.
     */
    static String ownDirectReports(VerifiedMyHrActor actor, List<EmployeeSummaryResponse> listed,
                                   Map<String, String> managerIds) {
        if (actor.role() != UserRole.HR && managerIds == null) return " | your direct reports: could not be read right now";
        List<EmployeeSummaryResponse> reports = new ArrayList<>();
        for (EmployeeSummaryResponse person : listed) {
            if (person == null || person.userId() == null || actor.userId().equals(person.userId())) continue;
            if (actor.role() == UserRole.HR || actor.userId().equals(managerIds.get(person.userId()))) reports.add(person);
        }
        StringBuilder out = new StringBuilder(" | your direct reports: ").append(reports.size());
        if (!reports.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (EmployeeSummaryResponse report : reports.subList(0, Math.min(reports.size(), DIRECT_REPORTS_SHOWN))) {
                names.add(WaviDataMinimizer.person(report.userId(), report.name() == null ? "(no name recorded)" : report.name())
                        + (report.accountStatus() == null ? "" : " (" + label(report.accountStatus()) + ")"));
            }
            out.append(" (").append(String.join(", ", names))
                    .append(reports.size() > DIRECT_REPORTS_SHOWN ? ", " + (reports.size() - DIRECT_REPORTS_SHOWN) + " more" : "")
                    .append(')');
        }
        return out.toString();
    }

    private static final int DIRECT_REPORTS_SHOWN = 25;

    /**
     * A manager as a verified person: "you" when the assignment names the signed-in user, the listed person's name when
     * it names someone on the list; the recorded display name (which may be a login ID) is kept beside it so the user's
     * wording can be matched. Unverified assignments keep the display name only.
     */
    /** The user's own reporting manager as My Profile shows them: "Name (Role)", or the name alone when no role is on record. */
    static String asOnMyProfile(String manager, String roleLabel) {
        return roleLabel == null || roleLabel.isBlank() ? manager : manager + " (" + roleLabel.strip() + ")";
    }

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
    /** The result with an aggregate summary (counts and labels only, no person's record) the model may state. */
    static WaviToolResult withSummary(WaviToolResult result, String summary) {
        if (result == null || result.evidence() == null) return result;
        return new WaviToolResult(result.kind(), result.text(), result.pageKeys(), result.reasonCode(), result.policyQuery(),
                result.facts(), result.evidence().withShareableSummary(summary));
    }

    /**
     * I-983 requests counted by DocumentRequestWorkflow step and status, with how many wait on the user: numbers and
     * workflow labels only, never a name, comment, file or history detail.
     */
    static String i983Summary(VerifiedMyHrActor actor, List<DocumentRequestResponse> requests, int notStarted) {
        Map<DocumentRequestWorkflow.Step, Integer> open = new java.util.EnumMap<>(DocumentRequestWorkflow.Step.class);
        int closed = 0;
        int mine = 0;
        int overdue = 0;
        for (DocumentRequestResponse request : requests) {
            DocumentRequestWorkflow.Step step = documentStep(request);
            if (!DocumentRequestWorkflow.isOpen(step)) {
                closed++;
                continue;
            }
            open.merge(step, 1, Integer::sum);
            if (documentWaiter(actor, request) == Waiter.ME) mine++;
            if (request.overdue()) overdue++;
        }
        return "I-983 requests matching: " + requests.size() + "; form not uploaded yet: " + notStarted
                + counts(requests, request -> request.status() == null ? null : request.status().name(), "by status")
                + (open.isEmpty() ? "" : "; open by next step: " + steps(open))
                + "; closed: " + closed + "; overdue open: " + overdue + "; waiting on you: " + mine + ".";
    }

    /** Notification counts by type, related record and read state: no title, message or name. */
    static String notificationSummary(List<com.waypoint.entity.Notification> items, long unread) {
        List<com.waypoint.entity.Notification> unreadItems = items.stream()
                .filter(item -> !Boolean.TRUE.equals(item.getIsRead())).toList();
        String newest = items.stream().map(com.waypoint.entity.Notification::getCreatedAt).filter(java.util.Objects::nonNull)
                .max(LocalDateTime::compareTo).map(time -> "; newest created " + time.toLocalDate()).orElse("");
        String oldest = items.stream().map(com.waypoint.entity.Notification::getCreatedAt).filter(java.util.Objects::nonNull)
                .min(LocalDateTime::compareTo).map(time -> "; oldest shown created " + time.toLocalDate()).orElse("");
        return "Unread notifications: " + unread + "; recent notifications shown: " + items.size()
                + counts(items, item -> item.getNotificationType() == null ? null : item.getNotificationType().name(), "by type")
                + counts(unreadItems, item -> item.getNotificationType() == null ? null : item.getNotificationType().name(),
                        "unread shown by type")
                + counts(items, item -> safeLabel(item.getRelatedEntityType()), "by related record type")
                + newest + oldest + ".";
    }

    /** A system label (an enum-like code), or null for anything that could be free text. */
    private static String safeLabel(String value) {
        return value != null && value.matches("[A-Za-z_]{1,40}") ? value.toUpperCase(java.util.Locale.ROOT) : null;
    }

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
        return value == null ? null : readable(value.name());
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
    /** Whom production's PayrollReadinessService serves: HR, Company Admin, or an employee holding View payroll readiness. */
    private static boolean readinessViewer(Sources sources, VerifiedMyHrActor actor) {
        if (reviewer(actor)) return true;
        var capabilities = sources.delegatedCapabilities(actor);
        return capabilities != null && capabilities.contains(OrganizationAccessService.Permission.PAYROLL_READINESS_VIEW);
    }

    /** An employee's first readiness page; the service checks the grant again, and a refusal leaves only the schedule. */
    private static com.waypoint.dto.myhr.PayrollReadinessResponse delegatedPayrollPage(Sources sources,
            VerifiedMyHrActor actor, YearMonth month, String search, String readiness, String responsibility) {
        try {
            return readPayrollPage(sources, actor, month, search, readiness, responsibility, 0, PAYROLL_PAGE);
        } catch (com.waypoint.exception.ForbiddenException refused) {
            return null;
        }
    }

    /** The Payroll Readiness page, when the My HR menu shows it to this user. */
    private static List<String> readinessPages(Sources sources, VerifiedMyHrActor actor) {
        return MyHrConversationIntents.Page.PAYROLL_READINESS.availableTo(actor.role(), sources.delegatedCapabilities(actor))
                ? List.of(MyHrConversationIntents.Page.PAYROLL_READINESS.name()) : List.of();
    }

    private static <T> T quietlyOne(java.util.function.Supplier<T> read) {
        return read.get();
    }

    private static List<String> pages(VerifiedMyHrActor actor, MyHrConversationIntents.Page page) {
        return page.availableTo(actor.role()) ? List.of(page.name()) : List.of();
    }
}
