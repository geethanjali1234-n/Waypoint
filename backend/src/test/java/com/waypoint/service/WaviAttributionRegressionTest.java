package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.waypoint.service.WaviConsolidatedRegressionTest.say;
import static com.waypoint.service.WaviConsolidatedRegressionTest.use;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live defect (testing logs 2026-12-14, outcome=UNVERIFIED reason=MISATTRIBUTED after get_timesheets, get_people with
 * groupBy, and ranked/aggregate timesheets): correct answers were refused. Replayed offline against the same tools:
 * <ol>
 *   <li>A clause about the user ("..., and you have 7") inherited the previous clause's person, so the user's own
 *       figure was bound to someone else.</li>
 *   <li>When a result carried typed record rows, every listed line was set aside for pairing with them; when the server's
 *       per-person, grouped or ranked lines were listed too, the pairing failed and those lines were dropped from the
 *       evidence. Their figures then belonged to no one: some correct answers were refused, and one person's figure
 *       could be given to another.</li>
 * </ol>
 * The answers below are natural wording for the same results; the verifier's rules are otherwise unchanged.
 */
class WaviAttributionRegressionTest {

    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;

    private record Run(List<String> rejections, String reply) {
    }

    private static Run answer(WaviEvaluationWorld.Person who, String question, String tool, Map<String, Object> input,
                              String text) {
        return answer(who, question, List.of(Map.entry(tool, input)), text);
    }

