package com.waypoint.service;

import com.mongodb.client.MongoDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Why correct records still ended in incomplete answers, failed checks or an unhelpful fallback: tested as rules about
 * lists, counts, steps, corrections and the fallback, not as the questions that exposed them.
 */
class WaviAnswerCompletenessTest {

    // --- Evidence: a queue of document requests at different steps --------------------------------------------------

    private static WaviToolResult.Row document(String person, String status, String type, String step, LocalDate due) {
        return new WaviToolResult.Row(person, status, null, null, Map.of(), Map.of("due", due))
                .asRecord(WaviToolResult.Module.DOCUMENT_REQUEST, type, Set.of(step));
    }

    private static final String QUEUE = """
            3 document requests from 2 people are waiting for your action:
            - document request: [P1] - Employment verification letter (for you to prepare); about [P1]; status PENDING; due 2026-12-18
            - document request: [P1] - Signed I-983 (for your I-983 review); about [P1]; status SUBMITTED; due 2026-12-17
            - document request: [P2] - Employment verification letter (for you to prepare); about [P2]; status PENDING; due 2026-12-12
            By person they are about: [P1]: 2; [P2]: 1.
            By kind: Employment verification letter: 2; Signed I-983: 1.
            """;

    private static WaviAnswerVerifier.Evidence queue() {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(QUEUE, true, List.of(
                document("[P1]", "PENDING", "EMPLOYMENT_VERIFICATION", "PREPARE", LocalDate.of(2026, 12, 18)),
                document("[P1]", "SUBMITTED", "I983", "I983_REVIEW", LocalDate.of(2026, 12, 17)),
                document("[P2]", "PENDING", "EMPLOYMENT_VERIFICATION", "PREPARE", LocalDate.of(2026, 12, 12))));
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        evidence.addWords("Signed Experience Employment verification letter Waiting You Prepare Review");
        return evidence;
    }

    private static List<WaviAnswerVerifier.Problem> problems(String answer) {
        return WaviAnswerVerifier.verify(answer, queue());
    }

    private static List<WaviAnswerVerifier.Kind> definite(String answer) {
        return problems(answer).stream().map(WaviAnswerVerifier.Problem::kind)
                .filter(kind -> kind != WaviAnswerVerifier.Kind.ASSOCIATION).toList();
    }

    @Test
    void aRowThatStatesItsOwnStepIsNotHeldToTheStepOfItsHeading() {
        assertThat(problems("""
                3 document requests are waiting for your review:
                - [P1]: Employment verification letter, due 2026-12-18 (for you to prepare)
                - [P1]: Signed I-983, due 2026-12-17 (for your review)
                - [P2]: Employment verification letter, due 2026-12-12 (for you to prepare)""")).isEmpty();
    }

    @Test
    void aWrongStepIsStillRefusedWhetherTheRowOrItsHeadingStatesIt() {
        for (String wrong : List.of("You need to review [P2]'s employment verification letter.",
                "Waiting for your review:\n- [P2]: Employment verification letter",
                "Waiting for your action:\n- [P2]: Employment verification letter (for you to send)")) {
            assertThat(definite(wrong)).as(wrong).contains(WaviAnswerVerifier.Kind.ACTION);
        }
    }

    @Test
    void theQueueSupportsItsDueDatesAndItsCountsPerPersonAndKind() {
        for (String truth : List.of("[P1] has 2 requests waiting on you and [P2] has 1.",
                "[P2]'s employment verification letter was due 2026-12-12.")) {
            assertThat(definite(truth)).as(truth).isEmpty();
        }
        for (String wrong : List.of("[P2] has 3 requests waiting on you.", "[P2]'s employment verification letter is due 2026-12-17.",
                "4 document requests are waiting for your action.")) {
            assertThat(problems(wrong)).as(wrong).isNotEmpty();
        }
    }

    @Test
    void theNumberInAFormsNameIsNotAFigure() {
        assertThat(problems("[P1] submitted a Signed I-983, due 2026-12-17.")).isEmpty();
        assertThat(definite("[P1] submitted 983 requests.")).contains(WaviAnswerVerifier.Kind.NUMBER);
        assertThat(definite("[P1] submitted an I-129.")).contains(WaviAnswerVerifier.Kind.NUMBER);
    }

    @Test
    void aCountOfWhatTheAnswerItselfListsIsReviewedNotRefused() {
        String grouped = "**Employment verification letter (2):** [P1], [P2]";
        assertThat(definite(grouped)).isEmpty();
        // A count of something else is refused as before.
        assertThat(definite("**Employment verification letter (6):** [P1], [P2]")).isNotEmpty();
    }

