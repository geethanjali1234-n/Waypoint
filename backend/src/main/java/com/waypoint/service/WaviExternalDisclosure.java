package com.waypoint.service;

import com.waypoint.enums.UserRole;

import java.util.Map;
import java.util.Set;

/**
 * The single place that decides what part of a tool result may be sent to an external AI provider. Permission to see
 * data in Waypoint is not permission to transmit it to Anthropic, so every result is classified by the tool and the
 * (validated) field it answered, never by what the model asks for:
 *
 * <ul>
 *   <li>{@link Level#PUBLIC}: fixed, role-wide Waypoint text; always sendable.</li>
 *   <li>{@link Level#RECORDS}: facts about work (periods, statuses, hours, counts) with no person's name and no
 *       identifier; sendable once the organization authorized external record processing, and always scrubbed by
 *       {@link WaviDataMinimizer}.</li>
 *   <li>{@link Level#NAMED}: the answer names people (a manager, a team member, who is waiting). Sendable only when the
 *       organization ALSO authorized sending person names
 *       ({@link ExternalRecordProcessingAuthorization#permitsPersonNames}).</li>
 *   <li>{@link Level#LOCAL_ONLY}: login IDs and personal details (own phone, personal e-mail, address). Never sent; the
 *       model gets a placeholder and the result is shown to the user as it is. Employee IDs and work e-mails inside
 *       sendable results are sent only as placeholders ({@link WaviDataMinimizer#withValuePlaceholders}).</li>
 * </ul>
 *
 * Fail closed: a tool or field this table does not know is LOCAL_ONLY, and a test asserts every registered tool is
 * classified. The table is data about Waypoint's own tools and fields, not a reading of the user's wording.
 */
final class WaviExternalDisclosure {

    enum Level { PUBLIC, RECORDS, NAMED, LOCAL_ONLY }

    private WaviExternalDisclosure() {
    }

    private static final Set<String> PUBLIC_TOOLS = Set.of(WaviAgentTools.KNOWLEDGE_BASE_HELP, WaviTools.OPEN_PAGE, WaviTools.WORKFLOW_HELP,
            WaviTools.EXPLAIN_TERM, WaviTools.GET_PAYROLL_SCHEDULE,
            WaviTools.UNSUPPORTED_REQUEST, WaviTools.GENERAL_HELP, WaviTools.POLICY_QUESTION, WaviTools.CLARIFY,
            WaviTools.OUT_OF_SCOPE);
    private static final Set<String> RECORD_TOOLS = Set.of(WaviTools.GET_REQUESTABLE_DOCUMENTS, WaviAgentTools.CHECK_PERSON_IN_SCOPE, WaviAgentTools.LIST_POLICY_CATALOG,
            WaviAgentTools.GET_WORK_TOTALS,
            WaviTools.GET_MY_TIMESHEETS, WaviTools.LIST_MY_TIMESHEETS,
            WaviTools.GET_MY_REQUESTS, WaviTools.LIST_MY_REQUESTS, WaviTools.GET_PEOPLE_SUMMARY, WaviTools.GET_MY_ROLE);
    /**
     * Results that name people. The five record tools are here too: they hold names (sent only as handles) and private
     * values (sent only as placeholders Waypoint fills in), under the organization's Wavy AI approval.
     */
    private static final Set<String> NAMED_TOOLS = Set.of(WaviAgentTools.LIST_PEOPLE, WaviTools.GET_DIRECT_REPORTS, WaviTools.GET_TEAM_TIMESHEETS,
            WaviTools.GET_MY_REVIEW_HISTORY, WaviTools.FIND_PEOPLE, WaviTools.GET_PAYROLL_READINESS,
            WaviTools.ANALYZE_TEAM_HOURS, WaviTools.GET_ORGANIZATION_OVERVIEW, WaviRecordTools.GET_PEOPLE,
            WaviRecordTools.GET_TIMESHEETS, WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS, WaviRecordTools.GET_DOCUMENT_REQUESTS,
            WaviRecordTools.GET_PAYROLL, WaviRecordTools.GET_AUDIT_HISTORY, WaviRecordTools.GET_TIMESHEET_COVERAGE,
            WaviRecordTools.GET_ORGANIZATION_ACCESS, WaviRecordTools.GET_ORGANIZATION_SETTINGS,
            WaviRecordTools.GET_COMPENSATION, WaviRecordTools.GET_EMPLOYEE_HOURS_REPORT);

