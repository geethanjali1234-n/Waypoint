package com.waypoint.service;

import com.waypoint.enums.UserRole;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks a router decision against requirements the question itself states, before the policy gate and execution.
 * Claude chooses the tool; this class only steps in when the chosen tool provably cannot satisfy what was asked -
 * a ranking sent to a single-record tool, a team question sent to an own-records tool, an operational readiness
 * question sent to policy retrieval, "who reports to X" sent to the tool that answers X's own manager - and then moves
 * the decision to the read-only tool that can. A repaired decision keeps the router's confidence and source, so the
 * policy gate, the role checks and the authorized-scope reads apply to it exactly as to any other decision.
 *
 * <p>The requirements are read from the question frame and small fixed vocabularies, never from new phrase rules,
 * and a repair is logged with its reason so a live trace shows when Java and the router disagreed.
 */
final class WaviDecisionRepair {

    private WaviDecisionRepair() {
    }

    record Outcome(WaviRouterDecision decision, String reason) {
        boolean repaired() {
            return reason != null;
        }
    }

    private static final Set<String> RANKING = Set.of("most", "least", "fewest", "largest", "biggest", "smallest",
            "highest", "lowest", "top", "rank", "ranking", "compare", "each", "per", "every");
    private static final Set<String> GROUP_WORDS = Set.of("team", "teams", "organization", "organisation", "org",
            "everyone", "employees", "staff", "people", "company", "others", "anyone");
    private static final Set<String> NOT_A_DATA_TOOL = Set.of(WaviTools.POLICY_QUESTION, WaviTools.GENERAL_HELP,
            WaviTools.UNSUPPORTED_REQUEST, WaviTools.CLARIFY, WaviTools.WORKFLOW_HELP, WaviTools.OPEN_PAGE,
            WaviTools.OUT_OF_SCOPE);

