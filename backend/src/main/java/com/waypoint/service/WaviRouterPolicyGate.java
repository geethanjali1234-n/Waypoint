package com.waypoint.service;

import com.waypoint.enums.UserRole;

import java.util.List;
import java.util.Set;

/**
 * The server-side check every router decision passes before any tool runs. It is the authority, whatever the
 * router believed:
 * <ol>
 *   <li>the tool must exist in the registry;</li>
 *   <li>no argument may name a user, employee, organization or role (identity comes from the verified actor);</li>
 *   <li>the arguments must match the tool's strict schema, including date windows and bounds;</li>
 *   <li>a decision a model was unsure of is turned into a clarifying question, never a guessed lookup;</li>
 *   <li>a verified role the tool does not serve gets the tool's fixed outside-role reply, with no lookup.</li>
 * </ol>
 * The gate never throws for bad router output: it answers with a safe fixed reply.
 */
final class WaviRouterPolicyGate {

    static final String CANNOT_HELP_REPLY = "I can't help with that in chat. I can look up your own Waypoint "
            + "records, open Waypoint pages for you and answer questions about Waypoint and your company's policies.";

    /** What the gate decided. */
    sealed interface Verdict permits Execute, Answer {
    }

    /** Run {@code tool} for the verified actor with these validated arguments. */
    record Execute(WaviTool tool, WaviToolArguments.Validated arguments) implements Verdict {
    }

    /** Answer with {@code result}; no tool runs. {@code tool} is null when the decision named no known tool. */
    record Answer(WaviTool tool, WaviToolResult result) implements Verdict {
    }

    private final WaviToolRegistry registry;

    WaviRouterPolicyGate(WaviToolRegistry registry) {
        this.registry = registry;
    }

    Verdict check(WaviRouterDecision decision, UserRole role, WaviTool.Context context) {
        return check(decision, role, Set.of(), context);
    }

    Verdict check(WaviRouterDecision decision, UserRole role,
                  Set<OrganizationAccessService.Permission> capabilities, WaviTool.Context context) {
        if (decision == null || role == null || context == null) {
            return new Answer(null, WaviToolResult.rejected("NO_DECISION", CANNOT_HELP_REPLY));
        }
        WaviTool tool = registry.find(decision.tool()).orElse(null);
        if (tool == null) {
            return new Answer(null, WaviToolResult.rejected("UNKNOWN_TOOL", CANNOT_HELP_REPLY));
        }
        // Before the schema, so the reason is recorded precisely: an identity argument is never "just invalid".
        if (decision.arguments().keySet().stream().anyMatch(WaviToolArguments::isIdentityName)) {
            return new Answer(tool, WaviToolResult.rejected("IDENTITY_ARGUMENT", CANNOT_HELP_REPLY));
        }
        WaviToolArguments.Validation validation = tool.schema().validate(decision.arguments(), context.today());
        if (!validation.valid()) {
            return new Answer(tool, WaviToolResult.rejected(validation.problem(), CANNOT_HELP_REPLY));
        }
        String inconsistent = tool.checkArguments(validation.arguments(), context);
        if (inconsistent != null) {
            return new Answer(tool, WaviToolResult.rejected(inconsistent, CANNOT_HELP_REPLY));
        }
        // At every confidence, before the tool runs: a tool that cannot return the status the question asks for is
        // never executed, so nothing is read for an answer that could not be the answer.
        WaviToolResult statusLimit = statusNotApplied(tool.name(), context.message());
        if (statusLimit != null) return new Answer(tool, statusLimit);
        if (needsClarification(decision, tool) && !identifiedPersonLookup(decision, tool, context)
                && !corroborated(decision, tool, context)) {
            // The clarification is about the selected tool's own subject (which person, which timesheets, which
            // people, which requests), never the generic requests-and-approvals menu about something else.
            return new Answer(tool, WaviToolResult.clarify(clarificationFor(tool.name(), context.message(), role)));
        }
        if (!tool.availableFor(role, capabilities == null ? Set.of() : capabilities)) {
            return new Answer(tool, tool.outsideRole(role, validation.arguments(), context));
        }
        return new Execute(tool, validation.arguments());
    }

    /** Reason code of a decision whose tool cannot return the status the question asks for. */
    static final String STATUS_NOT_APPLIED = "STATUS_NOT_APPLIED";