    /**
     * Per tool, the argument values (of its "field" argument) that put the answer in a stricter level. Work facts (job
     * title, role, manager, employee ID, work e-mail, start date, account status, the profile summary) go to the provider
     * under the organization's Wavy AI approval so the answer is the model's own; identifiers and contact values in them
     * never leave Waypoint, because they are sent as placeholders the server fills in afterwards
     * ({@link WaviDataMinimizer#withValuePlaceholders}), and names as handles. Login IDs, account and organization
     * details, and the user's own phone, personal e-mail, address and employment type stay LOCAL_ONLY (the default).
     */
    private static final Map<String, Map<String, Level>> FIELD_LEVELS = Map.of(
            WaviTools.GET_MY_PROFILE_FIELD, Map.ofEntries(
                    Map.entry("NAME", Level.NAMED), Map.entry("FIRST_NAME", Level.NAMED), Map.entry("LAST_NAME", Level.NAMED),
                    Map.entry("REPORTING_MANAGER", Level.NAMED), Map.entry("PROFILE", Level.NAMED),
                    Map.entry("EMPLOYEE_ID", Level.RECORDS), Map.entry("WORK_EMAIL", Level.RECORDS),
                    Map.entry("JOB_TITLE", Level.RECORDS), Map.entry("DEPARTMENT", Level.RECORDS)),
            // Only the fixed pay and leave-balance replies, which carry no value, stay public.
            WaviTools.UNSUPPORTED_FIELD, Map.of("PAY", Level.PUBLIC, "LEAVE_BALANCE", Level.PUBLIC),
            WaviTools.GET_TEAM_MEMBER, Map.of(
                    "JOB_TITLE", Level.NAMED, "ROLE", Level.NAMED, "REPORTING_MANAGER", Level.NAMED,
                    "EMPLOYEE_ID", Level.NAMED, "WORK_EMAIL", Level.NAMED, "SUMMARY", Level.NAMED,
                    "START_DATE", Level.NAMED, "ACCOUNT_STATUS", Level.NAMED, "ACCOUNT_CREATED", Level.NAMED));

    /**
     * @param tool      the registry name
     * @param arguments the VALIDATED arguments the tool ran with (never the model's raw input)
     */
    static Level classify(String tool, Map<String, Object> arguments, UserRole role) {
        if (tool == null) return Level.LOCAL_ONLY;
        // Field-level disclosure: notifications, I-983 workflows and the two reports carry their free text (messages,
        // reasons, details, file names) and identifiers only as values Waypoint fills in, and people as handles, so their
        // structured facts are NAMED records like every other record tool's.
        if (WaviRecordTools.GET_NOTIFICATIONS.equals(tool) || WaviRecordTools.GET_I983_WORKFLOWS.equals(tool)
                || WaviRecordTools.GET_WORKFORCE_REPORT.equals(tool) || WaviRecordTools.GET_TIMESHEET_REPORT.equals(tool)) return Level.NAMED;
        if (PUBLIC_TOOLS.contains(tool)) return Level.PUBLIC;
        if (RECORD_TOOLS.contains(tool)) return Level.RECORDS;
        if (NAMED_TOOLS.contains(tool)) return Level.NAMED;
        Object field = arguments == null ? null : arguments.get("field");
        Map<String, Level> byField = FIELD_LEVELS.get(tool);
        if (byField != null) {
            return field == null ? Level.LOCAL_ONLY : byField.getOrDefault(String.valueOf(field), Level.LOCAL_ONLY);
        }
        if (WaviTools.GET_REVIEW_QUEUE.equals(tool)) {
            return arguments != null && "LIST".equals(String.valueOf(arguments.get("detail"))) ? Level.NAMED : Level.RECORDS;
        }
        if (WaviTools.GET_MY_PENDING_WORK.equals(tool)) {
            // A reviewer's pending work names the people waiting; an employee's names only themselves.
            return role == UserRole.EMPLOYEE ? Level.RECORDS : Level.NAMED;
        }
        return Level.LOCAL_ONLY;
    }

    /**
     * Whether a result of this level may go to the provider for this organization and role, with person handles
     * unavailable (the older, stricter reading: names then need their own approval).
     */
    static boolean sendable(Level level, String organizationId, UserRole role, ExternalRecordProcessingAuthorization authorization) {
        return sendable(level, organizationId, role, authorization, false);
    }

    /**
     * @param handlesActive person names in the result are replaced by opaque handles before it is sent
     *                      ({@link WaviPersonHandles}). Handles keep the NAMES (and what derives from them) inside
     *                      Waypoint, but the records behind them remain personal data under the organization's record
     *                      approval, so NAMED results still need that approval. Without handles, names need their own.
     */
    static boolean sendable(Level level, String organizationId, UserRole role, ExternalRecordProcessingAuthorization authorization,
                            boolean handlesActive) {
        return switch (level) {
            case PUBLIC -> true;
            case RECORDS -> authorization.permits(organizationId, role);
            case NAMED -> authorization.permits(organizationId, role)
                    && (handlesActive || authorization.permitsPersonNames(organizationId, role));
            case LOCAL_ONLY -> false;
        };
    }
}
