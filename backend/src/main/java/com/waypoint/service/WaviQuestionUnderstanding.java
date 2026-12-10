package com.waypoint.service;

import com.waypoint.enums.UserRole;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Small, server-derived description of a Wavi request. It is deliberately not a second router and never grants
 * access: the validated tool name and arguments remain the execution authority. Its purpose is to give continuations,
 * semantic routing and the chat service one stable vocabulary for the domain, operation, subject, selected period,
 * metric and safe filters of a question.
 *
 * <p>Each turn holds ONE interpretation in this vocabulary: {@link #asked} (the question frame's reading) until a
 * validated decision replaces it with {@link #from} (what the decided tool and its schema-checked arguments answer).
 */
record WaviQuestionUnderstanding(Domain domain, Operation operation, Subject subject, Period period, Metric metric,
                                 Map<String, Object> filters, boolean needsClarification) {

    enum Domain { TIMESHEET, PROFILE, DOCUMENT_REQUEST, REQUEST, REVIEW_QUEUE, PEOPLE, POLICY, WORKFLOW, NAVIGATION, GENERAL, UNKNOWN }
    enum Operation { GET, LIST, COUNT, CALCULATE, EXPLAIN, NAVIGATE, CLARIFY, UNSUPPORTED, UNKNOWN }
    enum Subject { VERIFIED_USER, AUTHORIZED_SCOPE, ROLE_DEPENDENT, APPLICATION, NONE }
    enum Period { NONE, LATEST, DAY, WEEK, MONTH, RANGE }
    enum Metric { NONE, STATUS, HOURS, DAILY_HOURS, SUBMISSION_DATE, PERIOD, SUMMARY }

    WaviQuestionUnderstanding {
        domain = domain == null ? Domain.UNKNOWN : domain;
        operation = operation == null ? Operation.UNKNOWN : operation;
        subject = subject == null ? Subject.NONE : subject;
        period = period == null ? Period.NONE : period;
        metric = metric == null ? Metric.NONE : metric;
        filters = filters == null ? Map.of() : Map.copyOf(filters);
    }

    static WaviQuestionUnderstanding from(String tool, Map<String, Object> arguments, LocalDate referenceDate) {
        Map<String, Object> safe = safeFilters(arguments);
        if (tool == null) return new WaviQuestionUnderstanding(Domain.UNKNOWN, Operation.UNKNOWN, Subject.NONE,
                Period.NONE, Metric.NONE, safe, false);
        return switch (tool) {
            case WaviTools.GET_MY_TIMESHEETS -> new WaviQuestionUnderstanding(Domain.TIMESHEET,
                    detail(arguments) == Metric.HOURS || detail(arguments) == Metric.DAILY_HOURS ? Operation.CALCULATE : Operation.GET,
                    Subject.VERIFIED_USER, period(arguments), detail(arguments), safe, false);
            case WaviTools.LIST_MY_TIMESHEETS -> new WaviQuestionUnderstanding(Domain.TIMESHEET, Operation.LIST,
                    Subject.VERIFIED_USER, period(arguments), Metric.SUMMARY, safe, false);
            case WaviTools.GET_TEAM_TIMESHEETS -> new WaviQuestionUnderstanding(Domain.TIMESHEET,
                    "HOURS".equals(value(arguments, "detail")) ? Operation.CALCULATE : Operation.LIST,
                    Subject.AUTHORIZED_SCOPE, period(arguments), "HOURS".equals(value(arguments, "detail"))
                            ? Metric.HOURS : Metric.SUMMARY, safe, false);
            case WaviTools.GET_MY_PROFILE_FIELD, WaviTools.GET_MY_ROLE -> new WaviQuestionUnderstanding(Domain.PROFILE,
                    Operation.GET, Subject.VERIFIED_USER, Period.NONE, Metric.NONE, safe, false);
            case WaviTools.GET_MY_REQUESTS, WaviTools.LIST_MY_REQUESTS -> new WaviQuestionUnderstanding(
                    "PROFILE_CHANGE".equals(value(arguments, "kind")) ? Domain.PROFILE : Domain.DOCUMENT_REQUEST,
                    tool.equals(WaviTools.LIST_MY_REQUESTS) ? Operation.LIST : Operation.GET,
                    Subject.VERIFIED_USER, Period.NONE, Metric.STATUS, safe, false);
            case WaviTools.GET_MY_PENDING_WORK -> new WaviQuestionUnderstanding(Domain.WORKFLOW,
                    Operation.LIST, Subject.ROLE_DEPENDENT, Period.NONE, Metric.SUMMARY, safe, false);
            case WaviTools.GET_REVIEW_QUEUE -> new WaviQuestionUnderstanding(Domain.REVIEW_QUEUE,
                    "LIST".equals(value(arguments, "detail")) ? Operation.LIST : Operation.COUNT,
                    Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.SUMMARY, safe, false);
            case WaviTools.GET_MY_REVIEW_HISTORY ->
                    new WaviQuestionUnderstanding(Domain.REVIEW_QUEUE, "COUNT".equals(value(arguments, "detail"))
                            ? Operation.COUNT : Operation.LIST, Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.SUMMARY, safe, false);
            case WaviTools.GET_DIRECT_REPORTS, WaviTools.GET_TEAM_MEMBER, WaviTools.GET_PEOPLE_SUMMARY ->
                    new WaviQuestionUnderstanding(Domain.PEOPLE, WaviTools.GET_PEOPLE_SUMMARY.equals(tool) ? Operation.COUNT
                            : Operation.GET, Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.SUMMARY, safe, false);
            case WaviTools.POLICY_QUESTION -> new WaviQuestionUnderstanding(Domain.POLICY, Operation.EXPLAIN,
                    Subject.APPLICATION, Period.NONE, Metric.NONE, safe, false);
            case WaviTools.WORKFLOW_HELP, WaviTools.EXPLAIN_TERM -> new WaviQuestionUnderstanding(Domain.WORKFLOW,
                    Operation.EXPLAIN, Subject.APPLICATION, Period.NONE, Metric.NONE, safe, false);
            case WaviTools.OPEN_PAGE -> new WaviQuestionUnderstanding(Domain.NAVIGATION, Operation.NAVIGATE,
                    Subject.APPLICATION, Period.NONE, Metric.NONE, safe, false);
            case WaviTools.CLARIFY -> new WaviQuestionUnderstanding(clarificationDomain(arguments), Operation.CLARIFY, Subject.NONE,
                    Period.NONE, Metric.NONE, safe, true);
            case WaviTools.UNSUPPORTED_FIELD, WaviTools.UNSUPPORTED_REQUEST, WaviTools.OUT_OF_SCOPE ->
                    new WaviQuestionUnderstanding(Domain.UNKNOWN, Operation.UNSUPPORTED, Subject.NONE, Period.NONE,
                            Metric.NONE, safe, false);
            default -> new WaviQuestionUnderstanding(Domain.GENERAL, Operation.EXPLAIN, Subject.APPLICATION,
                    Period.NONE, Metric.NONE, safe, false);
        };
    }

    /** Domains whose answers are the user's own or their authorized scope's records. */
    private static final java.util.Set<Domain> RECORD_DOMAINS = java.util.EnumSet.of(Domain.TIMESHEET, Domain.PROFILE,
            Domain.DOCUMENT_REQUEST, Domain.REQUEST, Domain.REVIEW_QUEUE, Domain.PEOPLE);
    /**
     * Domains of workflow records - timesheets, requests, document requests and the work waiting for review - as
     * opposed to profile and people facts, which have their own routes, people fallback and verified capability prompt.
     */
    private static final java.util.Set<Domain> WORKFLOW_RECORD_DOMAINS = java.util.EnumSet.of(Domain.TIMESHEET,
            Domain.DOCUMENT_REQUEST, Domain.REQUEST, Domain.REVIEW_QUEUE);
    /** Operations that read records, rather than explain, navigate, clarify or refuse. */
    private static final java.util.Set<Operation> RECORD_OPERATIONS = java.util.EnumSet.of(Operation.GET, Operation.LIST,
            Operation.COUNT, Operation.CALCULATE);

    /**
     * What a message asks for, read by the existing deterministic question frame ({@link WaviQuestionFrame}) and stated
     * in this record's vocabulary, before any tool has answered. It is a translation of the frame, not another parser.
     * It is the turn's interpretation until a validated decision (a router or agent decision that passed the tool's
     * schema and the role gate, see {@link #from}) replaces it. It never grants access and never names a person.
     *
     * <p>A short follow-up that names no business subject of its own ("how many of them?") keeps the domain, subject
     * and period of the previous verified answer, with the operation it asks for itself.
     */
    static WaviQuestionUnderstanding asked(WaviQuestionFrame frame, WaviQuestionUnderstanding previous) {
        if (frame == null) return new WaviQuestionUnderstanding(Domain.UNKNOWN, Operation.UNKNOWN, Subject.NONE,
                Period.NONE, Metric.NONE, Map.of(), false);
        Domain domain = askedDomain(frame);
        Operation operation = askedOperation(frame, domain);
        Subject subject = askedSubject(frame, domain, operation);
        Period period = frame.selection() == WaviQuestionFrame.Selection.LATEST
                || frame.selection() == WaviQuestionFrame.Selection.LATEST_SUBMITTED ? Period.LATEST : Period.NONE;
        Metric metric = frame.has(WaviQuestionFrame.Concept.HOURS) ? Metric.HOURS
                : frame.selection() == WaviQuestionFrame.Selection.LATEST_SUBMITTED ? Metric.SUBMISSION_DATE
                : frame.answer() == WaviQuestionFrame.AnswerType.STATUS || frame.answer() == WaviQuestionFrame.AnswerType.YES_NO
                ? Metric.STATUS : operation == Operation.LIST ? Metric.SUMMARY : Metric.NONE;
        Map<String, Object> filters = new LinkedHashMap<>();
        switch (frame.selection()) {
            case APPROVED, REJECTED, PENDING, OPEN, COMPLETED -> filters.put("status", frame.selection().name());
            default -> { }
        }
        if (previous != null && frame.contextual() && !frame.independent() && domain == Domain.UNKNOWN
                && RECORD_DOMAINS.contains(previous.domain())) {
            domain = previous.domain();
            if (subject == Subject.NONE) subject = previous.subject();
            if (period == Period.NONE) period = previous.period();
            if (operation == Operation.UNKNOWN) operation = previous.operation();
            if (filters.isEmpty() && previous.filters().get("status") != null) filters.put("status", previous.filters().get("status"));
        }
        return new WaviQuestionUnderstanding(domain, operation, subject, period, metric, filters, false);
    }

    /** Whether this asks to read the user's own or their authorized scope's records (not a rule, how-to or page). */
    boolean recordLookup() {
        return RECORD_DOMAINS.contains(domain) && RECORD_OPERATIONS.contains(operation)
                && (subject == Subject.VERIFIED_USER || subject == Subject.AUTHORIZED_SCOPE || subject == Subject.ROLE_DEPENDENT);
    }

    /** A record lookup of workflow records: timesheets, requests, document requests or work waiting for review. */
    boolean workflowRecordLookup() {
        return recordLookup() && WORKFLOW_RECORD_DOMAINS.contains(domain);
    }

    /**
     * Whether the question names the kind of record it asks about (timesheets, requests, document requests) rather than
     * waiting work in general ("my pending items"), which the grouped pending-work answer covers in every meaning.
     */
    boolean namesRecordType() {
        return domain == Domain.TIMESHEET || domain == Domain.DOCUMENT_REQUEST || domain == Domain.REQUEST;
    }

    /** One registered tool and its arguments, named by an interpretation. */
    record Decision(String tool, Map<String, Object> arguments) {
    }

    /**
     * The one tool and arguments this interpretation asks for, for the verified role - the inverse of {@link #from} -
     * or null when it does not determine one: an unknown or ambiguous domain (a "request" that may be a profile change
     * or a document request), an operation that needs a period, a person or a field it does not carry, a people
     * question it cannot tell apart, or an Employee asking about other people. Waiting work whose owner is unstated is
     * the role's own meaning: an Employee's own records, a reviewer's review queue.
     *
     * <p>It grants nothing: the decision still passes the tool's schema and role gate, and the tool reads only what
     * the verified actor may see.
     */
    Decision decision(UserRole role, boolean ownershipStated) {
        boolean reviewer = role == UserRole.HR || role == UserRole.COMPANY_ADMIN;
        Object asked = filters.get("status");
        String status = asked == null ? null : asked.toString();
        if (operation == Operation.NAVIGATE) {
            String page = switch (domain) {
                case TIMESHEET -> "TIMESHEETS";
                case DOCUMENT_REQUEST -> "DOCUMENT_REQUESTS";
                case PEOPLE -> reviewer ? "EMPLOYEES" : null;
                default -> null;
            };
            return page == null ? null : new Decision(WaviTools.OPEN_PAGE, Map.of("page", page));
        }
        if (!recordLookup()) return null;
        // Own records only when the question states the ownership ("my timesheets", or a follow-up of an answer about
        // them). A bare first person ("how many do I still have to review", "sitting with me") names the actor, not
        // the owner: no decision is made from it and the existing routes and clarifications keep the turn.
        boolean own = (subject == Subject.VERIFIED_USER && ownershipStated) || (subject == Subject.ROLE_DEPENDENT && !reviewer);
        boolean queue = subject == Subject.ROLE_DEPENDENT && reviewer;
        boolean scope = subject == Subject.AUTHORIZED_SCOPE && reviewer;
        boolean many = operation == Operation.LIST || operation == Operation.COUNT;
        String detail = operation == Operation.COUNT ? "COUNT" : "LIST";
        switch (domain) {
            case TIMESHEET -> {
                String filter = timesheetStatus(status);
                if (status != null && filter == null) return null;
                if (queue && operation != Operation.CALCULATE) {
                    return new Decision(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", detail));
                }
                if (scope && (many || filter != null)) {
                    return new Decision(WaviTools.GET_TEAM_TIMESHEETS, filter == null ? Map.of() : Map.of("status", filter));
                }
                if (own && operation == Operation.GET && period == Period.LATEST) {
                    return new Decision(WaviTools.GET_MY_TIMESHEETS, Map.of("period", "LATEST",
                            "detail", metric == Metric.SUBMISSION_DATE ? "SUBMISSION_DATE" : "STATUS"));
                }
                if (own && period == Period.NONE && (many || (operation == Operation.GET && filter != null))) {
                    return new Decision(WaviTools.LIST_MY_TIMESHEETS, filter == null ? Map.of() : Map.of("status", filter));
                }
                return null;
            }
            case DOCUMENT_REQUEST -> {
                String filter = requestStatus(status);
                if (status != null && filter == null) return null;
                if (queue && operation != Operation.CALCULATE) {
                    return new Decision(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "DOCUMENT_REQUESTS", "detail", detail));
                }
                if (own && operation == Operation.GET && filter == null) {
                    return new Decision(WaviTools.GET_MY_REQUESTS, Map.of("kind", "DOCUMENT_REQUEST"));
                }
                if (own && (many || filter != null)) {
                    return new Decision(WaviTools.LIST_MY_REQUESTS, filter == null ? Map.of("kind", "DOCUMENT_REQUEST")
                            : Map.of("kind", "DOCUMENT_REQUEST", "status", filter));
                }
                return null;
            }
            case PEOPLE -> {
                // A count of the people a reviewer may see; a narrower people count (direct reports, a status) is not
                // determined by the interpretation alone.
                return reviewer && operation == Operation.COUNT && subject == Subject.AUTHORIZED_SCOPE && status == null
                        ? new Decision(WaviTools.GET_PEOPLE_SUMMARY, Map.of()) : null;
            }
            default -> {
                return null;
            }
        }
    }

    private static String timesheetStatus(String selection) {
        if (selection == null) return null;
        return switch (selection) {
            case "APPROVED" -> "APPROVED";
            case "REJECTED" -> "REJECTED";
            case "PENDING", "OPEN" -> "SUBMITTED";
            default -> null;
        };
    }

    private static String requestStatus(String selection) {
        if (selection == null) return null;
        return switch (selection) {
            case "APPROVED", "COMPLETED" -> "COMPLETED";
            case "REJECTED" -> "REJECTED";
            case "PENDING", "OPEN" -> "OPEN";
            default -> null;
        };
    }

    /**
     * Whether {@code decided} - the meaning of a tool call read back by {@link #from} from its schema-validated
     * arguments, the same reading a validated router decision gets - answers this interpretation: the same business
     * domain (or, for a reviewer's waiting work, their review queue), the subject resolved for the verified role, a
     * compatible operation (a list tool states its count), the status asked for, and the period and answer detail
     * asked for. Anything it cannot show agrees is a disagreement: the caller keeps the existing route or clarification.
     */
    boolean agrees(WaviQuestionUnderstanding decided, UserRole role) {
        if (decided == null) return false;
        if (operation == Operation.NAVIGATE || decided.operation() == Operation.NAVIGATE) {
            return operation == decided.operation();
        }
        if (!recordLookup() || !decided.recordLookup()) return false;
        boolean reviewer = role == UserRole.HR || role == UserRole.COMPANY_ADMIN;
        Subject wanted = subject == Subject.ROLE_DEPENDENT ? (reviewer ? Subject.AUTHORIZED_SCOPE : Subject.VERIFIED_USER) : subject;
        if (decided.subject() != wanted) return false;
        boolean queue = decided.domain() == Domain.REVIEW_QUEUE;
        boolean sameDomain = queue ? subject == Subject.ROLE_DEPENDENT && reviewer
                : decided.domain() == domain || (requestDomain(domain) && requestDomain(decided.domain()));
        if (!sameDomain) return false;
        boolean statusAsked = filters.get("status") != null;
        boolean operationAgrees = decided.operation() == operation
                || (operation == Operation.COUNT && decided.operation() == Operation.LIST)
                || (operation == Operation.GET && decided.operation() == Operation.LIST && statusAsked);
        if (!operationAgrees) return false;
        // The queue holds only waiting work, so it carries the waiting status itself; elsewhere the status is kept.
        if (!queue && statusAsked != (decided.filters().get("status") != null)) return false;
        if (period != Period.NONE && decided.period() != period) return false;
        return metric != Metric.SUBMISSION_DATE || decided.metric() == Metric.SUBMISSION_DATE;
    }

    /** Requests of either kind, as {@link #from} (PROFILE for profile changes) and {@link #asked} (REQUEST) name them. */
    private static boolean requestDomain(Domain domain) {
        return domain == Domain.REQUEST || domain == Domain.DOCUMENT_REQUEST || domain == Domain.PROFILE;
    }

    /**
     * Why an answer from {@code answered} (the understanding of the tool and arguments a route chose) contradicts this
     * interpretation, or null when it does not. Only contradictions the question states count: a named record type
     * (timesheets vs requests), records the user owns ({@code statedOwn}: "my timesheets") answered with other
     * people's, a team or organization scope ({@code statedScope}) answered with the user's own, or a reviewer's
     * waiting work of unstated owner answered with their own records. What the interpretation leaves open is no
     * conflict.
     */
    String conflict(WaviQuestionUnderstanding answered, UserRole role, boolean statedOwn, boolean statedScope) {
        if (answered == null || !workflowRecordLookup() || !answered.recordLookup()) return null;
        if (namesRecordType() && ((domain == Domain.TIMESHEET && requestDomain(answered.domain()))
                || (requestDomain(domain) && answered.domain() == Domain.TIMESHEET))) {
            return "domain";
        }
        boolean reviewer = role == UserRole.HR || role == UserRole.COMPANY_ADMIN;
        if (statedOwn && subject == Subject.VERIFIED_USER && answered.subject() == Subject.AUTHORIZED_SCOPE) return "subject-own";
        if (statedScope && subject == Subject.AUTHORIZED_SCOPE && answered.subject() == Subject.VERIFIED_USER) return "subject-scope";
        if (reviewer && subject == Subject.ROLE_DEPENDENT && answered.subject() == Subject.VERIFIED_USER) return "subject-role";
        return null;
    }

    /** A compact code for logs: domain/operation/subject. Never the question or a value. */
    String code() {
        return domain + "/" + operation + "/" + subject;
    }

    private static Domain askedDomain(WaviQuestionFrame frame) {
        if (frame.has(WaviQuestionFrame.Concept.POLICY)) return Domain.POLICY;
        if (frame.has(WaviQuestionFrame.Concept.KNOWLEDGE_BASE)) return Domain.WORKFLOW;
        if (frame.has(WaviQuestionFrame.Concept.DOCUMENT_REQUEST)) return Domain.DOCUMENT_REQUEST;
        if (frame.has(WaviQuestionFrame.Concept.PROFILE_CHANGE) || frame.has(WaviQuestionFrame.Concept.REQUEST)) {
            return Domain.REQUEST;
        }
        if (frame.has(WaviQuestionFrame.Concept.TIMESHEET) || frame.has(WaviQuestionFrame.Concept.HOURS)) return Domain.TIMESHEET;
        if (frame.has(WaviQuestionFrame.Concept.APPROVAL)) return Domain.REVIEW_QUEUE;
        if (frame.has(WaviQuestionFrame.Concept.PEOPLE)) return Domain.PEOPLE;
        if (frame.has(WaviQuestionFrame.Concept.MANAGER) || frame.has(WaviQuestionFrame.Concept.PROFILE)) return Domain.PROFILE;
        if (frame.has(WaviQuestionFrame.Concept.ORGANIZATION)) return Domain.GENERAL;
        return Domain.UNKNOWN;
    }

    private static Operation askedOperation(WaviQuestionFrame frame, Domain domain) {
        // A rule ("how many hours can I log?", "what happens if ...") is explained, never looked up.
        if (frame.rule() || domain == Domain.POLICY) return Operation.EXPLAIN;
        // A task for Wavi ("can you draft a note to my team") is neither a lookup nor an explanation.
        if (frame.task()) return Operation.UNKNOWN;
        boolean hours = frame.has(WaviQuestionFrame.Concept.HOURS);
        return switch (frame.answer()) {
            case COUNT, PEOPLE_COUNT -> hours ? Operation.CALCULATE : Operation.COUNT;
            case PERSON -> domain == Domain.PEOPLE ? Operation.LIST : Operation.GET;
            case LIST, EXPAND, WHICH -> Operation.LIST;
            case STATUS, YES_NO, DETAIL -> hours ? Operation.CALCULATE : Operation.GET;
            case REASON, INSTRUCTION, SOURCE -> Operation.EXPLAIN;
            case LOCATION -> Operation.NAVIGATE;
        };
    }

    private static Subject askedSubject(WaviQuestionFrame frame, Domain domain, Operation operation) {
        if (domain == Domain.POLICY || domain == Domain.WORKFLOW
                || (operation == Operation.EXPLAIN && frame.answer() != WaviQuestionFrame.AnswerType.REASON)) {
            return Subject.APPLICATION;
        }
        // Waiting work whose owner the sentence does not state ("what's pending?", "the timesheets waiting on my
        // decision"): their own submissions for an Employee, the items assigned for their review for a reviewer -
        // grammar alone cannot tell which, so the subject depends on the verified role (see routerContext(role)).
        // "My timesheets waiting for approval" states it: the first person owns the records, so they are the user's.
        // People asked for ("which employees have ...", "who has ...") state the owners: other people, read within
        // the user's authorized scope.
        boolean peopleAsked = frame.has(WaviQuestionFrame.Concept.PEOPLE) || frame.answer() == WaviQuestionFrame.AnswerType.PERSON
                || frame.answer() == WaviQuestionFrame.AnswerType.PEOPLE_COUNT;
        boolean unstatedOwner = !peopleAsked && (frame.scope() == WaviQuestionFrame.Scope.UNSPECIFIED
                || (frame.scope() == WaviQuestionFrame.Scope.SELF && !frame.ownsRecord()));
        // Waiting work is a pending or open selection. The approval concept alone is not: it also names decisions
        // already made ("which timesheets did I approve?"), which are history, not waiting work.
        boolean waiting = frame.selection() == WaviQuestionFrame.Selection.PENDING
                || frame.selection() == WaviQuestionFrame.Selection.OPEN;
        if (waiting && unstatedOwner) return Subject.ROLE_DEPENDENT;
        return switch (frame.scope()) {
            case SELF -> Subject.VERIFIED_USER;
            case TEAM, ORGANIZATION -> Subject.AUTHORIZED_SCOPE;
            case UNSPECIFIED -> peopleAsked ? Subject.AUTHORIZED_SCOPE : Subject.NONE;
        };
    }

    /** Safe, compact context for a router. Identity and server-only person references are excluded. */
    Map<String, Object> routerContext() {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("domain", domain.name());
        context.put("operation", operation.name());
        context.put("subject", subject.name());
        context.put("period", period.name());
        context.put("metric", metric.name());
        if (!filters.isEmpty()) context.put("filters", filters);
        if (needsClarification) context.put("needsClarification", true);
        return Map.copyOf(context);
    }

    /** Pending work means personal action for Employees and assigned review work for reviewers. */
    Map<String, Object> routerContext(com.waypoint.enums.UserRole role) {
        Map<String, Object> context = new LinkedHashMap<>(routerContext());
        if (subject == Subject.ROLE_DEPENDENT) {
            context.put("subject", (role == com.waypoint.enums.UserRole.EMPLOYEE
                    ? Subject.VERIFIED_USER : role == com.waypoint.enums.UserRole.HR
                    || role == com.waypoint.enums.UserRole.COMPANY_ADMIN
                    ? Subject.AUTHORIZED_SCOPE : Subject.NONE).name());
        }
        return Map.copyOf(context);
    }

    private static Domain clarificationDomain(Map<String, Object> arguments) {
        String topic = value(arguments, "topic");
        if (topic == null) return Domain.UNKNOWN;
        return switch (topic) {
            case "TIMESHEETS" -> Domain.TIMESHEET;
            case "REQUESTS" -> Domain.REQUEST;
            case "PEOPLE" -> Domain.PEOPLE;
            case "WORK" -> Domain.WORKFLOW;
            default -> Domain.UNKNOWN;
        };
    }

    private static Period period(Map<String, Object> arguments) {
        String value = value(arguments, "period");
        if (value == null) return Period.NONE;
        try { return Period.valueOf(value); } catch (IllegalArgumentException invalid) { return Period.NONE; }
    }

    private static Metric detail(Map<String, Object> arguments) {
        String value = value(arguments, "detail");
        if (value == null) return Metric.STATUS;
        try { return Metric.valueOf(value); } catch (IllegalArgumentException invalid) { return Metric.NONE; }
    }

    private static String value(Map<String, Object> arguments, String name) {
        Object value = arguments == null ? null : arguments.get(name);
        return value == null ? null : value.toString();
    }

    private static Map<String, Object> safeFilters(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) return Map.of();
        Map<String, Object> safe = new LinkedHashMap<>();
        for (String name : new String[]{"detail", "status", "queue", "kind", "field", "area", "ordinal", "range",
                "aspect", "documentType", "decision", "topic", "missing"}) {
            Object value = arguments.get(name);
            if (value != null) safe.put(name, value);
        }
        return safe;
    }
}
