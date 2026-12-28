package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.dto.myhr.MyHrChatResponse;
import com.waypoint.dto.myhr.MyHrDocumentRequestQueueSummary;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.waypoint.service.DocumentRequestWorkflow.Party;
import static com.waypoint.service.DocumentRequestWorkflow.Step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OFFLINE, no paid calls. The common mechanisms behind the December 9 manual run's failures, each tested through the
 * real code with scripted models and mocked services:
 * <ol>
 *   <li>a document approval count and the list behind it use one workflow definition, and the list separates
 *       approvals, items assigned to the reviewer and items waiting on someone else;</li>
 *   <li>a page opened after records were read never replaces the answer or re-types the question as navigation;</li>
 *   <li>open records are retrievable in one read per module, each saying who it waits on;</li>
 *   <li>a correction starts only when there is time to write AND verify it, and verification of an answer already
 *       written may use the verification reserve, never an unverified answer.</li>
 * </ol>
 */
class WaviDecember9CorrectionsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
    private static final ExternalRecordProcessingAuthorization ALLOW = new ExternalRecordProcessingAuthorization() {
        @Override
        public boolean permits(String organization, UserRole role) {
            return true;
        }

        @Override
        public boolean permitsPersonNames(String organization, UserRole role) {
            return true;
        }
    };

    // --- 1. One workflow definition for counts and lists -------------------------------------------------------------

    @Test
    void theWorkflowStepsFollowTheReminderAndApprovalRules() {
        // Approval workflow (employee request to HR, offer letters): prepare, Company Admin approval, revise, send.
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                DocumentRequestStatus.PENDING)).isEqualTo(Step.PREPARE);
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                DocumentRequestStatus.SUBMITTED)).isEqualTo(Step.ADMIN_APPROVAL);
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.OTHER,
                DocumentRequestStatus.RETURNED_FOR_CORRECTION)).isEqualTo(Step.REVISE);
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.EXPERIENCE_LETTER,
                DocumentRequestStatus.APPROVED)).isEqualTo(Step.SEND);
        assertThat(DocumentRequestWorkflow.step("TO_EMPLOYEE", RequestedDocumentType.OFFER_LETTER,
                DocumentRequestStatus.SUBMITTED)).isEqualTo(Step.ADMIN_APPROVAL);
        // Signed I-983: HR review, then the employee's correction; an approved I-983 is done.
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.I983,
                DocumentRequestStatus.SUBMITTED)).isEqualTo(Step.I983_REVIEW);
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.I983,
                DocumentRequestStatus.RETURNED_FOR_CORRECTION)).isEqualTo(Step.I983_CORRECTION);
        assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.I983,
                DocumentRequestStatus.APPROVED)).isEqualTo(Step.CLOSED);
        // HR asked an employee for a document: the employee provides it. A submitted one has no defined next step,
        // so it is never counted as anyone's approval.
        assertThat(DocumentRequestWorkflow.step("TO_EMPLOYEE", RequestedDocumentType.OTHER,
                DocumentRequestStatus.PENDING)).isEqualTo(Step.PROVIDE_DOCUMENT);
        assertThat(DocumentRequestWorkflow.step("TO_EMPLOYEE", RequestedDocumentType.OTHER,
                DocumentRequestStatus.SUBMITTED)).isEqualTo(Step.NO_STEP);
        for (DocumentRequestStatus done : List.of(DocumentRequestStatus.FULFILLED, DocumentRequestStatus.REJECTED,
                DocumentRequestStatus.CANCELLED)) {
            assertThat(DocumentRequestWorkflow.step("TO_MANAGER", RequestedDocumentType.OTHER, done)).isEqualTo(Step.CLOSED);
        }
        // Who acts, and which steps are decisions rather than preparation.
        assertThat(DocumentRequestWorkflow.party(Step.PREPARE)).isEqualTo(Party.RECIPIENT);
        assertThat(DocumentRequestWorkflow.party(Step.I983_CORRECTION)).isEqualTo(Party.REQUESTER);
        assertThat(DocumentRequestWorkflow.party(Step.ADMIN_APPROVAL)).isEqualTo(Party.ANY_COMPANY_ADMIN);
        assertThat(DocumentRequestWorkflow.party(Step.NO_STEP)).isEqualTo(Party.NOBODY);
        assertThat(DocumentRequestWorkflow.actingUserId(Step.PREPARE, "by", "for")).isEqualTo("for");
        assertThat(DocumentRequestWorkflow.actingUserId(Step.I983_CORRECTION, "by", "for")).isEqualTo("by");
        assertThat(DocumentRequestWorkflow.actingUserId(Step.ADMIN_APPROVAL, "by", "for")).isNull();
        assertThat(DocumentRequestWorkflow.isApproval(Step.ADMIN_APPROVAL)).isTrue();
        assertThat(DocumentRequestWorkflow.isApproval(Step.PREPARE)).isFalse();
    }

    private static final VerifiedMyHrActor ADMIN = TestActors.companyAdmin("admin-1", "org-1");
    private static final VerifiedMyHrActor HR = TestActors.hr("hr-1", "org-1");

    /** The December 9 situation, generalised: approvals, an item assigned to the Admin, and items waiting on others. */
    private static List<DocumentRequestResponse> organizationRequests() {
        return List.of(
                // HR asked the Admin for a verification letter: assigned to the Admin to prepare, not an approval.
                document("d1", "hr-1", "Test HR", "admin-1", "Test Admin", "TO_MANAGER",
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, "Verification letter", DocumentRequestStatus.PENDING),
                // An employee's experience letter HR submitted for approval: any Company Admin approves it.
                document("d2", "emp-1", "Test Employee", "hr-1", "Test HR", "TO_MANAGER",
                        RequestedDocumentType.EXPERIENCE_LETTER, "Experience letter", DocumentRequestStatus.SUBMITTED),
                // A document HR asked an employee for, stored as SUBMITTED: no defined next step, nobody's approval.
                document("d3", "hr-1", "Test HR", "emp-1", "Test Employee", "TO_EMPLOYEE",
                        RequestedDocumentType.OTHER, "Direct deposit authorization", DocumentRequestStatus.SUBMITTED),
                // A Signed I-983 waiting for the assigned HR reviewer, and a request HR is preparing.
                document("d4", "emp-1", "Test Employee", "hr-1", "Test HR", "TO_MANAGER",
                        RequestedDocumentType.I983, "Signed I-983", DocumentRequestStatus.SUBMITTED),
                document("d5", "emp-1", "Test Employee", "hr-1", "Test HR", "TO_MANAGER",
                        RequestedDocumentType.EMPLOYMENT_VERIFICATION, "Salary letter", DocumentRequestStatus.PENDING));
    }

    private static DocumentRequestResponse document(String id, String byId, String byName, String forId, String forName,
                                                    String direction, RequestedDocumentType type, String title,
                                                    DocumentRequestStatus status) {
        return new DocumentRequestResponse(id, byId, null, null, null, null, null, null, byName, UserRole.EMPLOYEE,
                forId, null, forName, UserRole.HR, type, title, List.of(), null, null, null, direction, List.of(),
                List.of(), null, status, null, null, null, null, null, null, LocalDateTime.of(2026, 12, 1, 9, 0), null,
                null, null, false);
    }

    private static final class Clients {
        final ClaudeChatClient claude = mock(ClaudeChatClient.class);
        final DocumentRequestService documents = mock(DocumentRequestService.class);
        final MyHrChatService service = new MyHrChatService(claude, mock(OllamaClient.class), mock(TimesheetService.class),
                mock(ProfileChangeRequestService.class), mock(EmployeeManagementService.class), documents,
                "claude", null, false, false);
    }

    @Test
    void anAdminsDocumentListSeparatesApprovalsAssignedWorkAndWorkWaitingOnOthers() {
        Clients clients = new Clients();
        when(clients.documents.list("admin-1")).thenReturn(organizationRequests());

        MyHrChatResponse list = clients.service.reviewQueueItemsResponse(ADMIN, WaviTools.ReviewQueue.DOCUMENT_REQUESTS);

        // The approval, the one assigned to the Admin, and the two on the Admin's "Needs action" page that HR was
        // asked to handle: each said for what it is, so the organization's count is never taken for the Admin's own.
        assertThat(list.message()).startsWith("4 document requests from 2 people are waiting for action in your organization "
                + "(1 awaiting Company Admin approval in your organization; 1 assigned to you to act on; 2 assigned to "
                + "others, which you can also handle as Company Admin):");
        assertThat(list.message()).contains("(awaiting preparation by Test HR; you can also handle it as Company Admin)")
                .contains("(awaiting I-983 review by Test HR; you can also handle it as Company Admin)")
                .contains("Needs action (Document Requests page and the dashboard): 3 (1 assigned to you; 2 assigned to others")
                .contains("Status Pending (Document Requests page, the whole organization): 2")
                .contains("Requiring your own action (the current step is yours): 2");
        assertThat(list.message()).contains("Test Employee - Experience letter, requested Tue Dec 1, 2026 (awaiting your approval)")
                .contains("Test HR - Verification letter, requested Tue Dec 1, 2026 (for you to prepare)");
        // The submitted direct-deposit form is not an approval: it is reported as open with no defined step.
        assertThat(list.message()).doesNotContain("Direct deposit authorization (awaiting");
        assertThat(list.message()).contains("In all, 5 document requests are open in your organization; the other 1 "
                        + "isn't waiting for you")
                .contains("1 open, with no further workflow step defined");
    }

    @Test
    void anAdminsDocumentCountUsesTheSameDefinitionsAsTheList() {
        Clients clients = new Clients();
        when(clients.documents.list("admin-1")).thenReturn(organizationRequests());
        // The service's approval count, computed with the same workflow definition over the same records, is 1.
        when(clients.documents.queueSummary("admin-1")).thenReturn(new MyHrDocumentRequestQueueSummary(5, 2, 1, 0, 1, 0));

        String count = clients.service.chat(ADMIN, "How many documents are waiting for my approval?", List.of()).message();

        assertThat(count).isEqualTo("There are 1 submitted document request awaiting Company Admin approval. Also, 1 "
                + "document request is assigned to you to act on (for example to prepare).");
        MyHrChatResponse list = clients.service.reviewQueueItemsResponse(ADMIN, WaviTools.ReviewQueue.DOCUMENT_REQUESTS);
        assertThat(list.message()).contains("1 awaiting Company Admin approval").contains("1 assigned to you to act on");
    }

    @Test
    void hrKeepsItsAssignedDocumentQueueAndSeesWhichStepEachItemIs() {
        Clients clients = new Clients();
        when(clients.documents.list("hr-1")).thenReturn(organizationRequests());

        MyHrChatResponse list = clients.service.reviewQueueItemsResponse(HR, WaviTools.ReviewQueue.DOCUMENT_REQUESTS);

        // HR: the PENDING request assigned to them and the Signed I-983 to review; never the Admin's approval.
        assertThat(list.message()).startsWith("2 document requests from 1 person are waiting for your action:");
        assertThat(list.message()).contains("Signed I-983, requested Tue Dec 1, 2026 (for your I-983 review)")
                .contains("Salary letter, requested Tue Dec 1, 2026 (for you to prepare)")
                .doesNotContain("Experience letter").doesNotContain("Verification letter");
    }

    // --- 2. Navigation supplements an answer -------------------------------------------------------------------------

    private static final class Script implements ClaudeChatClient.ToolConversation, CompliantModel.ReviewStub {
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final AtomicInteger answers = new AtomicInteger();
        final AtomicInteger reviews = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> behaviour;
        private final Function<Integer, String> verdicts;
        private final long answerMillis;
        private final long reviewMillis;

        Script(Function<Integer, ClaudeChatClient.ToolTurn> behaviour) {
            this(behaviour, review -> null, 0, 0);
        }

        Script(Function<Integer, ClaudeChatClient.ToolTurn> behaviour, Function<Integer, String> verdicts,
               long answerMillis, long reviewMillis) {
            this.behaviour = behaviour;
            this.verdicts = verdicts;
            this.answerMillis = answerMillis;
            this.reviewMillis = reviewMillis;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) {
                pause(reviewMillis);
                String verdict = verdicts.apply(reviews.incrementAndGet());
                if (verdict == null) verdict = CompliantModel.reviewVerdict(String.valueOf(messages));
                return new ClaudeChatClient.ToolTurn(verdict, List.of(), List.of(), ClaudeChatClient.RouteUsage.NONE, "review");
            }
            requests.add(List.copyOf(messages));
            ClaudeChatClient.ToolTurn turn = behaviour.apply(answers.incrementAndGet());
            if (!turn.wantsTools()) pause(answerMillis);
            return turn;
        }

        private static void pause(long millis) {
            if (millis <= 0) return;
            try {
                Thread.sleep(millis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ClaudeChatClient.ToolTurn use(String name, Map<String, Object> input) {
        return new ClaudeChatClient.ToolTurn(null, List.of(new ClaudeChatClient.ToolCall("toolu_" + name, name, input)),
                List.of(Map.of("type", "tool_use", "id", "toolu_" + name, "name", name, "input", input)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static WaviAgentLoop.Outcome run(WaviEvaluationWorld.Person person, ClaudeChatClient.ToolConversation model,
                                             WaviAgentLoop.Settings settings, Duration reserve, String question) {
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        options.externalPolicyApproved = true;
        var world = new WaviEvaluationWorld(person, options);
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(model, ALLOW, settings, Clock.systemUTC());
        if (reserve != null) loop.useVerificationReserve(reserve);
        world.service.useAgentLoop(loop);
        return loop.run(world.actor, question, List.of(), null, TODAY, world.service.toolLayer());
    }

    private static WaviAgentLoop.Outcome run(WaviEvaluationWorld.Person person, Script script, String question) {
        return run(person, script, WaviAgentLoop.Settings.defaults(true), null, question);
    }

    @Test
    void aPageOpenedAfterRecordsNeverRetypesTheQuestionAsNavigation() {
        assertThat(WaviAgentLoop.keepsQuestionType(null, WaviTools.OPEN_PAGE)).isTrue();
        assertThat(WaviAgentLoop.keepsQuestionType(WaviRecordTools.GET_DOCUMENT_REQUESTS, WaviTools.OPEN_PAGE)).isFalse();
        assertThat(WaviAgentLoop.keepsQuestionType(WaviTools.WORKFLOW_HELP, WaviTools.OPEN_PAGE)).isFalse();
        assertThat(WaviAgentLoop.keepsQuestionType(WaviTools.OPEN_PAGE, WaviRecordTools.GET_TIMESHEETS)).isTrue();

        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of("status", "OPEN"));
            case 2 -> use(WaviTools.OPEN_PAGE, Map.of("page", "DOCUMENT_REQUESTS"));
            default -> say("The Employment verification letter requests are still open.\nBasis: R1, R2");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.HR, claude, "what document requests are still open?");

        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        // The conversation state keeps the record question, not "open a page".
        assertThat(outcome.lastTool()).isEqualTo(WaviRecordTools.GET_DOCUMENT_REQUESTS);
        assertThat(claude.requests).hasSize(3);
    }

    @Test
    void anAnswerCitingRecordsButSayingOnlyWhereToLookIsSentBackOnce() {
        // EMP-PENDING of the December 9 run: records were read and cited, then only a page button was the answer.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of("status", "OPEN"));
            case 2 -> use(WaviTools.OPEN_PAGE, Map.of("page", "DOCUMENT_REQUESTS"));
            case 3 -> say("You can view and manage your pending requests on the Document Requests page below.\nBasis: R1, R2");
            default -> say("The Employment verification letter requests are open and awaiting the requested document; "
                    + "the button below opens them.\nBasis: R1, R2");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.HR, claude, "what are my pending requests?");

        assertThat(claude.requests).as(outcome.kind() + " " + outcome.reason()).hasSize(4);
        assertThat(String.valueOf(claude.requests.get(3))).contains("only points to a page");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(outcome.text()).contains("awaiting the requested document");
    }

    @Test
    void aRecordAnswerWithAPageIsNotMistakenForNavigationOnly() {
        // Figures, people and record words are content: the rule never fires on a real answer with a button.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of());
            case 2 -> use(WaviTools.OPEN_PAGE, Map.of("page", "DOCUMENT_REQUESTS"));
            default -> say("All of them are Employment verification letter requests, still PENDING.\nBasis: R1, R2");
        });
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.HR, claude, "which document requests are there?");
        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(claude.requests).hasSize(3);
    }

    // --- 3. Open records, and who they wait on ------------------------------------------------------------------------

    @Test
    void openRecordsAreReadInOneCallAndSayWhoTheyWaitOn() {
        Script claude = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of("status", "OPEN"))
                : say("Done.\nBasis: R1"));
        run(WaviEvaluationWorld.HR, claude, "what is open?");
        String result = String.valueOf(claude.requests.get(1));
        // Requests addressed to HR are HR's to prepare; the one addressed to the Admin waits on the Admin, not on HR.
        assertThat(result).contains("status FOUND").contains("next step: awaiting preparation | action type preparation (provide or prepare the document) | waiting on: you")
                .contains("waiting on: [[V1]]");
    }

    @Test
    void openTimesheetsAreThoseStillInProgressNeverApprovedOnes() {
        Script all = new Script(call -> call == 1 ? use(WaviRecordTools.GET_TIMESHEETS, Map.of()) : say("Done.\nBasis: R1"));
        run(WaviEvaluationWorld.EMPLOYEE, all, "my timesheets");
        Script open = new Script(call -> call == 1
                ? use(WaviRecordTools.GET_TIMESHEETS, Map.of("status", "OPEN")) : say("Done.\nBasis: R1"));
        run(WaviEvaluationWorld.EMPLOYEE, open, "my open timesheets");
        String everything = String.valueOf(all.requests.get(1));
        String inProgress = String.valueOf(open.requests.get(1));
        assertThat(everything).contains(" | APPROVED | ");
        assertThat(inProgress).doesNotContain(" | APPROVED | ");
        if (everything.contains(" | SUBMITTED | ")) assertThat(inProgress).contains(" | SUBMITTED | ");
    }

    @Test
    void openIsAValidStatusForEveryModuleWithAnOpenState() {
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, new WaviEvaluationWorld.Options());
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(new Script(call -> say("x")), ALLOW,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        WaviToolLayer layer = world.service.toolLayer();
        for (String tool : List.of(WaviRecordTools.GET_DOCUMENT_REQUESTS, WaviRecordTools.GET_PROFILE_CHANGE_REQUESTS,
                WaviRecordTools.GET_TIMESHEETS)) {
            WaviTool definition = layer.registry().find(tool).orElseThrow();
            assertThat(definition.description()).as(tool).contains("OPEN");
            assertThat(definition.schema().validate(Map.of("status", "OPEN"), TODAY).valid()).as(tool).isTrue();
        }
    }

    // --- 4. The execution budget --------------------------------------------------------------------------------------

    private static WaviAgentLoop.Settings fast(Duration deadline) {
        WaviAgentLoop.Settings defaults = WaviAgentLoop.Settings.defaults(true);
        return new WaviAgentLoop.Settings(true, defaults.maxModelCalls(), defaults.maxToolCalls(), deadline,
                defaults.maxOutputTokens(), defaults.maxTotalTokens(), defaults.maxToolResultChars(),
                defaults.maxTotalToolChars(), defaults.maxHistoryMessages(), defaults.perUserPerHour(),
                defaults.maxConcurrent(), defaults.breakerThreshold(), defaults.breakerPause());
    }

    @Test
    void aCorrectionStartsOnlyWhenItCanAlsoBeVerified() {
        // A 20 s deadline (the earlier default; the default is now 30 s) keeps the timing arithmetic below concrete.
        WaviAgentLoop.Settings defaults = WaviAgentLoop.Settings.defaults(true);
        WaviAgentLoop.Settings twentySeconds = new WaviAgentLoop.Settings(true, defaults.maxModelCalls(), defaults.maxToolCalls(),
                Duration.ofSeconds(20), defaults.maxOutputTokens(), defaults.maxTotalTokens(), defaults.maxToolResultChars(),
                defaults.maxTotalToolChars(), defaults.maxHistoryMessages(), defaults.perUserPerHour(), defaults.maxConcurrent(),
                defaults.breakerThreshold(), defaults.breakerPause());
        WaviAgentLoop loop = WaviAgentLoop.withRecordTools(new Script(call -> say("x")), ALLOW, twentySeconds, Clock.systemUTC());
        assertThat(WaviAgentLoop.DEFAULT_VERIFICATION_RESERVE).isEqualTo(Duration.ofSeconds(8));
        // The November approval follow-up: a 5.5 s answer and a 4.8 s review so far, correction considered at 16 s.
        WaviAgentLoop.Timing timing = new WaviAgentLoop.Timing();
        timing.answered(Duration.ofMillis(2222).toNanos());
        timing.answered(Duration.ofMillis(5539).toNanos());
        timing.reviewed(Duration.ofMillis(4820).toNanos());
        assertThat(loop.correctionFits(Duration.ofSeconds(16).toNanos(), timing)).isTrue();
        // Later, the correction and its review would not both finish in time: none is started.
        assertThat(loop.correctionFits(Duration.ofMillis(18_000).toNanos(), timing)).isFalse();
        // Past the deadline no new answer is ever started.
        assertThat(loop.correctionFits(Duration.ofSeconds(21).toNanos(), new WaviAgentLoop.Timing())).isFalse();
        // Without the reserve the same correction would not fit: the reserve is what lets it be verified.
        loop.useVerificationReserve(Duration.ZERO);
        assertThat(loop.correctionFits(Duration.ofSeconds(16).toNanos(), timing)).isFalse();
    }

    @Test
    void aCorrectionThatEndsPastTheDeadlineIsStillVerifiedNotDiscarded() {
        // Scaled-down replay of the November follow-up: the draft's review sends it back, the correction finishes past
        // the deadline, and its evidence review still runs within the verification reserve.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"));
            case 2 -> say("Basis: none\nNothing to report.");
            default -> say("No timesheets were found for this week, 2026-12-07 to 2026-12-13.\nBasis: R1");
        }, review -> review == 1 ? "UNSUPPORTED" : "RECORD_SUPPORTED", 500, 600);
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, fast(Duration.ofMillis(1500)),
                Duration.ofMillis(1500), "who submitted timesheets this week?");

        assertThat(outcome.kind()).as(outcome.reason() + " " + outcome.problems()).isEqualTo(WaviAgentLoop.Kind.ANSWERED);
        assertThat(claude.reviews.get()).isEqualTo(2);
        assertThat(outcome.text()).contains("2026-12-07 to 2026-12-13");
    }

    @Test
    void aCorrectionThatCouldNotBeVerifiedInTimeIsNotStarted() {
        // The same turn without a reserve: writing and verifying a correction cannot fit, so the safe fallback is
        // returned at once - no correction call, no unverified answer.
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"));
            case 2 -> say("Basis: none\nNothing to report.");
            default -> say("No timesheets were found for this week, 2026-12-07 to 2026-12-13.\nBasis: R1");
        }, review -> "UNSUPPORTED", 500, 600);
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, fast(Duration.ofMillis(1500)),
                Duration.ZERO, "who submitted timesheets this week?");

        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.FALLBACK);
        assertThat(outcome.text()).doesNotContain("Nothing to report");
        assertThat(claude.requests).as("no correction call").hasSize(2);
        assertThat(claude.reviews.get()).isEqualTo(1);
    }

    @Test
    void aCorrectionRepeatingTheRejectedAnswerIsNotReviewedAgain() {
        Script claude = new Script(call -> switch (call) {
            case 1 -> use(WaviRecordTools.GET_TIMESHEETS, Map.of("period", "2026-12-07/2026-12-13"));
            default -> say("Basis: none\nNothing to report.");
        }, review -> "UNSUPPORTED", 0, 0);
        WaviAgentLoop.Outcome outcome = run(WaviEvaluationWorld.ADMIN, claude, "who submitted timesheets this week?");

        assertThat(outcome.kind()).isEqualTo(WaviAgentLoop.Kind.FALLBACK);
        assertThat(claude.reviews.get()).as("only the first answer was reviewed").isEqualTo(1);
    }
}