    @Test
    void aStepOnAKindOfRecordNothingReadShowsIsNeverPassedUnchecked() {
        assertThat(problems("You need to prepare an experience letter.")).isNotEmpty();
        assertThat(definite("You need to prepare an employment verification letter.")).isEmpty();
        assertThat(problems("You need to prepare an employment verification letter for [P1].")).isEmpty();
    }

    @Test
    void aWiderFigureIsNotPassedAsTheUsersOwnNorAsAnotherKindOfRecord() {
        var totals = new WaviAnswerVerifier.Evidence();
        totals.addResult("""
                Waiting for your action:
                - Reviews (in your organization): 13 submitted timesheets to review; 7 pending profile change requests.
                - Document requests needing action in your organization: 12 (3 assigned to you; 9 assigned to others).
                """);
        totals.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        for (String wrong : List.of("12 document requests are assigned to you.", "You have 9 profile changes to review.",
                "You have 7 timesheets to review.")) {
            assertThat(WaviAnswerVerifier.verify(wrong, totals)).as(wrong).isNotEmpty();
        }
        for (String truth : List.of("3 document requests are assigned to you.", "You have 7 profile changes to review.",
                "12 document requests need action in your organization, and 3 are assigned to you.",
                "You have 13 timesheets to review.")) {
            assertThat(WaviAnswerVerifier.verify(truth, totals)).as(truth).isEmpty();
        }
    }

    // --- Corrections ------------------------------------------------------------------------------------------------