    /**
     * The one status-compatibility rule. A queue tool ({@link #QUEUE_TOOLS}) shows only what is still waiting, so it
     * cannot answer a question about records already decided - rejected, approved or completed, as read by the shared
     * status reader in {@link WaviQuestionFrame#selection}. An approval WORKFLOW question ("what needs my approval?")
     * names no decided status and is unaffected. Null when the tool can answer the status asked (or none is asked).
     */
    static WaviToolResult statusNotApplied(String tool, String message) {
        if (tool == null || message == null) return null;
        // Account statuses: a people question whose status is uncertain ("not active", "in active" - Inactive or
        // Blocked?) is answered only by a people tool, which applies the shared account-status filter; any other
        // tool would answer a different question, so which status is meant is asked instead.
        if (!PEOPLE_TOOLS.contains(tool) && !WaviContinuation.namesPerson(message)
                && MyHrChatService.peopleFilterOf(message).uncertain()
                && WaviQuestionFrame.of(message).concepts().stream().allMatch(concept -> concept == WaviQuestionFrame.Concept.PEOPLE)) {
            return WaviToolResult.clarify(MyHrChatService.PEOPLE_STATUS_QUESTION);
        }
        if (!QUEUE_TOOLS.contains(tool)) return null;
        WaviQuestionFrame.Selection asked = WaviQuestionFrame.of(message).selection();
        if (asked != WaviQuestionFrame.Selection.REJECTED && asked != WaviQuestionFrame.Selection.APPROVED
                && asked != WaviQuestionFrame.Selection.COMPLETED) return null;
        String status = asked.name().toLowerCase(java.util.Locale.ROOT);
        return WaviToolResult.notAvailable(STATUS_NOT_APPLIED, "You asked about " + status + " items, but that would only "
                + "show what is still waiting for review, so I haven't shown it. Ask about one kind, for example \"Show "
                + status + " timesheets covering this month\".", List.of(MyHrConversationIntents.Page.TIMESHEETS.name()));
    }

    /** The same clarifying question the existing interpretation fallback asks, for the verified role. */
    static String clarification(UserRole role) {
        return switch (role) {
            case HR -> MyHrChatService.CLARIFY_HR;
            case COMPANY_ADMIN -> MyHrChatService.CLARIFY_ADMIN;
            default -> MyHrChatService.CLARIFY_EMPLOYEE;
        };
    }

    /**
     * The deterministic fast path is always certain. A model's low-confidence decision, or a medium-confidence
     * one that would read a record or a queue, gets a clarifying question instead.
     */
    /**
     * A MEDIUM-confidence read-only person lookup whose person the message itself names ("who is john", "Ravi's job
     * title", or a position in the list just shown): the uncertainty is only whether that person exists, which the
     * scoped lookup answers exactly (summary, "couldn't find that person", or "which one?" for several matches). The
     * role check and the authorized-scope read that follow are unchanged. A pronoun-only reference ("who is he?")
     * still asks which person. Never applies to LOW confidence or any other tool.
     */
    private static boolean identifiedPersonLookup(WaviRouterDecision decision, WaviTool tool, WaviTool.Context context) {
        if (!WaviTools.GET_TEAM_MEMBER.equals(tool.name()) || decision.confidence() != WaviRouterDecision.Confidence.MEDIUM
                || context.message() == null) return false;
        String normalized = WaviSpelling.correct(context.message().toLowerCase(java.util.Locale.ROOT).strip());
        if (WaviContinuation.refersToPerson(normalized)) return false;
        return decision.arguments().get("ordinal") != null || WaviContinuation.hasNameShapedToken(context.message())
                || WaviContinuation.mayNamePersonInLowerCase(normalized);
    }

    private static final Set<String> PEOPLE_TOOLS = Set.of(WaviTools.FIND_PEOPLE, WaviTools.GET_DIRECT_REPORTS,
            WaviTools.GET_PEOPLE_SUMMARY);
    private static final Set<String> TIMESHEET_TOOLS = Set.of(WaviTools.GET_TEAM_TIMESHEETS, WaviTools.LIST_MY_TIMESHEETS,
            WaviTools.GET_MY_TIMESHEETS);
    private static final Set<String> REQUEST_TOOLS = Set.of(WaviTools.GET_MY_REQUESTS, WaviTools.LIST_MY_REQUESTS);
    private static final Set<String> QUEUE_TOOLS = Set.of(WaviTools.GET_REVIEW_QUEUE, WaviTools.GET_MY_PENDING_WORK);
    private static final Set<WaviQuestionFrame.Concept> RECORD_CONCEPTS = java.util.EnumSet.of(
            WaviQuestionFrame.Concept.TIMESHEET, WaviQuestionFrame.Concept.HOURS, WaviQuestionFrame.Concept.REQUEST,
            WaviQuestionFrame.Concept.DOCUMENT_REQUEST, WaviQuestionFrame.Concept.PROFILE_CHANGE,
            WaviQuestionFrame.Concept.APPROVAL, WaviQuestionFrame.Concept.POLICY);