    static Outcome repair(WaviRouterDecision decision, UserRole role, String message) {
        if (decision == null || message == null || message.isBlank()) return new Outcome(decision, null);
        boolean reviewer = role == UserRole.HR || role == UserRole.COMPANY_ADMIN;
        String tool = decision.tool();
        String normalized = WaviSpelling.correct(message.toLowerCase(Locale.ROOT).replace('’', '\'').strip());
        List<String> tokens = List.of(normalized.replaceAll("'s\\b", "").split("[^a-z0-9]+"));
        WaviQuestionFrame frame = WaviQuestionFrame.of(message);

        // A document-type question ("can I request an LCA?", "which document types are available?") is answered from
        // the request form's own type list, never with how-to steps for opening a page.
        if (NOT_A_DATA_TOOL.contains(tool) && WaviRequestableDocuments.typesQuestion(message)) {
            return to(decision, WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of(), "document-types");
        }
        if (!reviewer) return new Outcome(decision, null);

        // Operational payroll readiness is Payroll Readiness, never company-policy text.
        WaviTools.PayrollReadinessAsk readiness = readinessAsk(tokens);
        if (readiness != null && NOT_A_DATA_TOOL.contains(tool)) {
            return to(decision, WaviTools.GET_PAYROLL_READINESS, Map.of("ask", readiness.name()), "payroll-readiness");
        }

        // Items still waiting longer than an age: the current review queue, filtered by submission age - never
        // "historical counts are unavailable". Past review durations stay unsupported.
        if (currentQueueAgeQuestion(tokens) && (WaviTools.UNSUPPORTED_REQUEST.equals(tool)
                || (WaviTools.GET_REVIEW_QUEUE.equals(tool) && !"LIST".equals(String.valueOf(decision.arguments().get("detail"))))
                || WaviTools.GET_MY_PENDING_WORK.equals(tool))) {
            String queue = frame.has(WaviQuestionFrame.Concept.DOCUMENT_REQUEST) ? WaviTools.ReviewQueue.DOCUMENT_REQUESTS.name()
                    : frame.has(WaviQuestionFrame.Concept.PROFILE_CHANGE) ? WaviTools.ReviewQueue.PROFILE_CHANGES.name()
                    : WaviTools.ReviewQueue.TIMESHEETS.name();
            return to(decision, WaviTools.GET_REVIEW_QUEUE, Map.of("queue", queue, "detail", "LIST"), "pending-age");
        }

        // "Who reports to X?": X's direct reports, never X's own manager.
        boolean asksWho = normalized.startsWith("who ") || normalized.startsWith("which ");
        // Also an "another person's records" refusal for it: the directory question is about reviewers' scope, not a record.
        if ((WaviTools.GET_TEAM_MEMBER.equals(tool) || WaviTools.UNSUPPORTED_REQUEST.equals(tool)) && asksWhoReportsTo(message)) {
            return to(decision, WaviTools.FIND_PEOPLE, Map.of("filter", WaviTools.PeopleFilter.REPORTS_TO.name()), "reporting-direction");
        }

        // A breakdown of pending approvals by manager.
        boolean byManager = tokens.contains("manager") || tokens.contains("managers") || normalized.contains("manager-wise");
        boolean approvals = frame.has(WaviQuestionFrame.Concept.APPROVAL) || tokens.contains("approvals");
        if (byManager && approvals && (normalized.contains("manager-wise") || bigram(tokens, "by", "manager")
                || bigram(tokens, "per", "manager") || bigram(tokens, "each", "manager") || tokens.contains("breakdown"))
                && !WaviTools.GET_ORGANIZATION_OVERVIEW.equals(tool)) {
            return to(decision, WaviTools.GET_ORGANIZATION_OVERVIEW,
                    Map.of("focus", WaviTools.OverviewFocus.MANAGER_APPROVALS.name()), "manager-breakdown");
        }

        // A ranking or count over managers ("which manager has the most direct reports", "who has the largest team").
        // A ranking only: "how many managers are there" is a count the people summary answers itself.
        boolean ranked = tokens.stream().anyMatch(RANKING::contains);
        // Managers are the subject only when named as such, ranked by direct reports, or by team size: "who joined most
        // recently in my team" ranks joiners, not managers.
        boolean teamSize = (tokens.contains("team") || tokens.contains("teams"))
                && tokens.stream().anyMatch(Set.of("largest", "biggest", "smallest")::contains);
        boolean managerSubject = byManager || teamSize || (bigram(tokens, "direct", "reports") && ranked);
        // A directory filter the router chose on purpose (join dates, a title, a named manager) is kept.
        Object filter = decision.arguments().get("filter");
        boolean broadPeopleAnswer = filter == null || Set.of("ALL", "ROLE_COUNTS", "ACCOUNT_COUNTS", "UNSPECIFIED")
                .contains(String.valueOf(filter));
        boolean repairable = Set.of(WaviTools.GET_PEOPLE_SUMMARY, WaviTools.GET_MY_PROFILE_FIELD, WaviTools.GET_TEAM_MEMBER,
                WaviTools.UNSUPPORTED_REQUEST).contains(tool) || (WaviTools.FIND_PEOPLE.equals(tool) && broadPeopleAnswer);
        if (managerSubject && ranked && !approvals && repairable) {
            return to(decision, WaviTools.FIND_PEOPLE, Map.of("filter", WaviTools.PeopleFilter.MANAGERS.name()), "manager-ranking");
        }

        // Missing timesheets AND open document requests: one intersection, never two lists.
        boolean intersection = frame.has(WaviQuestionFrame.Concept.TIMESHEET) && frame.has(WaviQuestionFrame.Concept.DOCUMENT_REQUEST)
                && (tokens.contains("missing") || tokens.contains("both") || tokens.contains("without"));
        if (intersection && !WaviTools.GET_ORGANIZATION_OVERVIEW.equals(tool)) {
            return to(decision, WaviTools.GET_ORGANIZATION_OVERVIEW,
                    Map.of("focus", WaviTools.OverviewFocus.MISSING_AND_PENDING.name()), "intersection");
        }

        // Hours of other people sent to the user's own-hours tools.
        boolean hours = frame.has(WaviQuestionFrame.Concept.HOURS) || frame.has(WaviQuestionFrame.Concept.TIMESHEET);
        // A group named, or "who/which" with no first-person subject ("which week did I work most" is the user's own).
        boolean others = tokens.stream().anyMatch(GROUP_WORDS::contains)
                || (asksWho && !WaviContinuation.hasFirstPerson(normalized));
        // From unsupported_request only when nothing is guessed: a named window and a named operation.
        boolean explicit = namedWindow(tokens) && namedHoursOperation(tokens);
        if (hours && others && (WaviTools.GET_MY_TIMESHEETS.equals(tool) || WaviTools.LIST_MY_TIMESHEETS.equals(tool)
                || (WaviTools.UNSUPPORTED_REQUEST.equals(tool) && explicit))) {
            Map<String, Object> arguments = new LinkedHashMap<>();
            arguments.put("window", hoursWindow(tokens).name());
            arguments.put("analysis", hoursAnalysis(tokens).name());
            Integer threshold = threshold(tokens);
            if (threshold != null) arguments.put("threshold", threshold);
            return to(decision, WaviTools.ANALYZE_TEAM_HOURS, arguments, "team-hours");
        }
        return new Outcome(decision, null);
    }