    @Test
    void theCorrectionIsToldWhichStatementIsWrongAndToWriteTheWholeAnswer() {
        var found = problems("[P1] has 2 requests. [P2] has 47 requests.");
        assertThat(found).hasSize(1);
        assertThat(WaviAgentLoop.correctionPrompt(found)).contains("47", "in your words: \"[P2] has 47 requests.\"",
                "whole answer", "has not seen any of it");
        // The statement never changes what the finding is, and never reaches a log line.
        assertThat(found).containsExactly(new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.NUMBER, "47"));
        assertThat(found.getFirst().toString()).isEqualTo("NUMBER:47");
    }

    private static final String WRONG = "You can see 47 people.";
    private static final String RIGHT = "You can see 3 people.";

    private static String scripted(List<String> drafts, List<WaviAgentLoop.Rejection> rejected, int[] calls) {
        ClaudeChatClient.ToolConversation model = (system, messages, tools, allowTools, max) -> {
            calls[0]++;
            if (WaviAgentLoop.EVIDENCE_REVIEW_PROMPT.equals(system)) return text("RECORD_SUPPORTED");
            if (!String.valueOf(messages).contains("Result R")) {
                return new ClaudeChatClient.ToolTurn("", List.of(new ClaudeChatClient.ToolCall("c1", WaviRecordTools.GET_PEOPLE, Map.of())),
                        List.of(Map.of("type", "tool_use", "id", "c1", "name", WaviRecordTools.GET_PEOPLE, "input", Map.of())),
                        ClaudeChatClient.RouteUsage.NONE, "scripted");
            }
            return text(drafts.get(Math.min(rejected.size(), drafts.size() - 1)));
        };
        return ask(WaviEvaluationWorld.HR, model, rejected, "how many people can I see?");
    }

    @Test
    void aFailedCorrectionIsCorrectedOnceMoreWithinTheSameCallLimit() {
        List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
        int[] calls = {0};
        // The second draft only points at an answer the user never saw.
        assertThat(scripted(List.of(WRONG, "The full list is above.", RIGHT), rejected, calls)).isEqualTo(RIGHT);
        assertThat(rejected).extracting(WaviAgentLoop.Rejection::attempt).containsExactly(1, 2);
        assertThat(calls[0]).isLessThanOrEqualTo(WaviAgentLoop.Settings.defaults(true).maxModelCalls() + WaviAgentLoop.RESERVED_CALLS);
    }

    @Test
    void correctionsStopAfterTheSecondAndNoUnverifiedFigureIsShown() {
        List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
        int[] calls = {0};
        String shown = scripted(List.of(WRONG, "You can see 48 people.", "You can see 49 people.", RIGHT), rejected, calls);
        assertThat(rejected).extracting(WaviAgentLoop.Rejection::attempt).containsExactly(1, 2, 3);
        assertThat(shown).doesNotContain("47", "48", "49");
    }

    // --- What the tools say -------------------------------------------------------------------------------------------

    @Test
    void hrsDocumentQueueIsWorkToActOnWithEverythingAnAnswerMayState() {
        List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
        var model = new WaviRecordToolsTest.Model(WaviRecordToolsTest.call(WaviTools.GET_REVIEW_QUEUE,
                Map.of("queue", "DOCUMENT_REQUESTS", "detail", "LIST")),
                WaviRecordToolsTest.say("2 document requests are waiting for your action:\n- [P1]: for you to prepare\n- [P2]: for you to prepare"));
        String shown = ask(WaviEvaluationWorld.HR, model, rejected, "which documents need me?");
        assertThat(model.lastResult()).contains("2 document requests from 2 people are waiting for your action",
                "By person they are about: ", "By kind: ", "By step: for you to prepare: 2", "status PENDING", "Requiring your own action")
                .doesNotContain("waiting for your review");
        assertThat(rejected).isEmpty();
        assertThat(shown).startsWith("2 document requests").doesNotContain("[P");
    }

    @Test
    void anAnswerThatOnlyAnnouncesAQueueIsRefusedForEveryReviewer() {
        for (var person : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.ADMIN)) {
            for (String announced : List.of("Here is who is waiting for your review right now.", "There are items waiting for review.")) {
                List<WaviAgentLoop.Rejection> rejected = new ArrayList<>();
                var model = new WaviRecordToolsTest.Model(WaviRecordToolsTest.call(WaviTools.GET_REVIEW_QUEUE,
                        Map.of("queue", "TIMESHEETS", "detail", "LIST")), WaviRecordToolsTest.say(announced));
                assertThat(ask(person, model, rejected, "who has timesheets I still need to look at?")).as(announced)
                        .doesNotContain(announced).contains("Asha Rao");
                assertThat(rejected).as(announced).isNotEmpty();
            }
        }
    }

    @Test
    void theAgentsReviewQueueHasRoomForEveryItemItMayList() {
        assertThat(WaviToolLayer.replyLimit(WaviTools.GET_REVIEW_QUEUE)).isEqualTo(WaviAgentLoop.MAX_TOOL_RESULT_CHARS);
        // The replies users are shown as written keep their limit.
        for (String tool : List.of(WaviTools.FIND_PEOPLE, WaviTools.GET_TEAM_TIMESHEETS, WaviTools.GET_MY_REQUESTS)) {
            assertThat(WaviToolLayer.replyLimit(tool)).as(tool).isEqualTo(WaviToolLayer.MAX_REPLY_CHARS);
        }
    }

    // --- One person, one handle ---------------------------------------------------------------------------------------

    private static WaviPersonHandles handles(List<WaviPersonHandles.Person> visible) {
        return new WaviPersonHandles(new WaviPersonHandles.Registry(Duration.ofHours(3), 10).table("admin", "session", 0), visible);
    }

    @Test
    void aManagerListedByNameAndByAccountIsOnePerson() {
        var byName = new WaviPersonHandles.Person(null, "Dana Shore");
        var byAccount = new WaviPersonHandles.Person("u-1", "Dana Shore");
        // Whichever entry comes first, text naming them and their own record give the same handle, which is theirs.
        for (var visible : List.of(List.of(byName, byAccount), List.of(byAccount, byName))) {
            var handles = handles(visible);
            String written = handles.hide("requested by dana shore");
            assertThat(written).isEqualTo("requested by [" + handles.handleOf(byAccount) + "]");
            assertThat(handles.reveal(written, visible).text()).isEqualTo("requested by Dana Shore");
        }
    }

    @Test
    void namesThatAreNotSurelyOnePersonAreStillKeptApartAndHidden() {
        var one = new WaviPersonHandles.Person("u-1", "Dana Shore");
        var two = new WaviPersonHandles.Person("u-2", "Dana Shore");
        assertThat(handles(List.of(new WaviPersonHandles.Person(null, "Dana Shore"), one, two)).hide("by Dana Shore"))
                .isEqualTo("by [person with an ambiguous name]");
        var nameOnly = new WaviPersonHandles.Person(null, "Morgan Vale");
        var handles = handles(List.of(one, nameOnly));
        assertThat(handles.hide("by Morgan Vale")).matches("by \\[P\\d+]").doesNotContain(handles.handleOf(one));
    }

    // --- Hours that do not count ----------------------------------------------------------------------------------------

    private static final String REASONS = """
            Hours Overview within 2026-11-01 to 2026-11-30: 160 h in total (approved 112 h, submitted awaiting review 48 h).
            Why Hours Overview for [P1] is less than their 7 timesheets overlapping the period added together: these hours on those timesheets do not count. Not counted: 64 h on days outside the period; 44 h inside the period on rejected timesheets.
            - [P1] | 2026-11-16 to 2026-11-22 | REJECTED | 44 h | submitted 2026-11-20
            - [P1] | 2026-11-16 to 2026-11-22 | SUBMITTED | 40 h | submitted 2026-11-25
            """;

    private static WaviToolResult.Row week(String status, int hours) {
        return new WaviToolResult.Row("[P1]", status, LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 22),
                Map.of("hours", BigDecimal.valueOf(hours)), Map.of()).asRecord(WaviToolResult.Module.TIMESHEET, null, Set.of());
    }

    private static List<WaviAnswerVerifier.Problem> reasons(String answer) {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(REASONS, true, List.of(week("REJECTED", 44), week("SUBMITTED", 40)));
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    @Test
    void eachReasonKeepsItsOwnHours() {
        for (String truth : List.of("64 h fall outside November and 44 h are on a rejected timesheet.",
                "[P1]'s total is 160 h because 64 h are on days outside November and 44 h were rejected.",
                "Rejected timesheets:\n- [P1]: 44 h")) {
            assertThat(reasons(truth)).as(truth).isEmpty();
        }
        for (String wrong : List.of("[P1]'s total is lower because 64 h were rejected.", "64 h of theirs were rejected.",
                "44 h fall on days outside November.", "[P1] logged 44 h in the week of 2026-11-16.")) {
            assertThat(reasons(wrong)).as(wrong).isNotEmpty();
        }
    }

    @Test
    void hoursGivenForSeveralReasonsAreReviewedForTheirReason() {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult("Hours Overview within 2026-11-01 to 2026-11-30: 73 h in total (approved 56 h, submitted awaiting review 17 h).\n"
                + "Why Hours Overview for you is less than your 6 timesheets overlapping the period added together: these hours "
                + "do not count. " + WaviRecordTools.NOT_COUNTED + "58 h on days outside the period; 35 h inside the period on "
                + "rejected timesheets; 14 h inside the period on days another submission of the same days decides.");
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        for (String stated : List.of("14 h fall outside November.", "58 h are on days a newer timesheet of yours also covers.",
                "58 h fall outside November.")) {
            assertThat(WaviAnswerVerifier.verify(stated, evidence)).as(stated).isNotEmpty()
                    .allMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.ASSOCIATION);
        }
        // What has only one reading needs no review.
        for (String plain : List.of("Your total is 73 h: 56 h approved and 17 h submitted.", "35 h were rejected.")) {
            assertThat(WaviAnswerVerifier.verify(plain, evidence)).as(plain).isEmpty();
        }
    }

    @Test
    void rejectedHoursWithNothingToMistakeThemForAndAComparisonOfTwoKindsAreNotHeldBack() {
        var evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult("- [P1]: 40 hours approved\n- [P2]: 8 hours rejected");
        assertThat(WaviAnswerVerifier.verify("[P2]: 8 hours.", evidence)).isEmpty();
        var totals = new WaviAnswerVerifier.Evidence();
        totals.addResult("- Reviews: 3 submitted timesheets to review; 2 pending profile change requests.\n"
                + "- Document requests needing action: 4 (1 whose current step is yours).");
        assertThat(WaviAnswerVerifier.verify("You have 3 timesheets and 2 profile changes, 1 more timesheet than profile changes.",
                totals)).isEmpty();
        // The same figure with nothing in the sentence that gives it is still another kind's.
        assertThat(WaviAnswerVerifier.verify("You have 1 profile change to review.", totals)).isNotEmpty();
    }

    @Test
    void aLabelsOwnCountMustMatchThePeopleItLists() {
        assertThat(problems("**Employment verification letter (3):** [P1], [P2]")).isNotEmpty();
        assertThat(definite("**Employment verification letter (2):** [P1], [P2]")).isEmpty();
    }

    @Test
    void aResubmittedTimesheetIsSaidToCountBeforeItsApproval() {
        assertThat(WaviRecordTools.HOURS_OVERVIEW_RULE).contains("as soon as it is resubmitted, before it is approved");
    }

    // --- The fallback -------------------------------------------------------------------------------------------------

    @Test
    void theFallbackListsRecordsWithoutTheFieldsMeantForTheModel() {
        String brief = WaviAgentLoop.brief("""
                Document requests you can see that match: 1; by status: PENDING 1.
                - about you | requested by Hari Rao | type OTHER | title Direct deposit authorization | documents Direct deposit authorization | category ONBOARDING | priority NORMAL | direction TO_EMPLOYEE | PENDING | due 2026-12-16 | action type preparation (provide or prepare the document) | waiting on: you""", 2_000);
        assertThat(brief).contains("about you | requested by Hari Rao | Direct deposit authorization | pending | due 2026-12-16 | waiting on: you")
                .doesNotContain("TO_EMPLOYEE", "category", "action type", "documents ", "PENDING", "OTHER");
    }

    // --- Testing-only diagnostics -------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providing(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static ObjectProvider<MongoDatabaseFactory> database(String name) {
        var factory = mock(MongoDatabaseFactory.class);
        var connected = mock(MongoDatabase.class);
        when(connected.getName()).thenReturn(name);
        when(factory.getMongoDatabase()).thenReturn(connected);
        return providing(factory);
    }

    @Test
    void diagnosticsAreOffUnlessConfiguredAndOnlyEverOnForTheTestingDatabase(@TempDir Path folder) {
        String directory = folder.toString();
        for (String name : List.of("waypoint", "waypoint_dev", "waypoint_rag_test_copy", "WAYPOINT_RAG_TEST", "")) {
            var loop = mock(WaviAgentLoop.class);
            assertThat(new WaviTestingDiagnostics(providing(loop), database(name), directory).enabled()).as(name).isFalse();
            verify(loop, never()).observeRejections(any());
        }
        for (String unset : new String[]{null, "", "  "}) {
            assertThat(new WaviTestingDiagnostics(providing(mock(WaviAgentLoop.class)), database("waypoint_rag_test"), unset).enabled()).isFalse();
        }
        assertThat(new WaviTestingDiagnostics(providing(mock(WaviAgentLoop.class)), providing(null), directory).enabled()).isFalse();
        var unreadable = mock(MongoDatabaseFactory.class);
        when(unreadable.getMongoDatabase()).thenThrow(new IllegalStateException("unreachable"));
        assertThat(new WaviTestingDiagnostics(providing(mock(WaviAgentLoop.class)), providing(unreadable), directory).enabled()).isFalse();

        var loop = mock(WaviAgentLoop.class);
        assertThat(new WaviTestingDiagnostics(providing(loop), database("waypoint_rag_test"), directory).enabled()).isTrue();
        verify(loop).observeRejections(any());
        // A blocked recorder writes nothing even if it is called.
        new WaviTestingDiagnostics((Path) null, Clock.systemUTC()).record(rejection("draft", WaviAnswerVerifier.Kind.NUMBER, "47", null));
        assertThat(folder).isEmptyDirectory();
    }

    private static WaviAgentLoop.Rejection rejection(String text, WaviAnswerVerifier.Kind kind, String token, String reason) {
        return new WaviAgentLoop.Rejection(1, text, List.of(new WaviAnswerVerifier.Problem(kind, token, reason)));
    }

    @Test
    void anEntryExplainsTheRejectionAndWithholdsAnythingPrivate(@TempDir Path folder) throws IOException {
        Instant now = Instant.parse("2026-12-18T12:00:00Z");
        var diagnostics = new WaviTestingDiagnostics(folder, Clock.fixed(now, ZoneOffset.UTC));
        Path old = Files.writeString(folder.resolve("wavy-rejections-2026-12-01.jsonl"), "{}\n");
        Files.setLastModifiedTime(old, FileTime.from(now.minus(Duration.ofDays(10))));
        Path unrelated = Files.writeString(folder.resolve("notes.txt"), "keep");
        Files.setLastModifiedTime(unrelated, FileTime.from(now.minus(Duration.ofDays(10))));

        diagnostics.record(rejection("[P2] has 47 requests.", WaviAnswerVerifier.Kind.NUMBER, "47", "[P2] has 47 requests."));
        diagnostics.record(rejection("Write to asha.rao@example.com.", WaviAnswerVerifier.Kind.NUMBER, "12", "asha.rao@example.com"));
        diagnostics.record(rejection("Zebulon Quartz has 4.", WaviAnswerVerifier.Kind.NAME, "Zebulon Quartz", "Zebulon Quartz has 4."));

        String written = Files.readString(folder.resolve("wavy-rejections-2026-12-18.jsonl"));
        assertThat(written.lines()).hasSize(3);
        assertThat(written).contains("[P2] has 47 requests.", "\"NUMBER\"", "\"NAME\"", "(withheld)")
                .doesNotContain("asha.rao", "@", "Zebulon", "Quartz");
        assertThat(old).doesNotExist();
        assertThat(unrelated).exists();
    }

    // --- Helpers ------------------------------------------------------------------------------------------------------

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);

    private static ClaudeChatClient.ToolTurn text(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static String ask(WaviEvaluationWorld.Person person, ClaudeChatClient.ToolConversation model,
                              List<WaviAgentLoop.Rejection> rejected, String question) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        var loop = WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        loop.observeRejections(rejected::add);
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(loop);
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }
}
