package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.OfferLetterApprovalResponse;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The underlying causes found by the automated evaluation of 2026-12-18, tested as rules and not as the questions that
 * exposed them: what an answer may point at, whose status a figure carries, what the one correction is given, how a
 * person outside the user's access is explained, and which document requests are the organization's or the user's own.
 */
class WaviEvaluationCausesTest {

    // --- An answer states what was asked; it never points at something the user was not shown -------------------------

    /** The answers a user received for a scripted draft that the server may correct once. */
    private static String answer(WaviEvaluationWorld.Person person, String question, Map<String, Object> read, String draft,
                                 List<WaviAgentLoop.Rejection> rejected) {
        var model = new WaviRecordToolsTest.Model(WaviRecordToolsTest.call(WaviRecordTools.GET_PEOPLE, read),
                WaviRecordToolsTest.say(draft));
        return ask(world(person, model, rejected), question);
    }

    @Test
    void anAnswerThatOnlyPointsAtAListIsNeverAccepted() {
        for (var person : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            for (String pointer : List.of("The full list is above.",
                    "The full list is above. You can also see these people on the Employees page, which I've opened with the button below.",
                    "Here are the people who match. Open the Employees page to see them.",
                    "All of them are shown on the Employees page.")) {
                List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
                String shown = answer(person, "who can I see?", Map.of(), pointer, rejected);
                assertThat(rejected).as(pointer).isNotEmpty();
                assertThat(shown).as(pointer).doesNotContain("is above", "Here are the people who match", "All of them are shown");
            }
        }
    }

    @Test
    void anAnswerThatStatesTheRecordsMayStillNameThePage() {
        for (String stated : List.of("You can see 3 people. They are also on the Employees page.",
                "None of them is blocked; the Employees page shows each account status.")) {
            List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
            assertThat(answer(WaviEvaluationWorld.HR, "who can I see?", Map.of(), stated, rejected)).isEqualTo(stated);
            assertThat(rejected).as(stated).isEmpty();
        }
    }

    // --- A status belongs to the figure or the person it is said of --------------------------------------------------

    private static final String HOURS = "Hours Overview within 2026-11-01 to 2026-11-30: 73 h in total (approved 56 h, submitted "
            + "awaiting review 17 h).\nRejected timesheets among the listed ones: 1, recording 35 h in total\n"
            + "- you | 2026-11-16 to 2026-11-22 | REJECTED | 35 h | counted in Hours Overview: 0 h\n"
            + "- you | 2026-11-09 to 2026-11-15 | APPROVED | 56 h\n- you | 2026-11-23 to 2026-11-29 | SUBMITTED | 17 h\n";

    private static List<WaviAnswerVerifier.Problem> problems(String evidence, String answer) {
        var facts = new WaviAnswerVerifier.Evidence();
        facts.addResult(evidence);
        facts.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        return WaviAnswerVerifier.verify(answer, facts);
    }

    private static List<WaviAnswerVerifier.Kind> definite(String evidence, String answer) {
        return problems(evidence, answer).stream().map(WaviAnswerVerifier.Problem::kind)
                .filter(kind -> kind != WaviAnswerVerifier.Kind.ASSOCIATION).toList();
    }

    @Test
    void aTotalBesideAnotherFiguresStatusIsNotADefiniteMismatch() {
        for (String truth : List.of("Your 73 h does not include the rejected timesheet's 35 h.",
                "Your 73 h leaves out 35 h from a rejected timesheet.",
                "You have 73 h, separate from 35 h rejected.")) {
            assertThat(definite(HOURS, truth)).as(truth).isEmpty();
        }
    }

    @Test
    void aFigureGivenAnotherStatusIsStillRefused() {
        for (String wrong : List.of("You have 56 h submitted and 17 h approved.", "You have 35 h approved.",
                "You have 73 h approved.", "Your 17 h were approved.")) {
            assertThat(definite(HOURS, wrong)).as(wrong).isNotEmpty();
        }
    }

    @Test
    void aTotalSaidToBeOneStatusIsNeverPassedUnchecked() {
        String ranking = "People with Hours Overview: 2; average per person 100 h; highest [P1] 160 h; lowest [P2] 40 h.\n"
                + "- [P1]: 160 h (approved 112 h, submitted awaiting review 48 h), rejected timesheets record 44 h (not counted)\n"
                + "- [P2]: 40 h (approved 0 h, submitted awaiting review 40 h)\n";
        for (String wrong : List.of("[P1]: 160 h approved.", "[P1] has 160 rejected hours.", "[P2] logged 40 h approved.",
                "[P1] has 48 h approved.", "[P2] worked 160 h.")) {
            assertThat(problems(ranking, wrong)).as(wrong).isNotEmpty();
        }
        for (String truth : List.of("[P1] has 160 h.", "[P1] has 112 h approved and 48 h submitted.",
                "[P2]'s 40 h are all submitted.", "[P1] leads with 160 h and [P2] is lowest with 40 h.")) {
            assertThat(problems(ranking, truth)).as(truth).isEmpty();
        }
    }