    /** How long an item has been waiting, as a question states it: N days; inclusive for "at least", not for "more than". */
    record Age(int days, boolean inclusive) { }

    private static final Map<String, Integer> NUMBER_WORDS = Map.ofEntries(Map.entry("one", 1), Map.entry("two", 2),
            Map.entry("three", 3), Map.entry("four", 4), Map.entry("five", 5), Map.entry("six", 6), Map.entry("seven", 7),
            Map.entry("eight", 8), Map.entry("nine", 9), Map.entry("ten", 10), Map.entry("fourteen", 14),
            Map.entry("fifteen", 15), Map.entry("twenty", 20), Map.entry("thirty", 30));

    /** "More than / longer than / older than / over / at least N days|weeks": the age, or null. */
    static Age pendingAge(List<String> tokens) {
        for (int i = 0; i + 2 < tokens.size(); i++) {
            boolean strict = Set.of("more", "longer", "older").contains(tokens.get(i)) && tokens.get(i + 1).equals("than");
            boolean atLeast = tokens.get(i).equals("at") && tokens.get(i + 1).equals("least");
            boolean over = tokens.get(i).equals("over");
            if (!strict && !atLeast && !over) continue;
            int at = over ? i + 1 : i + 2;
            if (at + 1 >= tokens.size()) continue;
            String amount = tokens.get(at);
            Integer value = !amount.isEmpty() && amount.length() <= 3 && amount.chars().allMatch(Character::isDigit)
                    ? Integer.valueOf(amount) : NUMBER_WORDS.get(amount);
            if (value == null || value <= 0) continue;
            String unit = tokens.get(at + 1);
            Integer days = unit.startsWith("week") ? value * 7 : unit.startsWith("day") ? value : null;
            if (days != null) return new Age(days, atLeast);
        }
        return null;
    }

    private static final Set<String> WAITING_WORDS = Set.of("awaiting", "waiting", "pending", "still", "open", "unreviewed",
            "outstanding", "sitting", "stuck");
    /** Words that make an age question about past decisions ("how long did approvals take"), which no tool answers. */
    private static final Set<String> HISTORY_WORDS = Set.of("approved", "rejected", "reviewed", "processed", "decided",
            "took", "average", "history", "historical", "completed", "closed", "resolved", "turnaround");

    /**
     * A question about items waiting NOW for longer than an age: still pending, with an age condition, and nothing
     * about past decisions. The current review queue answers it, filtered by submission age.
     */
    static boolean currentQueueAgeQuestion(List<String> tokens) {
        return pendingAge(tokens) != null && tokens.stream().anyMatch(WAITING_WORDS::contains)
                && tokens.stream().noneMatch(HISTORY_WORDS::contains);
    }

    /** "Who / which employees report to X?": a question for X's direct reports (no "manager" word asked about). */
    static boolean asksWhoReportsTo(String message) {
        String normalized = WaviSpelling.correct(message.toLowerCase(Locale.ROOT).strip());
        List<String> tokens = List.of(normalized.split("[^a-z0-9]+"));
        boolean asksWho = normalized.startsWith("who ") || normalized.startsWith("which ");
        // Direction: "who reports to X" names X AFTER "to"; "who does X report to?" ends at "to" and asks X's manager.
        boolean objectAfter = false;
        List<String> words = tokens.stream().filter(token -> !token.isEmpty()).toList();
        for (int i = 0; i + 2 < words.size(); i++) {
            boolean verb = Set.of("report", "reports", "reporting", "work", "works", "working").contains(words.get(i));
            String link = words.get(i + 1);
            if (verb && (link.equals("to") || link.equals("under"))) objectAfter = true;
        }
        return asksWho && objectAfter && !tokens.contains("manager") && !tokens.contains("i") && !tokens.contains("me");
    }

