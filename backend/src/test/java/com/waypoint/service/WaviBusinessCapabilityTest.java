package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.waypoint.service.WaviRecordToolsTest.Model;
import static com.waypoint.service.WaviRecordToolsTest.call;
import static com.waypoint.service.WaviRecordToolsTest.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * OFFLINE, no paid calls. Business capabilities that hold for any question, through the real record tools, agent loop
 * and service with a scripted model:
 * <ol>
 *   <li>a long list states its counts for EVERY matching record - who items wait on, and each person's records by
 *       status - on every page, so aggregates and comparisons never depend on counting the rows of one page;</li>
 *   <li>a figure read from those breakdowns is accepted by the evidence check even when the list is paged;</li>
 *   <li>a corrected answer is written as the user's only, final answer;</li>
 *   <li>workflow guidance covers every Waypoint page a role has, from that page's own controls;</li>
 *   <li>a user who reaches their own hourly limit is told which limit it is and when they can ask again.</li>
 * </ol>
 */
class WaviBusinessCapabilityTest {

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);
    private static final Pattern PER_PERSON_LINE = Pattern.compile("\\[(P\\d+)]: (\\d+) in total((?: \\| [A-Z_]+ \\d+)+)");

    private static WaviEvaluationWorld world(WaviEvaluationWorld.Person person, Model model) {
        var world = new WaviEvaluationWorld(person, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(model, APPROVED, WaviAgentLoop.Settings.defaults(true),
                Clock.systemUTC()));
        return world;
    }

    private static String ask(WaviEvaluationWorld world, String question) {
        return world.service.chat(world.actor, question, List.of(), StampedHistory.SESSION).message();
    }

    private static DocumentRequestResponse document(int index, WaviEvaluationWorld.Person by, WaviEvaluationWorld.Person to,
                                                    String direction, RequestedDocumentType type,
                                                    DocumentRequestStatus status, boolean overdue) {
        return new DocumentRequestResponse("dr-" + index, by.userId(), null, null, null, null, null, null, by.name(),
                by.role(), to.userId(), null, to.name(), to.role(), type, "Request " + index, List.of(), null, null, null,
                direction, List.of(), List.of(), null, status, null, null, null, null, null, null,
                LocalDateTime.of(2026, 11, 1, 9, 0).plusHours(index), null, null, null, overdue);
    }

    /**
     * 90 requests: Asha asked HR for 60 (40 pending, 20 approved); HR asked Ravi to provide 30 (all pending, 10 overdue).
     */
    private static List<DocumentRequestResponse> organizationRequests() {
        List<DocumentRequestResponse> requests = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            requests.add(document(i, WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR, "TO_MANAGER",
                    RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                    i < 40 ? DocumentRequestStatus.PENDING : DocumentRequestStatus.APPROVED, false));
        }
        for (int i = 60; i < 90; i++) {
            requests.add(document(i, WaviEvaluationWorld.HR, WaviEvaluationWorld.COLLEAGUE, "TO_EMPLOYEE",
                    RequestedDocumentType.OTHER, DocumentRequestStatus.PENDING, i < 70));
        }
        return requests;
    }

    /** handle -> "total | STATUS n ..." from a result's per-person breakdown. */
    private static Map<String, String> perPerson(String result) {
        Map<String, String> people = new java.util.LinkedHashMap<>();
        for (Matcher line = PER_PERSON_LINE.matcher(result); line.find(); ) {
            people.put(line.group(1), line.group(2) + line.group(3));
        }
        return people;
    }

    // --- 1. Complete business retrieval: breakdowns over every matching record, on every page ------------------------

    @Test
    void aLongDocumentListStatesItsBreakdownsForEveryMatchingRecordOnEveryPage() {
        Model model = new Model(call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of()),
                call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of("page", 2)), say("Basis: none\nDone."));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.documents.list(WaviEvaluationWorld.HR.userId())).thenReturn(organizationRequests());

        ask(world, "give me an overview of all document requests");

        String first = model.toolResults.get(0);
        String second = model.toolResults.get(1);
        assertThat(first).contains("status PARTIAL", "Document requests you can see that match: 90",
                "EMPLOYMENT_VERIFICATION 60", "OTHER 30", "overdue 10",
                "Who they are waiting on (all matching records): you 60 | someone else 30 |",
                "Requests per person who asked for a document or was asked to provide one, by status");
        // Each person's records by status, for ALL 90 records - on page 1 and again on page 2.
        assertThat(perPerson(first).values()).containsExactlyInAnyOrder("60 | APPROVED 20 | PENDING 40", "30 | PENDING 30");
        assertThat(perPerson(second)).isEqualTo(perPerson(first));
        // Names never reach the model: people appear only as handles.
        assertThat(first + second).doesNotContain(WaviEvaluationWorld.EMPLOYEE.name(), WaviEvaluationWorld.COLLEAGUE.name());
    }

    @Test
    void theBreakdownKeepsEachFigureOnItsOwnPersonAndStatusAndNeverMergesPeopleItCannotTellApart() {
        record Item(String id, String name, String status, WaviRecordTools.Waiter waiter) {}
        List<Item> items = List.of(new Item("u1", "Ann", "PENDING", WaviRecordTools.Waiter.ME),
                new Item("u1", "Ann", "APPROVED", WaviRecordTools.Waiter.NONE),
                new Item("u2", "Bo", "PENDING", WaviRecordTools.Waiter.OTHER));
        String text = WaviRecordTools.breakdown(items, Item::waiter, Item::id, Item::name, Item::status, "Per person");
        assertThat(text).contains("you 1 | someone else 1 | nobody (closed or no next step) 1",
                "Ann: 2 in total | PENDING 1 | APPROVED 1", "Bo: 1 in total | PENDING 1");

        // Two different people written the same way: no per-person lines rather than one merged, misleading line.
        List<Item> twins = List.of(new Item("u1", "Ann", "PENDING", WaviRecordTools.Waiter.ME),
                new Item("u2", "Ann", "PENDING", WaviRecordTools.Waiter.ME));
        assertThat(WaviRecordTools.breakdown(twins, Item::waiter, Item::id, Item::name, Item::status, "Per person"))
                .doesNotContain("Per person", "in total");

        // An organization larger than the breakdown lists the busiest people and says how many more there are.
        List<Item> many = new ArrayList<>();
        for (int i = 0; i < WaviRecordTools.MAX_BREAKDOWN_PEOPLE + 5; i++) {
            many.add(new Item("u" + i, "Person " + i, "PENDING", WaviRecordTools.Waiter.OTHER));
        }
        assertThat(WaviRecordTools.breakdown(many, null, Item::id, Item::name, Item::status, "Per person"))
                .contains("5 more people are not listed here").doesNotContain("Who they are waiting on");
    }

    // --- 3. Answer integrity: a figure from the breakdown is accepted without reading every page ----------------------

    @Test
    void aCountAndAComparisonReadFromThePagedListsBreakdownAreAcceptedFromTheFirstPage() {
        Function<Model, String> answer = model -> {
            Map<String, String> people = perPerson(model.toolResults.getLast());
            String most = people.entrySet().stream().filter(entry -> entry.getValue().startsWith("60")).findFirst()
                    .orElseThrow().getKey();
            return "Basis: R1\nThere are 70 pending document requests. [" + most + "] has the most, 60 in total.";
        };
        Model model = new Model(call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of()), say(answer));
        var world = world(WaviEvaluationWorld.HR, model);
        when(world.documents.list(WaviEvaluationWorld.HR.userId())).thenReturn(organizationRequests());

        String reply = ask(world, "how many document requests are pending, and who has the most?");

        assertThat(model.toolResults).as("one read: page 1 is enough").hasSize(1);
        assertThat(model.toolResults.getFirst()).contains("status PARTIAL");
        assertThat(reply).isEqualTo("There are 70 pending document requests. " + WaviEvaluationWorld.EMPLOYEE.name()
                + " has the most, 60 in total.");
    }

    // --- 2. Professional responses: a corrected answer is the user's only answer -------------------------------------

    @Test
    void everyCorrectionAsksForTheCompleteFinalAnswerWithoutMentioningTheCorrection() {
        for (var problems : List.of(
                List.of(new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.NUMBER, "12")),
                List.of(new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.BASIS, "unsupported-evidence")),
                List.of(new WaviAnswerVerifier.Problem(WaviAnswerVerifier.Kind.BASIS, WaviAgentLoop.OUT_OF_SCOPE)))) {
            assertThat(WaviAgentLoop.correctionPrompt(problems)).endsWith(WaviAgentLoop.FINAL_ANSWER_ONLY);
        }
        assertThat(WaviAgentLoop.FINAL_ANSWER_ONLY).contains("only answer the user will see", "never mention a check, a correction");
        Model model = new Model(say("Basis: none\nHello!"));
        ask(world(WaviEvaluationWorld.EMPLOYEE, model), "hello");
        assertThat(model.everythingSent.toString()).contains("Everything in one answer must agree",
                "never mention checks, corrections, earlier drafts");
        assertThat(WaviAgentLoop.EVIDENCE_REVIEW_PROMPT).contains("statements contradict each other");
    }

    // --- 4. Workflow intelligence: every page a role has, from the page's own controls ------------------------------

    @Test
    void reportsAuditLogAndPasswordGuidanceFollowEachRolesOwnPages() {
        Map<WaviEvaluationWorld.Person, Map<String, String>> expected = Map.of(
                WaviEvaluationWorld.ADMIN, Map.of("REPORTS", "Organization, Reporting Manager or Individual Employee",
                        "AUDIT_LOG", "Clear filters resets them", "CHANGE_PASSWORD", "at least 8 characters"),
                WaviEvaluationWorld.HR, Map.of("REPORTS", "My HR Scope, My Reporting Assignments or Individual Employee",
                        "AUDIT_LOG", "Company Admin accounts only", "CHANGE_PASSWORD", "Current Password"),
                WaviEvaluationWorld.EMPLOYEE, Map.of("REPORTS", "not to Employee accounts",
                        "AUDIT_LOG", "Company Admin accounts only", "CHANGE_PASSWORD", "Confirm New Password"));
        expected.forEach((person, topics) -> topics.forEach((topic, says) -> {
            Model model = new Model(call(WaviTools.WORKFLOW_HELP, Map.of("topic", topic)), say("Basis: R1\nSee above."));
            ask(world(person, model), "how does this work?");
            assertThat(model.lastResult()).as(person.role() + " " + topic).contains(says);
        }));
    }

    // --- 8. Operational reliability: the user's own limit is told as it is -------------------------------------------

    @Test
    void theHourlyLimitReplyNamesTheLimitAndWhenTheUserCanAskAgain() {
        assertThat(MyHrChatService.hourlyLimitReply(30, Duration.ofSeconds(20)))
                .isEqualTo("You've reached your limit of 30 Wavy questions per hour. You can ask again in about 1 minute.");
        assertThat(MyHrChatService.hourlyLimitReply(30, Duration.ofMinutes(17).plusSeconds(5)))
                .endsWith("in about 18 minutes.");
        // A limit reply is a turn that was never answered: replayed as such, never as an earlier answer.
        assertThat(WaviAgentLoop.unanswered(MyHrChatService.hourlyLimitReply(30, Duration.ofMinutes(3)),
                reply -> reply.startsWith("You've reached your limit of "))).isTrue();
        assertThat(UserRole.values()).isNotEmpty();
    }
}