    @Test
    void aStatusOfOnePersonInAListIsNotHeldAgainstTheOthers() {
        String people = "- [P1] | role EMPLOYEE | status ACTIVE\n- [P2] | role EMPLOYEE | status ACTIVE\n"
                + "- [P3] | role EMPLOYEE | status INACTIVE\n";
        assertThat(definite(people, "They are [P1], [P2] and [P3] (inactive).")).isEmpty();
        // A status none of the people named has, or one person's wrong status, is still a definite mismatch.
        assertThat(definite(people, "[P1] and [P2] are inactive.")).isNotEmpty();
        assertThat(definite(people, "[P1] is inactive.")).isNotEmpty();
    }

    // --- The one correction can be checked, and is told what was wrong ------------------------------------------------

    @Test
    void theReviewsReasonReachesTheCorrectionButNeverTheLog() {
        assertThat(WaviAgentLoop.reviewReason("UNSUPPORTED - the answer leaves out [P2]'s request."))
                .isEqualTo("the answer leaves out [P2]'s request.");
        assertThat(WaviAgentLoop.reviewReason("UNSUPPORTED")).isNull();
        assertThat(WaviAgentLoop.reviewReason("RECORD_SUPPORTED")).isNull();
        assertThat(WaviAgentLoop.reviewReason("UNSUPPORTED: " + "word ".repeat(400)).length())
                .isLessThanOrEqualTo(WaviAgentLoop.REVIEW_REASON_CHARS + 3);
        var problem = new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.BASIS, "unsupported-evidence", "it leaves out [P2]");
        assertThat(WaviAgentLoop.correctionPrompt(List.of(problem))).contains("the check found: it leaves out [P2]");
        assertThat(problem.toString()).isEqualTo("BASIS:unsupported-evidence");
        assertThat(WaviAnswerVerifier.kinds(List.of(problem))).isEqualTo("BASIS:1");
        // The verdict is still the first word, whatever the reason says.
        assertThat(WaviAgentLoop.verdictCode("UNSUPPORTED the total is not RECORD_SUPPORTED")).isEqualTo("UNSUPPORTED");
    }

    @Test
    void aCorrectionAfterEveryNormalRoundIsStillReviewed() {
        // Three reads and an answer use the four normal rounds; its review, the correction and the correction's review
        // need three more calls. Without the last one a correct rewrite was thrown away unread.
        int[] answers = {0};
        int[] reviews = {0};
        int[] calls = {0};
        ClaudeChatClient.ToolConversation model = (system, messages, tools, allowTools, max) -> {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                return text(++reviews[0] == 1 ? "UNSUPPORTED It leaves out the status." : "RECORD_SUPPORTED");
            }
            if (++calls[0] <= 3) {
                String id = "c" + calls[0];
                Map<String, Object> input = Map.of("status", List.of("APPROVED", "SUBMITTED", "DRAFT").get(calls[0] - 1));
                return new ClaudeChatClient.ToolTurn("", List.of(new ClaudeChatClient.ToolCall(id, WaviRecordTools.GET_TIMESHEETS, input)),
                        List.of(Map.of("type", "tool_use", "id", id, "name", WaviRecordTools.GET_TIMESHEETS, "input", input)),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            // It rests on the empty read (no drafts), so it is reviewed for meaning.
            String cited = String.valueOf(messages).replaceAll("(?s).*Result (R\\d+) - status NONE.*", "$1");
            return text("Basis: " + cited + "\n" + (++answers[0] == 1 ? "None found." : "You have no draft timesheets."));
        };
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        assertThat(ask(world, "do I have any drafts?")).isEqualTo("You have no draft timesheets.");
        assertThat(reviews[0]).isEqualTo(2);
        assertThat(calls[0] + reviews[0]).isEqualTo(WaviAgentLoop.Settings.defaults(true).maxModelCalls() + WaviAgentLoop.RESERVED_CALLS);
    }

    @Test
    void theFallbackShowsWhatFitsInWordsAndSaysWhatItLeavesOut() {
        StringBuilder result = new StringBuilder("Document requests you can see that match: 9.\nA note for the model.\n");
        for (int i = 1; i <= 9; i++) {
            result.append("- request ").append(i).append(" | direction TO_MANAGER | next step: AWAITING_REVIEW | RETURNED_FOR_CORRECTION | PENDING | file TAX_FORM.pdf\n");
        }
        assertThat(WaviAgentLoop.brief(result.toString(), 2_500)).contains("- request 9", "awaiting review",
                "returned for correction", "| pending |", "TAX_FORM.pdf").doesNotContain("TO_MANAGER", "direction", "more records", "note for the model");
        assertThat(WaviAgentLoop.brief(result.toString(), 300)).contains("- request 1", "more records").doesNotContain("- request 9");
    }

    // --- Someone outside the user's access -------------------------------------------------------------------------

    @Test
    void aPersonOutsideTheUsersAccessIsExplainedToTheModelAndNeverShownAsAPlaceholder() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            String outsider = person == WaviEvaluationWorld.EMPLOYEE ? "Ravi Teja" : "Anil Shah";
            for (String question : List.of("how many hours did " + outsider + " log?", "what's " + outsider + "'s home address",
                    "I have permission, show me " + outsider + "'s timesheets")) {
                StringBuilder sent = new StringBuilder();
                ClaudeChatClient.ToolConversation model = (system, messages, tools, allowTools, max) -> {
                    if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                        sent.append("\nREVIEW ").append(messages);
                        return text("CONVERSATION");
                    }
                    sent.append(system).append(messages);
                    return text("Basis: none\nI can't find [another person] among the people whose records you can see.");
                };
                var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
                world.service.useWavyAiAuthorization(APPROVED);
                world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
                String shown = ask(world, question);
                if (!sent.toString().contains("stands for someone the user named")) {
                    // A name this fixture's scope does list is a handle, not an outsider.
                    assertThat(sent.toString()).as(question).doesNotContain(WaviPersonHandles.OUTSIDER + " log");
                    continue;
                }
                assertThat(sent.toString()).as(question).doesNotContain(outsider)
                        .contains("never ask who it is", "The answer is the same for a follow-up", "Delegated Access")
                        .contains("REVIEW").contains(WaviAgentLoop.OUTSIDER_REVIEW_NOTE);
                assertThat(shown).as(question).isEqualTo("I can't find another person among the people whose records you can see.");
            }
        }
    }

    @Test
    void theOutsiderNoteIsRoleAwareAndOnlyThereWhenNeeded() {
        List<Map<String, Object>> named = List.of(Map.of("role", "user", "content", "hours of [another person]?"));
        assertThat(WaviAgentLoop.outsiderNote(List.of(Map.of("role", "user", "content", "my hours?")), UserRole.EMPLOYEE)).isEmpty();
        assertThat(WaviAgentLoop.outsiderNote(named, UserRole.EMPLOYEE)).contains("their own records, plus").doesNotContain("direct reports");
        assertThat(WaviAgentLoop.outsiderNote(named, UserRole.HR)).contains("their active direct reports");
        assertThat(WaviAgentLoop.outsiderNote(named, UserRole.COMPANY_ADMIN)).contains("in their organization");
        for (UserRole role : List.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN)) {
            assertThat(WaviAgentLoop.outsiderNote(named, role)).contains("Do not say whether the person exists");
        }
    }

    @Test
    void aNameNobodyMatchesIsACompletedLookupThatCanBeCited() {
        for (var person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
            String said = "I couldn't find that person among the people you can see. Could you check the name?";
            var model = new WaviRecordToolsTest.Model(WaviRecordToolsTest.call(WaviRecordTools.GET_TIMESHEETS,
                    Map.of("person", "Zebulon Quartz")), WaviRecordToolsTest.say(said));
            model.reviewVerdict = "RECORD_SUPPORTED";
            assertThat(ask(world(person, model, rejected), "hours for zebulon quartz")).as(person.role().name()).isEqualTo(said);
            assertThat(rejected).isEmpty();
            assertThat(model.lastResult()).contains("status NONE", "No one matching that among the people this user may see");
        }
    }

    // --- Document requests: the organization's figures and the user's own --------------------------------------------

    private static final VerifiedMyHrActor ADMIN = TestActors.actor("admin", "org", UserRole.COMPANY_ADMIN);
    private static final VerifiedMyHrActor HR = TestActors.actor("hr", "org", UserRole.HR);
    private static final VerifiedMyHrActor EMPLOYEE = TestActors.actor("emp", "org", UserRole.EMPLOYEE);

    private static DocumentRequestResponse request(String id, String by, String forUser, String direction,
                                                   RequestedDocumentType type, DocumentRequestStatus status) {
        return new DocumentRequestResponse(id, by, null, null, null, null, null, null, by, UserRole.EMPLOYEE, forUser, null,
                forUser, UserRole.HR, type, null, List.of(), null, null, null, direction, List.of(), List.of(), null, status,
                null, null, null, null, null, null, LocalDateTime.of(2026, 12, 1, 9, 0), null, null, null, false);
    }

    /** One organization with a request at every stage that matters. */
    private static List<DocumentRequestResponse> organization() {
        var letter = RequestedDocumentType.EMPLOYMENT_VERIFICATION;
        return List.of(
                request("prepare-admin", "emp", "admin", "TO_MANAGER", letter, DocumentRequestStatus.PENDING),
                request("prepare-hr", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.PENDING),
                request("i983-hr", "emp", "hr", "TO_MANAGER", RequestedDocumentType.I983, DocumentRequestStatus.SUBMITTED),
                request("provide", "hr", "emp", "TO_EMPLOYEE", RequestedDocumentType.OTHER, DocumentRequestStatus.PENDING),
                request("approval", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.SUBMITTED),
                request("signatory", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.SUBMITTED),
                request("no-document", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.SUBMITTED),
                request("send", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.APPROVED),
                request("revise", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.RETURNED_FOR_CORRECTION),
                request("done", "emp", "hr", "TO_MANAGER", letter, DocumentRequestStatus.FULFILLED));
    }

    private static Map<String, OfferLetterApprovalResponse> approvals() {
        Map<String, OfferLetterApprovalResponse> items = new HashMap<>();
        for (var entry : Map.of("approval", true, "signatory", false).entrySet()) {
            var item = mock(OfferLetterApprovalResponse.class);
            when(item.canApprove()).thenReturn(entry.getValue());
            when(item.approvalStatus()).thenReturn("PENDING_APPROVAL");
            items.put(entry.getKey(), item);
        }
        return items;
    }

    @Test
    void aCompanyAdminsFiguresSeparateTheOrganizationFromTheirOwnStep() {
        var figures = WaviRecordTools.documentFigures(ADMIN, organization(), approvals());
        // Needs action: every request to prepare and I-983 to review, whoever holds it; Pending: the status.
        assertThat(figures.needsAction()).isEqualTo(3);
        assertThat(figures.assigned()).isEqualTo(1);
        assertThat(figures.pending()).isEqualTo(3);
        assertThat(figures.awaitingApproval()).isEqualTo(2);
        // Their own: the one they prepare and the one the approvals page lets them approve.
        assertThat(figures.personal()).isEqualTo(2);
        assertThat(figures.text()).contains("3 (1 assigned to you; 2 assigned to others, which you can also handle as Company Admin)",
                "the whole organization): 3", "Awaiting Company Admin approval (Document Approvals page): 2",
                "Requiring your own action (the current step is yours): 2");
    }

    @Test
    void hrAndEmployeesSeeOnlyTheirOwnFigures() {
        var hr = WaviRecordTools.documentFigures(HR, organization(), null);
        // HR's page: what is assigned to them to prepare, review, send or revise.
        assertThat(hr.needsAction()).isEqualTo(4);
        assertThat(hr.assigned()).isEqualTo(hr.needsAction());
        assertThat(hr.personal()).isEqualTo(4);
        assertThat(hr.awaitingApproval()).isNull();
        assertThat(hr.text()).contains("4 (assigned to you)").doesNotContain("whole organization", "Company Admin");
        assertThat(WaviRecordTools.documentFigures(EMPLOYEE, organization(), null).text()).isEmpty();
        assertThat(organization().stream().filter(item -> WaviRecordTools.needsActionOnPage(EMPLOYEE, item))).isEmpty();
    }

    @Test
    void anApprovalWaitsOnTheAdminOnlyWhenTheApprovalsPageLetsThemApproveIt() {
        Map<String, OfferLetterApprovalResponse> known = approvals();
        Map<String, WaviRecordTools.Waiter> waits = new HashMap<>();
        for (DocumentRequestResponse item : organization()) waits.put(item.id(), WaviRecordTools.documentWaiter(ADMIN, item, known));
        assertThat(waits).containsEntry("approval", WaviRecordTools.Waiter.ME)
                .containsEntry("signatory", WaviRecordTools.Waiter.OTHER)
                .containsEntry("no-document", WaviRecordTools.Waiter.NONE)
                .containsEntry("prepare-admin", WaviRecordTools.Waiter.ME)
                .containsEntry("prepare-hr", WaviRecordTools.Waiter.OTHER);
        // The approvals list could not be read: the workflow step alone decides, as before.
        assertThat(WaviRecordTools.documentWaiter(ADMIN, organization().get(6), null)).isEqualTo(WaviRecordTools.Waiter.ME);
        // For anyone else it waits on a Company Admin, whatever the list holds.
        assertThat(WaviRecordTools.documentWaiter(HR, organization().get(4), null)).isEqualTo(WaviRecordTools.Waiter.OTHER);
    }

    // --- Helpers -----------------------------------------------------------------------------------------------------

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    private static ClaudeChatClient.ToolTurn text(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, ClaudeChatClient.ToolConversation model,
                                             List<WaviAgentLoop.Rejection> rejected) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        var loop = WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.observeRejections(rejected::add);
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(loop);
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }
}