    private static Run answer(WaviEvaluationWorld.Person who, String question,
                              List<Map.Entry<String, Map<String, Object>>> calls, String text) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(who, options);
        List<ClaudeChatClient.ToolTurn> turns = new ArrayList<>();
        int index = 0;
        for (var call : calls) turns.add(use("t" + (++index), call.getKey(), call.getValue()));
        turns.add(say(text));
        turns.add(say(text));
        var model = new WaviConsolidatedRegressionTest.Script(n -> turns.get(Math.min(n, turns.size()) - 1));
        reviews.clear();
        // Stand-in for the evidence review: it records what it is asked; asked to check whose a value is, it answers
        // as its instructions require when that value is not the named person's own (strictReviewer), else as the
        // default stand-in does.
        CompliantModel.ReviewStub answering = (system, messages, tools, allowTools, max) -> {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                String asked = String.valueOf(messages);
                reviews.add(asked);
                return say(strictReviewer && asked.contains("Values to check") ? "UNSUPPORTED"
                        : CompliantModel.reviewVerdict(asked));
            }
            return model.next(system, messages, tools, allowTools, max);
        };
        var loop = new WaviAgentLoop(CompliantModel.cite(answering), ALLOW, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC());
        List<String> rejections = new ArrayList<>();
        loop.observeRejections(rejection -> rejections.add(String.valueOf(rejection.problems())));
        world.service.useAgentLoop(loop);
        Run run = new Run(rejections, world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message());
        lastRequests = model.requests;
        return run;
    }

    private static List<List<Map<String, Object>>> lastRequests = List.of();
    private static final List<String> reviews = new ArrayList<>();
    private static boolean strictReviewer;

    @Test
    void correctAnswersAboutTheUserAndOtherPeopleAreVerified() {
        for (String text : List.of(
                "There are 12 timesheets: 6 submitted, 5 approved and 1 rejected. 4 are waiting on you. [P1] has 3 "
                        + "(2 submitted, 1 approved), [P2] has 1 submitted, and you have 7 (2 submitted, 4 approved, 1 rejected).",
                "Hours Overview: 424 h in total. You have 224 h (160 h approved), [P1] has 120 h (40 h approved), "
                        + "[P2] and [another person] have 40 h each, all awaiting review.",
                "Your timesheets: 7 in total, 4 approved, 2 submitted and 1 rejected. Your Hours Overview is 224 h, "
                        + "of which 160 h are approved.")) {
            Run run = answer(WaviEvaluationWorld.HR, "Show all timesheets", WaviRecordTools.GET_TIMESHEETS, Map.of(), text);
            assertThat(run.rejections()).as(text).isEmpty();
            assertThat(run.reply()).doesNotContain("couldn't verify");
        }
        Run grouped = answer(WaviEvaluationWorld.HR, "Who logged the most hours in November?",
                WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-11-01/2026-11-30", "groupBy", "PERSON",
                        "output", "AGGREGATE", "rank", "TOP", "limit", 3),
                "Top 3 by hours in November:\n1. [P1]: 40 h (submitted, awaiting review)\n2. You: 40 h\n3. [P2]: 40 h\n"
                        + "None of these hours are approved yet.");
        assertThat(grouped.rejections()).isEmpty();
        Run byRole = answer(WaviEvaluationWorld.ADMIN, "How many people are there by role?", WaviRecordTools.GET_PEOPLE,
                Map.of("groupBy", "ROLE"), "By role:\n- Employees: 2 ([P2], [P4])\n- HR: 1 ([P5])\n- Company Admin: 1 (you)");
        assertThat(byRole.rejections()).isEmpty();
    }

    @Test
    void oneSubjectsFigureGivenToAnotherIsStillRefused() {
        // 120 h is [P1]'s and 7 timesheets are the user's: each said of the other person.
        for (String text : List.of("You have 120 h, and [P1] has 224 h.",
                "[P1] has 7 timesheets, and you have 3 (2 submitted, 1 approved).")) {
            Run run = answer(WaviEvaluationWorld.HR, "Show all timesheets", WaviRecordTools.GET_TIMESHEETS, Map.of(), text);
            assertThat(run.rejections()).as(text).isNotEmpty();
            assertThat(String.join(" ", run.rejections())).contains("MISATTRIBUTED");
        }
    }

    @Test
    void theUserIsASubjectOnlyWhenTheClauseIsAboutThem() {
        assertThat(WaviAnswerVerifier.subjects("and you have 7 (2 submitted)")).containsExactly("you");
        assertThat(WaviAnswerVerifier.subjects("2. You: 40 h")).containsExactly("you");
        assertThat(WaviAnswerVerifier.subjects("[P3] (you): 40 h")).containsExactlyInAnyOrder("P3", "you");
        // "you" that is not the subject, or the user's own claim, adds no one.
        assertThat(WaviAnswerVerifier.subjects("[P2] is waiting on you")).containsExactly("P2");
        assertThat(WaviAnswerVerifier.subjects("you mentioned 99 hours")).isEmpty();
    }

    /**
     * A figure over a group (a line naming no one: a total, a team or organization figure) belongs to no single member.
     * Live log 2026-12-14: grouped and ranked results; offline: "[P3] logged 80 h" was accepted when 80 h was the team
     * total. Java flags a figure that a clause gives to named people when only a group figure states it (ASSOCIATION);
     * whose figure it is - a team total, or "3 of the 12" - is then decided by the evidence review, asked about exactly
     * that value. A count of exactly the people named is theirs without a review.
     */
    @Test
    void groupTotalsAreNotAttributedToOneMember() {
        Map<String, Object> november = Map.of("period", "2026-11-01/2026-11-30", "groupBy", "PERSON",
                "output", "AGGREGATE", "rank", "TOP", "limit", 3);
        strictReviewer = true;
        try {
            for (var wrong : Map.of("[P1] logged 80 h in November.", "80", "[P2] logged 120 h in November.", "120").entrySet()) {
                Run run = answer(WaviEvaluationWorld.HR, "Who logged the most hours in November?",
                        WaviRecordTools.GET_TIMESHEETS, november, wrong.getKey());
                assertThat(reviews).as(wrong.getKey()).anyMatch(asked -> asked.contains("Values to check")
                        && asked.contains(wrong.getValue()));
                assertThat(run.reply()).as(wrong.getKey()).doesNotContain("logged " + wrong.getValue() + " h");
            }
        } finally {
            strictReviewer = false;
        }
        for (String right : List.of("Your team logged 80 h in November, and 120 h including you.",
                "In November the total is 120 h; [P1], you and [P2] logged 40 h each.")) {
            Run run = answer(WaviEvaluationWorld.HR, "Who logged the most hours in November?",
                    WaviRecordTools.GET_TIMESHEETS, november, right);
            assertThat(run.rejections()).as(right).isEmpty();
            assertThat(reviews).as(right).noneMatch(asked -> asked.contains("Values to check"));
        }
        // Correct, and only meaning can tell: reviewed, not refused by the deterministic check.
        Run partOf = answer(WaviEvaluationWorld.HR, "Show all timesheets", WaviRecordTools.GET_TIMESHEETS, Map.of(),
                "[P1] has 3 of the 12 timesheets.");
        assertThat(partOf.rejections()).isEmpty();
        assertThat(partOf.reply()).contains("3 of the 12 timesheets");
        // A result about one person: its totals are that person's.
        Run one = answer(WaviEvaluationWorld.HR, "How many timesheets does Ravi Teja have?",
                WaviRecordTools.GET_TIMESHEETS, Map.of("person", "P1"),
                "[P1] has 3 timesheets: 2 submitted and 1 approved, 120 h in total.");
        assertThat(one.rejections()).isEmpty();
        assertThat(one.reply()).contains("Ravi Teja has 3 timesheets");
    }

    /**
     * A rewritten answer may list fewer reads in its Basis line while keeping a value Waypoint issued in this turn
     * ([[V1]]): the server binds the read that issued it, so the value is filled in instead of the answer being refused.
     */
    @Test
    void aValueReferenceKeepsTheReadThatIssuedIt() {
        Run run = answer(WaviEvaluationWorld.ADMIN, "What is my employee ID, and how many timesheets are there?",
                List.of(Map.entry(WaviRecordTools.GET_TIMESHEETS, Map.of()),
                        Map.entry(WaviRecordTools.GET_PEOPLE, Map.of("groupBy", "ROLE"))),
                "Basis: R1\nYour employee ID is [[V1]].");
        assertThat(run.rejections()).isEmpty();
        assertThat(run.reply()).contains("WPT-9001").doesNotContain("[[V1]]");
        // A reference no read of this turn issued is still refused.
        Run unknown = answer(WaviEvaluationWorld.ADMIN, "What is my employee ID?",
                List.of(Map.entry(WaviRecordTools.GET_PEOPLE, Map.of("groupBy", "ROLE"))),
                "Your employee ID is [[V9]].");
        assertThat(String.join(" ", unknown.rejections())).contains("UNKNOWN_PLACEHOLDER");
    }

    /** The sanitizer removes every shape the outbound guard refuses, so one opaque token no longer declines a question. */
    @Test
    void anOpaqueTokenIsRemovedInsteadOfDecliningTheQuestion() {
        String token = "a1b2c3d4e5f6g7h8i9j0k";
        String minimized = WaviDataMinimizer.minimize("ref " + token);
        assertThat(minimized).doesNotContain(token).contains(WaviDataMinimizer.IDENTIFIER);
        assertThat(WaviDataMinimizer.sensitiveShape(minimized)).isNull();
        Run run = answer(WaviEvaluationWorld.HR, "My reference is " + token + ". How many timesheets are there?",
                WaviRecordTools.GET_TIMESHEETS, Map.of(), "There are 12 timesheets.");
        assertThat(run.rejections()).isEmpty();
        assertThat(run.reply()).contains("12 timesheets");
        assertThat(String.valueOf(lastRequests)).doesNotContain(token);
    }

    /** The user is "you" in every line of a timesheet result, never also under a handle. */
    @Test
    void theUserHasOneReferenceInATimesheetResult() {
        answer(WaviEvaluationWorld.HR, "Who logged the most hours in November?", WaviRecordTools.GET_TIMESHEETS,
                Map.of("period", "2026-11-01/2026-11-30", "groupBy", "PERSON", "rank", "TOP", "limit", 3), "Done.");
        String sent = String.valueOf(lastRequests);
        assertThat(sent).contains("- you: 40 h").doesNotContain("(you)");
    }
}