    /**
     * A MEDIUM-confidence read whose subject the question itself states: the question's own frame agrees with the
     * tool's subject (timesheet words for a timesheet tool, people wording with no record subject for a directory
     * tool, a request word for a request tool, the user's own profile with no record subject for a profile field).
     * Every such tool still runs only inside the verified role's scope, and its reply states what it shows. The own
     * contact-detail tool is always run, because its executor refuses any question about another person.
     */
    private static boolean corroborated(WaviRouterDecision decision, WaviTool tool, WaviTool.Context context) {
        if (decision.confidence() != WaviRouterDecision.Confidence.MEDIUM || context.message() == null) return false;
        String name = tool.name();
        if (WaviTools.UNSUPPORTED_FIELD.equals(name)) return true;
        WaviQuestionFrame frame = WaviQuestionFrame.of(context.message());
        Set<WaviQuestionFrame.Concept> concepts = frame.concepts();
        boolean recordSubject = concepts.stream().anyMatch(RECORD_CONCEPTS::contains);
        if (WaviTools.GET_REQUESTABLE_DOCUMENTS.equals(name)) {
            return concepts.contains(WaviQuestionFrame.Concept.DOCUMENT_REQUEST) || concepts.contains(WaviQuestionFrame.Concept.REQUEST)
                    || WaviRequestableDocuments.named(context.message()) != null;
        }
        if (WaviTools.ANALYZE_TEAM_HOURS.equals(name)) {
            return concepts.contains(WaviQuestionFrame.Concept.TIMESHEET) || concepts.contains(WaviQuestionFrame.Concept.HOURS);
        }
        if (WaviTools.GET_PAYROLL_READINESS.equals(name)) {
            // "Partially approved" exists only as a payroll readiness state.
            String asked = context.message().toLowerCase(java.util.Locale.ROOT);
            return asked.contains("payroll") || asked.contains("readiness") || asked.contains("partially")
                    || asked.contains("partial");
        }
        if (WaviTools.GET_ORGANIZATION_OVERVIEW.equals(name)) return !WaviTools.aboutAnotherPerson(context.message());
        if (TIMESHEET_TOOLS.contains(name)) {
            return concepts.contains(WaviQuestionFrame.Concept.TIMESHEET) || concepts.contains(WaviQuestionFrame.Concept.HOURS);
        }
        if (PEOPLE_TOOLS.contains(name)) {
            return !recordSubject && frame.answer() != WaviQuestionFrame.AnswerType.INSTRUCTION
                    && frame.answer() != WaviQuestionFrame.AnswerType.YES_NO;
        }
        if (REQUEST_TOOLS.contains(name)) {
            return concepts.contains(WaviQuestionFrame.Concept.REQUEST) || concepts.contains(WaviQuestionFrame.Concept.DOCUMENT_REQUEST)
                    || concepts.contains(WaviQuestionFrame.Concept.PROFILE_CHANGE);
        }
        if (QUEUE_TOOLS.contains(name)) {
            return concepts.contains(WaviQuestionFrame.Concept.APPROVAL)
                    || frame.selection() == WaviQuestionFrame.Selection.PENDING || frame.selection() == WaviQuestionFrame.Selection.OPEN;
        }
        if (WaviTools.GET_MY_PROFILE_FIELD.equals(name)) {
            // A question about someone else is run too: the executor never answers it with the user's own value and
            // asks which person (or refuses, for an Employee) instead of a menu about other records.
            if (WaviTools.aboutAnotherPerson(context.message())) return true;
            return frame.scope() == WaviQuestionFrame.Scope.SELF && !recordSubject;
        }
        return false;
    }

    /**
     * A clarification about the subject the QUESTION names (timesheets, people, requests): when the router's choice is
     * not corroborated, its subject is the uncertain part, so it is never assumed. A question naming none of them
     * gets the role's general which-record question; a person lookup always asks which person.
     */
    private static String clarificationFor(String tool, String message, UserRole role) {
        if (WaviTools.GET_TEAM_MEMBER.equals(tool) || WaviTools.aboutAnotherPerson(message)) {
            return WaviClarification.prompt(null, WaviTools.MissingSlot.PERSON, role);
        }
        Set<WaviQuestionFrame.Concept> concepts = message == null ? Set.of() : WaviQuestionFrame.of(message).concepts();
        if (concepts.contains(WaviQuestionFrame.Concept.TIMESHEET) || concepts.contains(WaviQuestionFrame.Concept.HOURS)) {
            return WaviClarification.prompt(WaviTools.ClarificationTopic.TIMESHEETS, null, role);
        }
        if (concepts.contains(WaviQuestionFrame.Concept.PEOPLE)) return WaviClarification.prompt(WaviTools.ClarificationTopic.PEOPLE, null, role);
        if (concepts.contains(WaviQuestionFrame.Concept.REQUEST) || concepts.contains(WaviQuestionFrame.Concept.DOCUMENT_REQUEST)
                || concepts.contains(WaviQuestionFrame.Concept.PROFILE_CHANGE)) {
            return WaviClarification.prompt(WaviTools.ClarificationTopic.REQUESTS, null, role);
        }
        return clarification(role);
    }

    private static boolean needsClarification(WaviRouterDecision decision, WaviTool tool) {
        if (decision.source() == WaviRouterDecision.Source.FAST_PATH) return false;
        if (decision.confidence() == WaviRouterDecision.Confidence.LOW) return true;
        return decision.confidence() == WaviRouterDecision.Confidence.MEDIUM
                && (tool.dataClass() == WaviTool.DataClass.PERSONAL || tool.dataClass() == WaviTool.DataClass.ORG_AGGREGATE);
    }
}