    /** What a payroll-readiness question asks, or null when the question isn't about operational readiness. */
    static WaviTools.PayrollReadinessAsk readinessAsk(List<String> tokens) {
        boolean payroll = tokens.contains("payroll");
        boolean readiness = tokens.contains("ready") || tokens.contains("readiness") || tokens.contains("cutoff")
                || tokens.contains("blocking") || tokens.contains("preventing") || tokens.contains("holding")
                || tokens.contains("percentage") || tokens.contains("percent") || tokens.contains("blockers");
        if (!(payroll && readiness) && !tokens.contains("readiness")) return null;
        if (tokens.contains("percentage") || tokens.contains("percent")) return WaviTools.PayrollReadinessAsk.PERCENT;
        if (tokens.contains("cutoff") || tokens.contains("deadline")) {
            return tokens.contains("do") || tokens.contains("should") ? WaviTools.PayrollReadinessAsk.ACTIONS
                    : WaviTools.PayrollReadinessAsk.CUTOFF;
        }
        if (tokens.contains("why") || tokens.contains("blocking") || tokens.contains("preventing") || tokens.contains("holding")
                || tokens.contains("blockers") || tokens.contains("which") || tokens.contains("who")) {
            return WaviTools.PayrollReadinessAsk.EXPLAIN;
        }
        if (tokens.contains("should") || tokens.contains("actions") || tokens.contains("steps") || tokens.contains("reach")
                || tokens.contains("improve") || tokens.contains("fix")) return WaviTools.PayrollReadinessAsk.ACTIONS;
        return WaviTools.PayrollReadinessAsk.SUMMARY;
    }

    private static boolean namedWindow(List<String> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (Set.of("last", "previous", "this", "current").contains(tokens.get(i))
                    && Set.of("week", "month").contains(tokens.get(i + 1))) return true;
        }
        return false;
    }

    private static boolean namedHoursOperation(List<String> tokens) {
        return threshold(tokens) != null || tokens.stream().anyMatch(Set.of("total", "sum", "most", "top", "highest", "compare",
                "versus", "vs", "pending", "awaiting")::contains) || bigram(tokens, "not", "submitted");
    }

    /** The first window the question names ("compare this week with last week" is about this week). */
    private static WaviTools.HoursWindow hoursWindow(List<String> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            String first = tokens.get(i);
            String unit = tokens.get(i + 1);
            boolean previous = first.equals("last") || first.equals("previous");
            if (!previous && !first.equals("this") && !first.equals("current")) continue;
            if (unit.equals("week")) return previous ? WaviTools.HoursWindow.LAST_WEEK : WaviTools.HoursWindow.THIS_WEEK;
            if (unit.equals("month")) return previous ? WaviTools.HoursWindow.LAST_MONTH : WaviTools.HoursWindow.THIS_MONTH;
        }
        return WaviTools.HoursWindow.THIS_WEEK;
    }

    private static WaviTools.HoursAnalysis hoursAnalysis(List<String> tokens) {
        if (tokens.contains("compare") || tokens.contains("versus") || tokens.contains("vs")) return WaviTools.HoursAnalysis.COMPARE;
        if (threshold(tokens) != null) return WaviTools.HoursAnalysis.BELOW;
        if (tokens.contains("most") || tokens.contains("top") || tokens.contains("highest")) return WaviTools.HoursAnalysis.RANK;
        if (tokens.contains("pending") || tokens.contains("awaiting")) return WaviTools.HoursAnalysis.PENDING;
        if (tokens.contains("hasn") || tokens.contains("haven") || tokens.contains("hasnt") || tokens.contains("havent")
                || bigram(tokens, "not", "submitted") || bigram(tokens, "no", "hours")) return WaviTools.HoursAnalysis.NOT_RECORDED;
        return WaviTools.HoursAnalysis.TOTAL;
    }

    /** "Fewer / less / under / below N": the number, or null. */
    private static Integer threshold(List<String> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!Set.of("fewer", "less", "under", "below").contains(tokens.get(i))) continue;
            for (int j = i + 1; j < Math.min(tokens.size(), i + 3); j++) {
                if (tokens.get(j).matches("\\d{1,3}")) {
                    int value = Integer.parseInt(tokens.get(j));
                    return value >= 1 && value <= 200 ? value : null;
                }
            }
        }
        return null;
    }

    private static boolean bigram(List<String> tokens, String first, String second) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).equals(first) && tokens.get(i + 1).equals(second)) return true;
        }
        return false;
    }

    private static Outcome to(WaviRouterDecision decision, String tool, Map<String, Object> arguments, String reason) {
        return new Outcome(new WaviRouterDecision(decision.intent(), tool, arguments, decision.confidence(),
                decision.clarificationOptions(), decision.language(), decision.source()), reason);
    }
}
