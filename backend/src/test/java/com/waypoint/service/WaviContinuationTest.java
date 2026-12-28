package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import com.waypoint.dto.myhr.MyHrChatResponse;
import com.waypoint.enums.UserRole;
import com.waypoint.security.TestActors;
import com.waypoint.security.VerifiedMyHrActor;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Deterministic follow-up continuation ({@link WaviContinuation}) with routing OFF (the default configuration), the
 * synthetic records of {@link WaviEvaluationWorld}, and no model call. Behaviour classes:
 * <ul>
 *   <li>a back-reference ("it", "that one") keeps the previous request and changes only what is asked about it;</li>
 *   <li>an elliptical subject switch ("and X?") keeps the previous question and changes only its subject;</li>
 *   <li>a "why" follow-up gets the recorded status plus an honest limitation, never a model's guess;</li>
 *   <li>a continuation must be answered by the same tool, so it never drifts to another capability;</li>
 *   <li>only state bound to this user, organization, role, login and the latest stamp-verified turn is used.</li>
 * </ul>
 */
class WaviContinuationTest {

    // --- Candidate questions (pure) ------------------------------------------------------------------------------

    private static WaviDialogueStore.State state(String tool, Map<String, Object> arguments) {
        return new WaviDialogueStore.State("t1", tool, arguments, null);
    }

    @Test
    void aQuestionAboutThePreviousAnswersPeriodIsRecognisedGrammatically() {
        for (String asked : List.of("which date did that cover?", "what period was it for", "what dates are those",
                "which week was that", "what day is that for?", "which days did they include")) {
            assertThat(WaviContinuation.asksPreviousScope(asked)).as(asked).isTrue();
        }
        // A new question (no back-reference), a time of its own, or a date: never read from the previous answer.
        for (String other : List.of("which day did I work the most", "what date is it today", "which week was that last month",
                "what about last week", "which date did that cover in 2026", "what is the dress code", "when was it submitted")) {
            assertThat(WaviContinuation.asksPreviousScope(other)).as(other).isFalse();
        }
    }

    @Test
    void aBackReferenceIsReplacedByThePreviousRequestsSubject() {
        WaviDialogueStore.State previous = state(WaviTools.GET_MY_REQUESTS, Map.of("kind", "DOCUMENT_REQUEST"));

        assertThat(WaviContinuation.candidates("when was it submitted", previous))
                .startsWith("when was my document request submitted");
        assertThat(WaviContinuation.candidates("and has that one been approved", previous))
                .startsWith("has my document request been approved");
        assertThat(WaviContinuation.candidates("was it approved", state(WaviTools.GET_MY_REQUESTS,
                Map.of("kind", "PROFILE_CHANGE")))).startsWith("was my profile change request approved");
    }

    @Test
    void anEllipticalSubjectSwitchKeepsThePreviousQuestionFrame() {
        assertThat(WaviContinuation.candidates("and profile changes",
                state(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS"))))
                .containsExactly("how many profile changes are waiting for my approval");
        assertThat(WaviContinuation.candidates("what about my employee id too",
                state(WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "REPORTING_MANAGER"))))
                .containsExactly("what is my employee id");
    }

    @Test
    void longMessagesUnknownToolsAndMessagesWithoutAMarkerOrReferenceAreNotRewritten() {
        WaviDialogueStore.State queue = state(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS"));
        assertThat(WaviContinuation.candidates("and could you also tell me how many profile changes are waiting today",
                queue)).isEmpty();
        assertThat(WaviContinuation.candidates("profile changes", queue)).as("no marker").isEmpty();
        assertThat(WaviContinuation.candidates("and profile changes", state(WaviTools.WORKFLOW_HELP,
                Map.of("topic", "PROFILE_CHANGE")))).as("no frame for this tool").isEmpty();
        assertThat(WaviContinuation.candidates("and profile changes", null)).isEmpty();
        assertThat(WaviContinuation.candidates("and what about it", queue)).as("a reference is not a subject").isEmpty();
    }

    // --- Conversations through the chat service ------------------------------------------------------------------

    private record Answer(MyHrChatResponse response, MyHrChatService.RouteStage stage) {
        String text() {
            return response.message();
        }
    }

    /** One conversation with stamped history, like the chat page. */
    private static final class Conversation {
        final WaviEvaluationWorld world;
        final List<MyHrChatHistoryMessage> history = new ArrayList<>();
        VerifiedMyHrActor actor;
        MyHrChatHistoryProvenance.Session session = StampedHistory.SESSION;

        Conversation(WaviEvaluationWorld.Person person) {
            this(person, false);
        }

        /** toolLayer: also build the router's tool layer, so a router decision can be executed directly. */
        Conversation(WaviEvaluationWorld.Person person, boolean toolLayer) {
            this(person, options(toolLayer));
        }

        Conversation(WaviEvaluationWorld.Person person, WaviEvaluationWorld.Options options) {
            world = new WaviEvaluationWorld(person, options);
            actor = world.actor;
        }

        private static WaviEvaluationWorld.Options options(boolean toolLayer) {
            WaviEvaluationWorld.Options options = new WaviEvaluationWorld.Options();
            options.toolLayer = toolLayer;
            return options;
        }

        Answer ask(String message) {
            AtomicReference<MyHrChatService.RouteStage> stage = new AtomicReference<>();
            world.service.observeRouteStages(stage::set);
            MyHrChatResponse response = world.service.chat(actor, message, List.copyOf(history), session);
            if (response.historyProvenance() != null) {
                history.add(new MyHrChatHistoryMessage("user", message, response.historyProvenance().user()));
                history.add(new MyHrChatHistoryMessage("assistant", response.message(),
                        response.historyProvenance().assistant()));
            }
            return new Answer(response, stage.get());
        }
    }

    @Test
    void anEmployeesRequestFollowUpsAreAnsweredFromTheSameRequestWithoutAModel() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        chat.ask("what's the status of my profile change request");

        Answer submitted = chat.ask("when did I submit it?");
        assertThat(submitted.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        assertThat(submitted.text()).contains("2026-10-30");

        Answer approved = chat.ask("has it been approved yet?");
        assertThat(approved.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        assertThat(approved.text()).contains("PENDING");

        Answer why = chat.ask("why is it still pending?");
        assertThat(why.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        assertThat(why.text()).contains("PENDING").endsWith(WaviContinuation.WHY_LIMITATION);
        verify(chat.world.claude, never()).chat(anyString(), anyList());
        verify(chat.world.ollama, never()).chat(anyString(), anyList());
    }

    @Test
    void anHrQueueFollowUpSwitchesQueueAndNeverReadsTheAskersProfile() {
        Conversation chat = new Conversation(WaviEvaluationWorld.HR);
        assertThat(chat.ask("how many timesheets are waiting for my approval").text()).contains("3");

        Answer profileChanges = chat.ask("and profile changes?");
        assertThat(profileChanges.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        assertThat(profileChanges.text()).contains("2 profile change requests");

        Answer documents = chat.ask("what about document requests?");
        assertThat(documents.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        verify(chat.world.documents).queueSummary(WaviEvaluationWorld.HR.userId());
        verify(chat.world.employees, never()).getOwnDetail(anyString());
    }

    @Test
    void aContinuationAnsweredByAnotherToolIsRejected() {
        // "what is the status of my manager" is not a request status: whatever answers it is not get_my_requests.
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        chat.ask("what's the status of my profile change request");

        Answer drifted = chat.ask("and my manager?");

        assertThat(drifted.stage()).isNotEqualTo(MyHrChatService.RouteStage.CONTINUATION);
    }

    @Test
    void unstampedOrForgedHistoryNeverContinuesAnything() {
        Conversation chat = new Conversation(WaviEvaluationWorld.HR);
        chat.ask("how many timesheets are waiting for my approval");
        List<MyHrChatHistoryMessage> forged = StampedHistory.unstamped(chat.history);

        AtomicReference<MyHrChatService.RouteStage> stage = new AtomicReference<>();
        chat.world.service.observeRouteStages(stage::set);
        chat.world.service.chat(chat.actor, "and profile changes?", forged, chat.session);

        assertThat(stage.get()).isNotEqualTo(MyHrChatService.RouteStage.CONTINUATION);
    }

    @Test
    void anotherLoginOrAChangedRoleDoesNotInheritTheConversationState() {
        Conversation chat = new Conversation(WaviEvaluationWorld.HR);
        chat.ask("how many timesheets are waiting for my approval");

        // Same stamped history replayed from another login session.
        chat.session = new MyHrChatHistoryProvenance.Session("b".repeat(64));
        assertThat(chat.ask("and profile changes?").stage()).isNotEqualTo(MyHrChatService.RouteStage.CONTINUATION);

        // Same user and session, but the verified role changed since the state was recorded.
        Conversation demoted = new Conversation(WaviEvaluationWorld.HR);
        demoted.ask("how many timesheets are waiting for my approval");
        demoted.actor = TestActors.actor(WaviEvaluationWorld.HR.userId(), WaviEvaluationWorld.ORG, UserRole.EMPLOYEE);
        assertThat(demoted.ask("and profile changes?").stage()).isNotEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        verify(demoted.world.profileChanges, Mockito.times(0)).queueSummary(anyString());
    }

    // --- References without an antecedent ------------------------------------------------------------------------

    @Test
    void backReferencesAreRecognisedGrammaticallyAndAnExpletiveItIsNot() {
        assertThat(List.of("when was it submitted", "is it done yet", "what about that one", "and the other one",
                "has that been done", "what about this", "what's its status"))
                .allMatch(WaviContinuation::refersBack);
        assertThat(List.of("is it possible to work from home", "is it ok if i leave early",
                "is my timesheet for this week approved", "what is my employee id",
                "when was my document request submitted"))
                .noneMatch(WaviContinuation::refersBack);
    }

    @Test
    void aReferenceWithNoVerifiedContextGetsAClarifyingQuestionNotARefusalOrAModelsGuess() {
        for (String message : List.of("when was it submitted?", "why is it still pending?", "what about that one?",
                "and the other one?", "is it done yet")) {
            Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
            Answer answer = chat.ask(message);

            assertThat(answer.text()).as(message).isEqualTo(MyHrChatService.CLARIFY_EMPLOYEE);
            assertThat(answer.text()).as(message).isNotEqualTo(MyHrScopeGuard.OUT_OF_SCOPE_REPLY);
            verify(chat.world.claude, never()).chat(anyString(), anyList());
            verify(chat.world.ollama, never()).chat(anyString(), anyList());
        }
        Conversation hr = new Conversation(WaviEvaluationWorld.HR);
        assertThat(hr.ask("when was it submitted?").text()).isEqualTo(MyHrChatService.CLARIFY_HR);
    }

    @Test
    void ellipsisIsRecognisedGrammaticallyNotByTopic() {
        assertThat(List.of("and profile changes", "what about document requests", "how about the queue",
                "also pending ones", "and timesheets too")).allMatch(WaviContinuation::isElliptical);
        assertThat(List.of("and my manager", "and what is my employee id", "also show my timesheets", "profile changes",
                "and could you also tell me how many profile changes are waiting today"))
                .noneMatch(WaviContinuation::isElliptical);
    }

    @Test
    void aFreshEllipticalMessageGetsEachRolesClarificationAndReadsNoRecord() {
        Map<WaviEvaluationWorld.Person, String> expected = Map.of(
                WaviEvaluationWorld.EMPLOYEE, MyHrChatService.CLARIFY_EMPLOYEE,
                WaviEvaluationWorld.HR, MyHrChatService.CLARIFY_HR,
                WaviEvaluationWorld.ADMIN, MyHrChatService.CLARIFY_ADMIN);
        expected.forEach((person, clarification) -> {
            for (String message : List.of("and profile changes?", "what about document requests?", "and timesheets?")) {
                Conversation chat = new Conversation(person);
                Answer answer = chat.ask(message);
                assertThat(answer.text()).as(person.role() + ": " + message).isEqualTo(clarification);
                assertThat(answer.stage()).isEqualTo(MyHrChatService.RouteStage.CLARIFY_REFERENCE);
                verify(chat.world.employees, never()).getOwnDetail(anyString());
                verify(chat.world.profileChanges, never()).queueSummary(anyString());
                verify(chat.world.timesheets, never()).queueSummary(anyString());
                verify(chat.world.claude, never()).chat(anyString(), anyList());
            }
        });
    }

    @Test
    void afterAManagerAnswerMyNameQuestionsAreAboutTheSignedInUser() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        assertThat(chat.ask("who is my reporting manager?").text()).contains("Priya Nair");

        Answer last = chat.ask("What is my last name?");
        assertThat(last.text()).contains("Rao").doesNotContain("Nair");

        assertThat(chat.ask("who is my reporting manager?").text()).contains("Priya Nair");
        Answer first = chat.ask("What is my first name?");
        assertThat(first.text()).contains("Asha").doesNotContain("Priya");
    }

    @Test
    void anExplicitSelfReferenceGetsTheSameAnswerWithOrWithoutAPreviousSubject() {
        for (String own : List.of("What is my last name?", "What is my first name?", "What is my name?")) {
            String fresh = new Conversation(WaviEvaluationWorld.EMPLOYEE).ask(own).text();
            Conversation afterManager = new Conversation(WaviEvaluationWorld.EMPLOYEE);
            afterManager.ask("who is my reporting manager?");
            assertThat(afterManager.ask(own).text()).as(own).isEqualTo(fresh);
        }
    }

    @Test
    void anExplicitTimesheetPeriodIsNotReplacedByThePreviousAnswersPeriod() {
        for (String explicit : List.of("total hours for October 2026", "how many hours did I work in October 2026?")) {
            String fresh = new Conversation(WaviEvaluationWorld.EMPLOYEE).ask(explicit).text();
            Conversation afterDay = new Conversation(WaviEvaluationWorld.EMPLOYEE);
            afterDay.ask("how many hours did I work on October 12, 2026?");
            assertThat(afterDay.ask(explicit).text()).as(explicit).isEqualTo(fresh);
        }
    }

    // --- Self-identity and Company Admin profile ------------------------------------------------------------------

    @Test
    void anOwnProfileQuestionNeverInheritsThePreviousAnswersContext() {
        Map<WaviEvaluationWorld.Person, String> previous = Map.of(
                WaviEvaluationWorld.ADMIN, "what needs my approval?",
                WaviEvaluationWorld.HR, "what needs my approval?",
                WaviEvaluationWorld.EMPLOYEE, "who is my reporting manager?");
        previous.forEach((person, first) -> {
            for (String own : List.of("Who am I?", "What is my name?", "What is my employee ID?")) {
                String fresh = new Conversation(person).ask(own).text();
                Conversation chat = new Conversation(person);
                chat.ask(first);
                assertThat(chat.ask(own).text()).as(person.role() + " after \"" + first + "\": " + own).isEqualTo(fresh);
            }
        });
    }

    @Test
    void aCompanyAdminWithoutAnEmployeeProfileIsDescribedFromTheirAccountAndOrganization() {
        Conversation chat = new Conversation(WaviEvaluationWorld.ADMIN);
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminProfile(
                "admin.login", "owner@acme.example", "Registered Owner", "owner@acme.example"));

        assertThat(chat.ask("Who am I?").text()).contains("Name: Registered Owner", "Admin / Login ID: admin.login",
                        "Role: Company Admin", "Account status: Active", "Organization: Acme Demo Org")
                .doesNotContain("Employee ID", "Job title", "Department");
        assertThat(chat.ask("What is my name?").text()).isEqualTo("Your name in Waypoint is Registered Owner.");
        assertThat(chat.ask("What is my employee ID?").text())
                .isEqualTo("Company Admin accounts don't have an employee ID. Your Admin / Login ID is admin.login.");
    }

    @Test
    void anotherCompanyAdminOfTheSameOrganizationNeverGetsTheRegisteredAdminsName() {
        Conversation chat = new Conversation(WaviEvaluationWorld.ADMIN);
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminProfile(
                "second.admin", "second@acme.example", "Registered Owner", "owner@acme.example"));

        assertThat(chat.ask("Who am I?").text()).contains("Name: not recorded", "Admin / Login ID: second.admin")
                .doesNotContain("Registered Owner");
        assertThat(chat.ask("What is my name?").text())
                .isEqualTo("No name is recorded for your account; your Admin / Login ID is second.admin.");
    }

    @Test
    void employeeAndHrProfileAnswersAreUnchanged() {
        assertThat(new Conversation(WaviEvaluationWorld.EMPLOYEE).ask("Who am I?").text())
                .startsWith("Your profile: Name: Asha Rao; Employee ID: WPT-1001; Job title: Senior Data Analyst");
        assertThat(new Conversation(WaviEvaluationWorld.HR).ask("Who am I?").text())
                .startsWith("Your profile: Name: Hari Kumar; Employee ID: WPT-2001; Job title: HR Business Partner");
        assertThat(new Conversation(WaviEvaluationWorld.EMPLOYEE).ask("What is my employee ID?").text())
                .isEqualTo("Your employee ID is WPT-1001.");
    }

    @Test
    void eachRoleSeesOnlyTheirOwnContactAndEmploymentDetails() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            Conversation chat = new Conversation(person);
            Mockito.when(chat.world.employees.getOwnDetail(person.userId())).thenReturn(selfProfile(person,
                    "+1 555 0100", "me.personal@mail.example", "1 Main St", "Austin", "TX", "73301",
                    java.time.LocalDate.of(2024, 3, 1), com.waypoint.enums.EmploymentType.values()[0]));
            String role = person.role().name();
            assertThat(chat.ask("What is my phone number?").text()).as(role).isEqualTo("Your phone number in Waypoint is +1 555 0100.");
            assertThat(chat.ask("What is my email?").text()).as(role).isEqualTo(
                    "Your personal email is me.personal@mail.example. Your sign-in (account) email is " + person.userId() + "@acme.example.");
            assertThat(chat.ask("What is my address?").text()).as(role).isEqualTo("Your address in Waypoint is 1 Main St, Austin, TX 73301.");
            assertThat(chat.ask("What is my start date?").text()).as(role).isEqualTo("Your start date in Waypoint is 2024-03-01.");
            assertThat(chat.ask("What is my employment type?").text()).as(role).startsWith("Your employment type in Waypoint is ");
            // Pay: hourly rates are recorded (Company Admin only); payslips and payments are not.
            assertThat(chat.ask("What is my salary?").text()).as(role).contains("records an hourly rate on employee profiles")
                    .contains("doesn't record payslips or payroll payments").doesNotContain("doesn't record salaries");
        }
    }

    @Test
    void missingSelfProfileValuesAreSaidToBeMissingNotInvented() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(selfProfile(
                WaviEvaluationWorld.EMPLOYEE, null, null, null, null, null, null, null, null));
        assertThat(chat.ask("What is my phone number?").text()).startsWith("No phone number is recorded for your account.");
        assertThat(chat.ask("What is my address?").text()).isEqualTo("No home address is recorded for your account.");
        assertThat(chat.ask("What is my start date?").text()).isEqualTo("No start date is recorded for your account.");
        assertThat(chat.ask("What is my email?").text()).isEqualTo("Your sign-in (account) email is "
                + WaviEvaluationWorld.EMPLOYEE.userId() + "@acme.example.");
    }

    @Test
    void aCompanyAdminWithoutAnEmployeeProfileGetsOnlyTheirOwnAccountAndAdminRecordValues() {
        Conversation owner = new Conversation(WaviEvaluationWorld.ADMIN);
        Mockito.when(owner.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminContact(
                "owner@acme.example", "owner@acme.example", "+1 555 0199"));
        assertThat(owner.ask("What is my phone number?").text())
                .isEqualTo("Your phone number on your organization's admin record is +1 555 0199.");
        assertThat(owner.ask("What is my email?").text()).isEqualTo("Your sign-in (account) email is owner@acme.example.");

        // Another administrator of the same organization never gets the registered admin's phone number.
        Conversation second = new Conversation(WaviEvaluationWorld.ADMIN);
        Mockito.when(second.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminContact(
                "second@acme.example", "owner@acme.example", "+1 555 0199"));
        assertThat(second.ask("What is my phone number?").text()).startsWith("No phone number is recorded for your account")
                .doesNotContain("0199");
    }

    @Test
    void anotherPersonsContactDetailsAreNeverAnsweredWithTheUsersOwnOrAnyoneElses() {
        Conversation admin = new Conversation(WaviEvaluationWorld.ADMIN, true);
        Mockito.when(admin.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminContact(
                "owner@acme.example", "owner@acme.example", "+1 555 0199"));
        // The router path names no person, so the message is re-checked.
        for (String other : List.of("What is Ravi Teja's phone number?", "what is my manager's phone number?",
                "show my team's phone numbers")) {
            assertThat(tool(admin, WaviTools.UNSUPPORTED_FIELD, Map.of("field", "PHONE_NUMBER"), other)).as(other)
                    .isEqualTo(MyHrChatService.OWN_DETAILS_ONLY);
        }
        // The deterministic path never takes a named person's phone question as the user's own.
        assertThat(admin.ask("What is Ravi Teja's phone number?").text()).doesNotContain("0199");
        // The directory and person lookups never carry contact details.
        Mockito.when(admin.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(new com.waypoint.dto.myhr
                .EmployeeSummaryResponse("emp-x", "WPT-1", "Xia Example", "EMPLOYEE", "xia.work@acme.example",
                "xia.personal@mail.example", "Analyst", null, null, "Hari Kumar", null)));
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of(), "list all employees")).doesNotContain("xia.personal@mail.example");
    }

    @Test
    void aProfileThatIsNotTheSignedInUsersIsNeverShown() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        // A lookup that returned someone else (for example another organization's record) is refused.
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(selfProfile(
                WaviEvaluationWorld.HR, "+1 555 0177", null, null, null, null, null, null, null));
        assertThat(chat.ask("What is my phone number?").text()).doesNotContain("0177");
    }

    @Test
    void ownSensitiveValuesAreLocalOnlyNeverLoggedAndNeverSentToAProvider() {
        for (String field : List.of("PHONE_NUMBER", "PERSONAL_EMAIL", "HOME_ADDRESS", "START_DATE", "EMPLOYMENT_TYPE")) {
            assertThat(WaviExternalDisclosure.classify(WaviTools.UNSUPPORTED_FIELD, Map.of("field", field), UserRole.EMPLOYEE))
                    .as(field).isEqualTo(WaviExternalDisclosure.Level.LOCAL_ONLY);
        }
        assertThat(WaviExternalDisclosure.classify(WaviTools.UNSUPPORTED_FIELD, Map.of("field", "PAY"), UserRole.EMPLOYEE))
                .isEqualTo(WaviExternalDisclosure.Level.PUBLIC);
        assertThat(WaviExternalDisclosure.classify(WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ACCOUNT_EMAIL"), UserRole.EMPLOYEE))
                .isEqualTo(WaviExternalDisclosure.Level.LOCAL_ONLY);

        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MyHrChatService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs = new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
            Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(selfProfile(
                    WaviEvaluationWorld.EMPLOYEE, "+1 555 0100", "me.personal@mail.example", "1 Main St", "Austin", "TX",
                    "73301", null, null));
            chat.ask("What is my phone number?");
            chat.ask("What is my email?");
            chat.ask("What is my address?");
            chat.ask("Can you write me a short poem about Mondays?");
            String everythingSentToProviders = Mockito.mockingDetails(chat.world.claude).getInvocations().toString()
                    + Mockito.mockingDetails(chat.world.ollama).getInvocations().toString();
            assertThat(everythingSentToProviders).doesNotContain("555 0100", "me.personal@mail.example", "1 Main St");
            assertThat(logs.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .noneMatch(line -> line.contains("555 0100") || line.contains("me.personal@mail.example")
                            || line.contains("1 Main St"));
        } finally {
            logger.detachAppender(logs);
        }
    }

    /** A signed-in Employee/HR user's own profile with the given contact and employment values (synthetic). */
    private static com.waypoint.dto.myhr.MyHrOwnProfileResponse selfProfile(WaviEvaluationWorld.Person person, String phone,
                                                                            String personalEmail, String street, String city,
                                                                            String state, String zip, java.time.LocalDate start,
                                                                            com.waypoint.enums.EmploymentType type) {
        return new com.waypoint.dto.myhr.MyHrOwnProfileResponse(person.userId(), person.userId(), person.employeeId(),
                person.role(), com.waypoint.enums.AccountStatus.ACTIVE, null, null, person.name(),
                person.userId() + "@acme.example", personalEmail, phone, person.jobTitle(), type, start, street, city, state,
                zip, WaviEvaluationWorld.ORG, "Acme Demo Org", "ACME", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
    }

    /** A Company Admin with no employee profile: account email, and the organization's recorded admin contact. */
    private static com.waypoint.dto.myhr.MyHrOwnProfileResponse adminContact(String accountEmail, String adminEmail,
                                                                             String adminPhone) {
        return new com.waypoint.dto.myhr.MyHrOwnProfileResponse(WaviEvaluationWorld.ADMIN.userId(), "admin.login", null,
                UserRole.COMPANY_ADMIN, com.waypoint.enums.AccountStatus.ACTIVE, null, null, null, accountEmail, null, null,
                null, null, null, null, null, null, null, WaviEvaluationWorld.ORG, "Acme Demo Org", "ACME", null, null, null,
                null, null, null, "Registered Owner", adminEmail, adminPhone, null, null, null, null, null);
    }

    // --- Direct reports --------------------------------------------------------------------------------------------

    @Test
    void aCompanyAdminGetsOnlyTheirAssignedDirectReportsNeverTheWholeOrganization() {
        Conversation chat = new Conversation(WaviEvaluationWorld.ADMIN);
        Mockito.when(chat.world.employees.listDirectReports(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(
                new com.waypoint.dto.myhr.EmployeeSummaryResponse("emp-direct", "WPT-3001", "Dana Direct", "EMPLOYEE",
                        null, null, "Analyst", null, null, WaviEvaluationWorld.ADMIN.name(), null)));

        assertThat(chat.ask("Who reports to me?").text()).isEqualTo("1 person reports to you: Dana Direct (Analyst).")
                .doesNotContain(WaviEvaluationWorld.EMPLOYEE.name(), WaviEvaluationWorld.HR.name());
        verify(chat.world.employees, never()).list(WaviEvaluationWorld.ADMIN.userId());
    }

    @Test
    void aCompanyAdminWithNoDirectReportsIsToldSoAndHrAndEmployeeAnswersAreUnchanged() {
        assertThat(new Conversation(WaviEvaluationWorld.ADMIN).ask("Who reports to me?").text())
                .isEqualTo("No one currently reports to you in Waypoint.");
        assertThat(new Conversation(WaviEvaluationWorld.HR).ask("Who reports to me?").text())
                .startsWith("2 people report to you: ");
        assertThat(new Conversation(WaviEvaluationWorld.EMPLOYEE).ask("Who reports to me?").text())
                .startsWith("Employee accounts don't have direct reports in Waypoint.");
    }

    // --- Tools the semantic router chooses: executed exactly as a router decision is ------------------------------

    /** Runs a router decision through the real tool layer (role checks, argument validation, executor). */
    private static String tool(Conversation chat, String tool, Map<String, Object> arguments, String message) {
        return chat.world.service.toolLayer().execute(WaviRouterDecision.fastPath(WaviRouterDecision.Intent.RECORD_LOOKUP,
                tool, arguments), chat.actor, java.time.LocalDate.of(2026, 11, 5), message).result().text();
    }

    @Test
    void organizationAndAccountFieldsComeFromTheSignedInUsersOwnProfileWithThePagesVisibility() {
        Conversation admin = new Conversation(WaviEvaluationWorld.ADMIN, true);
        Mockito.when(admin.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(ownProfile(
                UserRole.COMPANY_ADMIN, "owner@acme.example", "hello@acme.example"));
        assertThat(tool(admin, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ORGANIZATION_CODE"), "org code?"))
                .isEqualTo("Your organization code is ACME.");
        assertThat(tool(admin, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ORGANIZATION_EMAIL"), "company email?"))
                .isEqualTo("Your organization's email is hello@acme.example.");
        assertThat(tool(admin, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ACCOUNT_EMAIL"), "account email?"))
                .isEqualTo("Your account email is owner@acme.example.");
        assertThat(tool(admin, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ORGANIZATION_NAME"), "which company?"))
                .isEqualTo("Your organization is Acme Demo Org.");

        Conversation employee = new Conversation(WaviEvaluationWorld.EMPLOYEE, true);
        Mockito.when(employee.world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(ownProfile(
                UserRole.EMPLOYEE, "asha@acme.example", "hello@acme.example"));
        assertThat(tool(employee, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ORGANIZATION_CODE"), "org code?"))
                .isEqualTo("Your organization code is ACME.");
        assertThat(tool(employee, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ORGANIZATION_EMAIL"), "org email?"))
                .doesNotContain("hello@acme.example").contains("isn't shown in your profile");
        // The signed-in user's own sign-in email is theirs to see, for every role.
        assertThat(tool(employee, WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", "ACCOUNT_EMAIL"), "login email?"))
                .isEqualTo("Your account email is asha@acme.example.");
    }

    @Test
    void findPeopleFiltersTheReviewersOwnScopeByWhatTheRouterAndTheMessageName() {
        Conversation admin = directory(WaviEvaluationWorld.ADMIN);

        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOINED", "joined", "2026-10-01/2026-10-31"),
                "Who joined in October 2026?")).startsWith("1 person who joined between 2026-10-01 and 2026-10-31 in your organization:")
                .contains("Neha New (Analyst; joined 2026-10-05)").doesNotContain("Olga Old", "Ivan Incomplete");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOINED", "joined", "2026-01-01/2026-12-31"),
                "list employees who joined this year")).contains("Neha New", "Ivan Incomplete").doesNotContain("Olga Old");
        // "Recently" with no range: the stated last-90-days window, not a question back.
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOINED"), "who joined recently?"))
                .contains("who joined between 2026-08-07 and 2026-11-05", "Neha New").doesNotContain("Olga Old");
        // No range and no recency or order word: which period.
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOINED"), "who joined?"))
                .startsWith("Which period do you mean?");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOB_TITLE"), "Which employees are analysts?"))
                .contains("Neha New").doesNotContain("Olga Old", "Ivan Incomplete");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "JOB_TITLE"), "who is a pilot?"))
                .startsWith("I couldn't match that job title");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "REPORTS_TO"), "Who reports to Priya Nair?"))
                .contains("reporting to Priya Nair", "Olga Old").doesNotContain("Neha New");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "MISSING_DETAILS"), "Which profiles are incomplete?"))
                .contains("Ivan Incomplete", "missing employee ID, job title, reporting manager").doesNotContain("Neha New", "Olga Old");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of("filter", "DEPARTMENT"), "Who is in Engineering?"))
                .contains("doesn't record departments");
        assertThat(tool(admin, WaviTools.FIND_PEOPLE, Map.of(), "list all employees")).startsWith("3 people in your organization:");
    }

    @Test
    void findPeopleIsLimitedToReviewersAndToTheirExistingScope() {
        assertThat(tool(new Conversation(WaviEvaluationWorld.EMPLOYEE, true), WaviTools.FIND_PEOPLE, Map.of(), "list all employees"))
                .isEqualTo("The employee directory is available only to HR and Company Admin accounts.");
        Conversation hr = new Conversation(WaviEvaluationWorld.HR, true);
        assertThat(tool(hr, WaviTools.FIND_PEOPLE, Map.of("filter", "JOINED", "joined", "2026-10-01/2026-10-31"), "who joined?"))
                .endsWith("among your active direct reports.");
        verify(hr.world.employees, never()).list(WaviEvaluationWorld.ADMIN.userId());
    }

    @Test
    void aPersonFollowUpAboutJoiningAnswersTheirStartDate() {
        Conversation admin = directory(WaviEvaluationWorld.ADMIN);
        admin.ask("who is Neha New?");

        assertThat(admin.ask("when did she join?").text()).isEqualTo("Neha New joined on 2026-10-05.");
    }

    @Test
    void payrollReadinessToolGivesTheSummaryCutoffAndNotReadyPeople() {
        Conversation admin = payroll(WaviEvaluationWorld.ADMIN);
        assertThat(tool(admin, WaviTools.GET_PAYROLL_READINESS, Map.of(), "Is payroll ready?")).isEqualTo(
                "Payroll readiness for November 2026: 1 of 3 employees are ready for payroll; 1 are awaiting approval, "
                        + "1 are missing a timesheet. The cutoff is 2026-11-25.");
        assertThat(tool(admin, WaviTools.GET_PAYROLL_READINESS, Map.of("ask", "CUTOFF"), "When is the cutoff?"))
                .isEqualTo("Payroll readiness for November 2026: The cutoff is 2026-11-25 (20 days away).");
        assertThat(tool(admin, WaviTools.GET_PAYROLL_READINESS, Map.of("ask", "NOT_READY"), "Who is not ready?")).isEqualTo(
                "2 people are not ready for payroll for November 2026:\n- Asha Rao: Awaiting approval\n- Ravi Teja: Missing timesheet");
        assertThat(tool(admin, WaviTools.GET_PAYROLL_READINESS, Map.of("month", "2026-10"), "October readiness?"))
                .startsWith("Payroll readiness for November 2026");
        verify(readiness).getReadiness(WaviEvaluationWorld.ADMIN.userId(), java.time.LocalDate.of(2026, 10, 1), null, null,
                "ALL", null, null, "EMPLOYEE_ASC", 0, 1);
    }

    @Test
    void payrollReadinessStaysWithReviewersAndTheOriginalFixedPhrasesStillAnswer() {
        Conversation employee = payroll(WaviEvaluationWorld.EMPLOYEE);
        assertThat(tool(employee, WaviTools.GET_PAYROLL_READINESS, Map.of(), "Is payroll ready?"))
                .isEqualTo("Payroll readiness is available to HR and Company Admin accounts, and to employees a "
                        + "Company Admin has given View payroll readiness access.");
        verify(readiness, never()).getReadiness(anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.anyInt());
        assertThat(payroll(WaviEvaluationWorld.HR).ask("When is the payroll cutoff?").text())
                .isEqualTo("Payroll readiness for November 2026: The cutoff is 2026-11-25 (20 days away).");
    }

    // --- The semantic router sees, chooses and safely executes the new tools -------------------------------------

    @Test
    void theRouterPromptAndSchemaOfferTheNewToolsAndTheirStructuredArguments() {
        for (UserRole role : List.of(UserRole.HR, UserRole.COMPANY_ADMIN)) {
            WaviEvaluationWorld.Person person = role == UserRole.HR ? WaviEvaluationWorld.HR : WaviEvaluationWorld.ADMIN;
            List<WaviTool> catalog = new Conversation(person, true).world.service.toolLayer().registry().all();
            WaviRouterPrompt.Request prompt = WaviRouterPrompt.build(catalog, role, java.time.LocalDate.parse("2026-11-05"),
                    null, "x");
            String schema = prompt.schema().toString();
            assertThat(prompt.system() + schema).as(role.name()).contains(WaviTools.FIND_PEOPLE, WaviTools.GET_PAYROLL_READINESS,
                    "JOINED", "JOB_TITLE", "REPORTS_TO", "MISSING_DETAILS", "NOT_READY", "CUTOFF", "ORGANIZATION_CODE",
                    "ORGANIZATION_EMAIL", "ACCOUNT_EMAIL", "START_DATE");
        }
        // The registry restricts both new tools to HR and Company Admin.
        List<WaviTool> catalog = new Conversation(WaviEvaluationWorld.EMPLOYEE, true).world.service.toolLayer().registry().all();
        for (String name : List.of(WaviTools.FIND_PEOPLE, WaviTools.GET_PAYROLL_READINESS)) {
            assertThat(catalog.stream().filter(tool -> tool.name().equals(name)).findFirst().orElseThrow().allowedRoles())
                    .as(name).containsExactlyInAnyOrder(UserRole.HR, UserRole.COMPANY_ADMIN);
        }
    }

    @Test
    void aRouterChoiceOfTheNewToolsIsAnsweredEndToEndWithinTheUsersRoleAndScope() {
        Conversation admin = routed(WaviEvaluationWorld.ADMIN, "{\"decision\":{\"tool\":\"find_people\",\"arguments\":"
                + "{\"filter\":\"JOINED\",\"joined\":\"2026-01-01/2026-12-31\"}},\"confidence\":\"HIGH\",\"language\":\"english\"}");
        stubDirectory(admin);
        assertThat(admin.ask("anyone new this year?").text()).contains("Neha New", "Ivan Incomplete").doesNotContain("Olga Old");

        Conversation payroll = routed(WaviEvaluationWorld.ADMIN, "{\"decision\":{\"tool\":\"get_payroll_readiness\",\"arguments\":"
                + "{\"ask\":\"NOT_READY\"}},\"confidence\":\"HIGH\",\"language\":\"english\"}");
        stubReadiness(payroll);
        assertThat(payroll.ask("who's holding up payroll?").text()).startsWith("2 people are not ready for payroll");

        // Even if the router picks a reviewer tool for an employee, the employee gets the fixed refusal and no data.
        Conversation employee = routed(WaviEvaluationWorld.EMPLOYEE, "{\"decision\":{\"tool\":\"find_people\",\"arguments\":"
                + "{\"filter\":\"ALL\"}},\"confidence\":\"HIGH\",\"language\":\"english\"}");
        assertThat(employee.ask("show me everyone who works here").text()).doesNotContain("Ravi Teja", "Hari Kumar");
        verify(employee.world.employees, never()).list(anyString());
    }

    @Test
    void theNewToolsAndFieldsNeverReachAnExternalProviderAsSharableHistory() {
        assertThat(WaviExternalDisclosure.classify(WaviTools.FIND_PEOPLE, Map.of(), UserRole.COMPANY_ADMIN))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
        assertThat(WaviExternalDisclosure.classify(WaviTools.GET_PAYROLL_READINESS, Map.of(), UserRole.HR))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
        for (String field : List.of("ORGANIZATION_NAME", "ORGANIZATION_CODE", "ORGANIZATION_EMAIL", "ACCOUNT_EMAIL")) {
            assertThat(WaviExternalDisclosure.classify(WaviTools.GET_MY_PROFILE_FIELD, Map.of("field", field), UserRole.EMPLOYEE))
                    .as(field).isEqualTo(WaviExternalDisclosure.Level.LOCAL_ONLY);
        }
        // A start date is a work fact: sent with the person as a handle, under the organization's Wavy AI approval.
        assertThat(WaviExternalDisclosure.classify(WaviTools.GET_TEAM_MEMBER, Map.of("field", "START_DATE"), UserRole.HR))
                .isEqualTo(WaviExternalDisclosure.Level.NAMED);
    }

    // --- Explicit new questions never inherit the approval-queue context -------------------------------------------

    private static final String PENDING_WORK_DECISION = "{\"decision\":{\"tool\":\"get_my_pending_work\",\"arguments\":{}},"
            + "\"confidence\":\"HIGH\",\"language\":\"english\"}";

    private static void adminWithoutEmployeeProfile(Conversation chat) {
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(adminProfile(
                "dana.admin", "dana@acme.example", "Dana Admin", "dana@acme.example"));
    }

    @Test
    void ownIdentityAndDirectReportsQuestionsAfterPendingApprovalsAnswerThemselvesDeterministicOrRouted() {
        for (boolean routed : List.of(false, true)) {
            for (String question : List.of("Who am I?", "What is my name?", "Who reports to me?")) {
                Conversation fresh = new Conversation(WaviEvaluationWorld.ADMIN);
                adminWithoutEmployeeProfile(fresh);
                String expected = fresh.ask(question).text();

                Conversation chat = routed ? routed(WaviEvaluationWorld.ADMIN, PENDING_WORK_DECISION)
                        : new Conversation(WaviEvaluationWorld.ADMIN);
                adminWithoutEmployeeProfile(chat);
                assertThat(chat.ask(routed ? "What are my pending works?" : "what needs my approval?").text())
                        .startsWith("Waiting for you");
                assertThat(chat.ask(question).text()).as((routed ? "routed: " : "deterministic: ") + question)
                        .isEqualTo(expected).doesNotContain("Waiting for you", "waiting for review");
            }
        }
    }

    @Test
    void whoIsANamedPersonAfterPendingApprovalsIsAboutThatPersonAndTheirOwnNameMeansThemselves() {
        Conversation chat = new Conversation(WaviEvaluationWorld.ADMIN);
        adminWithoutEmployeeProfile(chat);
        chat.ask("what needs my approval?");
        assertThat(chat.ask("Who is Asha Rao?").text()).startsWith("Asha Rao: Employee ID: WPT-1001")
                .doesNotContain("waiting for review");
        assertThat(chat.ask("Who is Dana?").text()).startsWith("That's you. Your profile: Name: Dana Admin; Admin / Login ID: dana.admin");

        Conversation routedChat = routed(WaviEvaluationWorld.ADMIN, PENDING_WORK_DECISION);
        adminWithoutEmployeeProfile(routedChat);
        routedChat.ask("What are my pending works?");
        assertThat(routedChat.ask("Who is Dana Admin?").text()).startsWith("That's you.");
        // A pronoun is still a follow-up to the person just discussed.
        Conversation people = new Conversation(WaviEvaluationWorld.HR);
        people.ask("who is Asha Rao?");
        assertThat(people.ask("what is her job title?").text()).isEqualTo("Asha Rao's job title is Senior Data Analyst.");
    }

    @Test
    void askingTheSameQuestionAgainGivesTheSameKindOfAnswer() {
        Conversation chat = routed(WaviEvaluationWorld.ADMIN, PENDING_WORK_DECISION);
        String first = chat.ask("What are my pending works?").text();
        assertThat(first).startsWith("Waiting for you");
        assertThat(chat.ask("What are my pending works?").text()).isEqualTo(first);
        assertThat(chat.ask("what are my pending works").text()).isEqualTo(first);
    }

    /** A conversation whose semantic router (Claude) returns exactly this decision; no provider is called. */
    private static Conversation routed(WaviEvaluationWorld.Person person, String decisionJson) {
        WaviEvaluationWorld.Options options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.ABSTAIN;
        Conversation chat = new Conversation(person, options);
        Mockito.doReturn(WaviEvaluationWorld.routed(decisionJson)).when(chat.world.claude)
                .routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        return chat;
    }

    private static void stubDirectory(Conversation chat) {
        Mockito.when(chat.world.employees.list(chat.actor.userId())).thenReturn(List.of(
                summary("emp-n", "WPT-5001", "Neha New", "Analyst", java.time.LocalDate.of(2026, 10, 5), "Hari Kumar"),
                summary("emp-o", "WPT-5002", "Olga Old", "QA Engineer", java.time.LocalDate.of(2019, 4, 1), "Priya Nair"),
                summary("emp-i", null, "Ivan Incomplete", null, java.time.LocalDate.of(2026, 2, 2), null)));
    }

    private void stubReadiness(Conversation chat) {
        readiness = Mockito.mock(PayrollReadinessService.class);
        var period = new com.waypoint.dto.myhr.PayrollReadinessPeriodResponse(java.time.LocalDate.of(2026, 11, 1),
                "November 2026", java.time.LocalDate.of(2026, 11, 1), java.time.LocalDate.of(2026, 11, 30),
                java.time.LocalDate.of(2026, 11, 25), 20);
        var summary = new com.waypoint.dto.myhr.PayrollReadinessSummaryResponse(3, 1, 0, 0, 2, 1, 0, 1, 0,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        List<com.waypoint.dto.myhr.PayrollReadinessRowResponse> rows = List.of(
                row("Neha New", com.waypoint.enums.PayrollReadinessState.READY),
                row("Asha Rao", com.waypoint.enums.PayrollReadinessState.AWAITING_APPROVAL),
                row("Ravi Teja", com.waypoint.enums.PayrollReadinessState.MISSING_TIMESHEET));
        Mockito.when(readiness.getReadiness(anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.anyInt()))
                .thenReturn(new com.waypoint.dto.myhr.PayrollReadinessResponse(period, summary, rows, 0, 100, 3, 1, 0));
        chat.world.service.usePayrollReadinessService(readiness);
    }

    private PayrollReadinessService readiness;

    private Conversation payroll(WaviEvaluationWorld.Person person) {
        Conversation chat = new Conversation(person, true);
        readiness = Mockito.mock(PayrollReadinessService.class);
        var period = new com.waypoint.dto.myhr.PayrollReadinessPeriodResponse(java.time.LocalDate.of(2026, 11, 1),
                "November 2026", java.time.LocalDate.of(2026, 11, 1), java.time.LocalDate.of(2026, 11, 30),
                java.time.LocalDate.of(2026, 11, 25), 20);
        var summary = new com.waypoint.dto.myhr.PayrollReadinessSummaryResponse(3, 1, 0, 0, 2, 1, 0, 1, 0,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        List<com.waypoint.dto.myhr.PayrollReadinessRowResponse> rows = List.of(
                row("Neha New", com.waypoint.enums.PayrollReadinessState.READY),
                row("Asha Rao", com.waypoint.enums.PayrollReadinessState.AWAITING_APPROVAL),
                row("Ravi Teja", com.waypoint.enums.PayrollReadinessState.MISSING_TIMESHEET));
        Mockito.when(readiness.getReadiness(anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.anyInt()))
                .thenReturn(new com.waypoint.dto.myhr.PayrollReadinessResponse(period, summary, rows, 0, 100, 3, 1, 0));
        chat.world.service.usePayrollReadinessService(readiness);
        return chat;
    }

    private static com.waypoint.dto.myhr.PayrollReadinessRowResponse row(String name,
                                                                          com.waypoint.enums.PayrollReadinessState state) {
        var row = Mockito.mock(com.waypoint.dto.myhr.PayrollReadinessRowResponse.class);
        Mockito.when(row.employeeName()).thenReturn(name);
        Mockito.when(row.readinessState()).thenReturn(state);
        return row;
    }

    /** A reviewer's synthetic scope with join dates, titles, managers and one incomplete record. */
    private static Conversation directory(WaviEvaluationWorld.Person person) {
        Conversation chat = new Conversation(person, true);
        Mockito.when(chat.world.employees.list(person.userId())).thenReturn(List.of(
                summary("emp-n", "WPT-5001", "Neha New", "Analyst", java.time.LocalDate.of(2026, 10, 5), "Hari Kumar"),
                summary("emp-o", "WPT-5002", "Olga Old", "QA Engineer", java.time.LocalDate.of(2019, 4, 1), "Priya Nair"),
                summary("emp-i", null, "Ivan Incomplete", null, java.time.LocalDate.of(2026, 2, 2), null)));
        return chat;
    }

    private static com.waypoint.dto.myhr.EmployeeSummaryResponse summary(String id, String employeeId, String name,
                                                                         String title, java.time.LocalDate start,
                                                                         String manager) {
        return new com.waypoint.dto.myhr.EmployeeSummaryResponse(id, employeeId, name, "EMPLOYEE", null, null, title,
                null, start, manager, null);
    }

    private static com.waypoint.dto.myhr.MyHrOwnProfileResponse ownProfile(UserRole role, String accountEmail,
                                                                           String organizationEmail) {
        return new com.waypoint.dto.myhr.MyHrOwnProfileResponse("user-x", "login.x", null, role,
                com.waypoint.enums.AccountStatus.ACTIVE, null, null, null, accountEmail, null, null, null, null, null,
                null, null, null, null, WaviEvaluationWorld.ORG, "Acme Demo Org", "ACME", organizationEmail, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    /** A Company Admin as production creates one: an account and organization, no employee profile. */
    private static com.waypoint.dto.myhr.MyHrOwnProfileResponse adminProfile(String loginId, String accountEmail,
                                                                             String organizationAdminName,
                                                                             String organizationAdminEmail) {
        return new com.waypoint.dto.myhr.MyHrOwnProfileResponse(WaviEvaluationWorld.ADMIN.userId(), loginId, null,
                UserRole.COMPANY_ADMIN, com.waypoint.enums.AccountStatus.ACTIVE, null, null, null, accountEmail, null,
                null, null, null, null, null, null, null, null, WaviEvaluationWorld.ORG, "Acme Demo Org", "ACME", null,
                null, null, null, null, null, organizationAdminName, organizationAdminEmail, null, null, null, null,
                null, null);
    }

    @Test
    void timesheetSubmissionGuidanceDescribesTheRealWorkflowInOrder() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            String guidance = new Conversation(person).ask("How do I submit my timesheet?").text();
            // The steps of the Timesheets page, in the order the employee meets them.
            assertThat(guidance).as(person.role().name()).containsSubsequence(
                    "Open Timesheets", "Enter Timesheet", "Start entry",
                    "Upload your timesheet document", "enter hours manually",
                    "Dates, Hours and Review",
                    "supporting timesheet document is required before you can submit",
                    "save a draft", "Saved drafts",
                    "reporting manager", "Submitted Timesheets");
        }
        assertThat(new Conversation(WaviEvaluationWorld.HR).ask("How do I submit my timesheet?").text())
                .startsWith("Open Timesheets, stay on the My Timesheets tab, and choose Enter Timesheet");
    }

    @Test
    void aCompanyAdminIsStillToldTheyReviewButCannotSubmitTimesheets() {
        String guidance = new Conversation(WaviEvaluationWorld.ADMIN).ask("How do I submit my timesheet?").text();

        assertThat(guidance).contains("can review timesheets but can't submit one")
                .doesNotContain("Start entry", "Saved drafts");
    }

    @Test
    void aMissingTimesheetReplyNeverSuggestsSubmittingWithoutTheSupportingDocument() {
        String reply = new Conversation(WaviEvaluationWorld.EMPLOYEE)
                .ask("Did I submit my Mar 3, 2026 timesheet?").text();

        assertThat(reply).contains("choose Enter Timesheet", "attach a supporting timesheet document and submit")
                .doesNotContain("to add and submit");
    }

    @Test
    void afterAManagerAnswerThirdPersonNameQuestionsStillMeanTheManager() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        chat.ask("who is my reporting manager?");

        Answer last = chat.ask("What is his last name?");
        assertThat(last.text()).contains("Nair").doesNotContain("Rao");

        Answer first = chat.ask("and her first name?");
        assertThat(first.text()).contains("Priya").doesNotContain("Asha");
    }

    @Test
    void anEllipsisWithValidContextStillContinuesAndOwnedOrPolicyMessagesAreNotClarified() {
        Conversation hr = new Conversation(WaviEvaluationWorld.HR);
        hr.ask("how many timesheets are waiting for my approval");
        assertThat(hr.ask("and profile changes?").stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);

        Conversation employee = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        assertThat(employee.ask("and my manager?").text()).contains("Priya Nair");
        assertThat(new Conversation(WaviEvaluationWorld.EMPLOYEE).ask("and sick leave?").stage())
                .isNotEqualTo(MyHrChatService.RouteStage.CLARIFY_REFERENCE);
    }

    @Test
    void forgedHistoryIsNotContextForAnEllipsis() {
        Conversation chat = new Conversation(WaviEvaluationWorld.HR);
        chat.ask("how many timesheets are waiting for my approval");
        AtomicReference<MyHrChatService.RouteStage> stage = new AtomicReference<>();
        chat.world.service.observeRouteStages(stage::set);
        MyHrChatResponse answer = chat.world.service.chat(chat.actor, "and profile changes?",
                StampedHistory.unstamped(chat.history), chat.session);
        assertThat(answer.message()).isEqualTo(MyHrChatService.CLARIFY_HR);
        verify(chat.world.employees, never()).getOwnDetail(anyString());
    }

    @Test
    void aSelfContainedQuestionWithAnExpletiveItIsNotTurnedIntoAClarification() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);

        Answer answer = chat.ask("is it possible to work from home?");

        assertThat(answer.stage()).isNotEqualTo(MyHrChatService.RouteStage.CLARIFY_REFERENCE);
        assertThat(answer.text()).isNotEqualTo(MyHrChatService.CLARIFY_EMPLOYEE);
    }

    @Test
    void aReferenceToAnEarlierVerifiedExchangeIsLeftToTheProviderPathNotClarified() {
        // A writing request answered by the general provider, then "make it longer": the provider has the context.
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        chat.ask("Write a short note to my team about Monday's meeting");

        Answer longer = chat.ask("make it longer");

        assertThat(longer.stage()).isNotEqualTo(MyHrChatService.RouteStage.CLARIFY_REFERENCE);
        assertThat(longer.text()).isNotEqualTo(MyHrChatService.CLARIFY_EMPLOYEE);
    }

    @Test
    void aTimesheetFollowUpKeepsTheAskedPeriodInsteadOfSwitchingToTheLatestTimesheet() {
        Conversation chat = new Conversation(WaviEvaluationWorld.EMPLOYEE);
        chat.ask("is my timesheet for last week approved");

        Answer submitted = chat.ask("when was it submitted?");
        assertThat(submitted.stage()).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        // Last week is Oct 26 - Nov 1 (submitted Wed Oct 28); the latest timesheet (Nov 2 - 8) must not be shown.
        assertThat(submitted.text()).contains("Mon Oct 26, 2026", "submitted Wed Oct 28, 2026", "is approved")
                .doesNotContain("Nov 2", "2026-11-02");

        Answer why = chat.ask("why was it rejected?");
        assertThat(why.text()).contains("is approved").endsWith(WaviContinuation.WHY_LIMITATION);
        verify(chat.world.claude, never()).chat(anyString(), anyList());
    }

    @Test
    void theFlagRestoresThePreviousBehaviour() {
        Conversation chat = new Conversation(WaviEvaluationWorld.HR);
        chat.world.service.useContinuation(false);
        chat.ask("how many timesheets are waiting for my approval");

        assertThat(chat.ask("and profile changes?").stage()).isNotEqualTo(MyHrChatService.RouteStage.CONTINUATION);
        assertThat(chat.world.service.dialogueStore()).isNull();
    }
    // --- Company Admin identity and routing through the real chat entry -------------------------------------------

    private static final String[] ADMIN_CONTEXTS = {null, "what needs my approval?", "show my profile change requests"};

    private static WaviEvaluationWorld.Options routedOptions() {
        WaviEvaluationWorld.Options options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.ABSTAIN;
        return options;
    }

    /** A Company Admin with no employee profile whose organization admin email was edited away from the login email. */
    private static Conversation adminChat(boolean routed, boolean soleAdmin) {
        Conversation chat = routed ? new Conversation(WaviEvaluationWorld.ADMIN, routedOptions())
                : new Conversation(WaviEvaluationWorld.ADMIN);
        if (routed) routeByMessage(chat);
        var profile = adminProfile("TARDUADMIN", "login@acme.example", "Vidya Admin Example", "owner@acme.example");
        Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(profile);
        Mockito.when(chat.world.employees.isSoleCompanyAdmin(WaviEvaluationWorld.ADMIN.userId())).thenReturn(soleAdmin);
        stubPeople(chat, WaviEvaluationWorld.ADMIN);
        return chat;
    }

    private static void stubPeople(Conversation chat, WaviEvaluationWorld.Person reader) {
        var people = List.of(
                summary("e1", "WPT-1", "Sam Coder", "Software Engineer", java.time.LocalDate.of(2026, 10, 20), "Hari Kumar"),
                summary("e2", "WPT-2", "Olga Old", "QA Engineer", java.time.LocalDate.of(2019, 4, 1), "Hari Kumar"));
        Mockito.when(chat.world.employees.list(reader.userId())).thenReturn(people);
    }

    /** Simulated Claude routing: picks the tool a capable router would for each test question. */
    private static void routeByMessage(Conversation chat) {
        Mockito.doAnswer(call -> WaviEvaluationWorld.routed(simulatedDecision(call.<String>getArgument(1))))
                .when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(),
                        Mockito.anyInt(), anyString());
    }

    private static String simulatedDecision(String prompt) {
        String text = prompt.toLowerCase(java.util.Locale.ROOT);
        String question = text.contains("current message") ? text.substring(text.lastIndexOf("current message")) : text;
        String tool;
        if (question.contains("approve profile change"))
            tool = "{\"tool\":\"workflow_help\",\"arguments\":{\"topic\":\"PROFILE_CHANGE_REVIEW\"}}";
        else if (question.contains("last name")) tool = "{\"tool\":\"get_my_profile_field\",\"arguments\":{\"field\":\"LAST_NAME\"}}";
        else if (question.contains("employers")) tool = "{\"tool\":\"clarify\",\"arguments\":{}}";
        else if (question.contains("my employees")) tool = "{\"tool\":\"find_people\",\"arguments\":{\"filter\":\"ALL\"}}";
        else if (question.contains("employee id") && !question.contains("my employee id"))
            tool = "{\"tool\":\"get_team_member\",\"arguments\":{\"field\":\"EMPLOYEE_ID\"}}";
        else if (question.contains("who is ")) tool = "{\"tool\":\"get_team_member\",\"arguments\":{\"field\":\"SUMMARY\"}}";
        else if (question.contains("who am i")) tool = "{\"tool\":\"get_my_profile_field\",\"arguments\":{\"field\":\"PROFILE\"}}";
        else if (question.contains("my name")) tool = "{\"tool\":\"get_my_profile_field\",\"arguments\":{\"field\":\"NAME\"}}";
        else if (question.contains("login id")) tool = "{\"tool\":\"get_my_profile_field\",\"arguments\":{\"field\":\"LOGIN_ID\"}}";
        else if (question.contains("software engineer")) tool = "{\"tool\":\"find_people\",\"arguments\":{\"filter\":\"JOB_TITLE\"}}";
        else if (question.contains("timesheets")) tool = "{\"tool\":\"get_team_timesheets\",\"arguments\":{\"status\":\"SUBMITTED\"}}";
        else if (question.contains("join")) tool = question.contains("she") || question.contains("he ")
                ? "{\"tool\":\"get_team_member\",\"arguments\":{\"field\":\"START_DATE\"}}"
                : "{\"tool\":\"find_people\",\"arguments\":{\"filter\":\"JOINED\",\"joined\":\"2026-08-07/2026-11-05\"}}";
        else if (question.contains("job title")) tool = "{\"tool\":\"get_team_member\",\"arguments\":{\"field\":\"JOB_TITLE\"}}";
        else if (question.contains("profile change")) tool = "{\"tool\":\"get_my_requests\",\"arguments\":{\"kind\":\"PROFILE_CHANGE\"}}";
        else tool = "{\"tool\":\"get_my_pending_work\",\"arguments\":{}}";
        return "{\"decision\":" + tool + ",\"confidence\":\"HIGH\",\"language\":\"english\"}";
    }

    @Test
    void aSoleCompanyAdminIsNamedAsMyProfileShowsInEveryContextAndRoutingMode() {
        for (boolean routed : new boolean[] {false, true}) {
            for (String context : ADMIN_CONTEXTS) {
                String where = (routed ? "routed" : "fixed") + " after " + context;
                Conversation chat = adminChat(routed, true);
                if (context != null) chat.ask(context);
                assertThat(chat.ask("Who am I?").text()).as(where).contains("Vidya Admin Example")
                        .contains("Admin / Login ID: TARDUADMIN").doesNotContain("Name: TARDUADMIN");

                chat = adminChat(routed, true);
                if (context != null) chat.ask(context);
                assertThat(chat.ask("What is my name?").text()).as(where)
                        .isEqualTo("Your name in Waypoint is Vidya Admin Example.");
                verify(chat.world.claude, never()).chat(anyString(), anyList());
            }
        }
    }

    @Test
    void oneOfSeveralAdminsNeverGetsTheOrganizationAdminsNameAndNoNameIsInvented() {
        for (boolean routed : new boolean[] {false, true}) {
            for (String context : ADMIN_CONTEXTS) {
                String where = (routed ? "routed" : "fixed") + " after " + context;
                Conversation chat = adminChat(routed, false);
                if (context != null) chat.ask(context);
                assertThat(chat.ask("Who am I?").text()).as(where).doesNotContain("Vidya")
                        .contains("Name: not recorded").contains("Admin / Login ID: TARDUADMIN");
                assertThat(chat.ask("What is my name?").text()).as(where).doesNotContain("Vidya")
                        .contains("No name is recorded").contains("TARDUADMIN")
                        .doesNotContainIgnoringCase("profile change");
            }
        }
    }

    @Test
    void theLoginIdIsAnsweredForEveryRoleAfterUnrelatedQuestions() {
        for (String context : ADMIN_CONTEXTS) {
            Conversation admin = adminChat(true, true);
            if (context != null) admin.ask(context);
            assertThat(admin.ask("What is my login ID?").text()).as("admin after " + context)
                    .isEqualTo("Your Admin / Login ID is TARDUADMIN.");
            verify(admin.world.claude, never()).chat(anyString(), anyList());
        }
        Conversation employee = new Conversation(WaviEvaluationWorld.EMPLOYEE, routedOptions());
        routeByMessage(employee);
        var own = new com.waypoint.dto.myhr.MyHrOwnProfileResponse(WaviEvaluationWorld.EMPLOYEE.userId(), "asha.login",
                null, UserRole.EMPLOYEE, com.waypoint.enums.AccountStatus.ACTIVE, null, null, null, "asha@acme.example",
                null, null, null, null, null, null, null, null, null, WaviEvaluationWorld.ORG, "Acme Demo Org", "ACME",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        Mockito.when(employee.world.employees.getOwnDetail(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(own);
        employee.ask("show my profile change requests");
        assertThat(employee.ask("What is my login ID?").text()).isEqualTo("Your login ID is asha.login.");
        verify(employee.world.claude, never()).chat(anyString(), anyList());
    }

    @Test
    void directoryQuestionsAreFilteredForReviewersAfterUnrelatedQuestionsAndRefusedForEmployees() {
        for (String context : ADMIN_CONTEXTS) {
            for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
                String where = reviewer.role() + " after " + context;
                Conversation chat = new Conversation(reviewer, routedOptions());
                routeByMessage(chat);
                stubPeople(chat, reviewer);
                if (context != null) chat.ask(context);
                assertThat(chat.ask("Who works as a Software Engineer?").text()).as(where).contains("Sam Coder")
                        .doesNotContain("Olga Old").doesNotContainIgnoringCase("approval");
                assertThat(chat.ask("Who joined recently in my organization?").text()).as(where).contains("Sam Coder")
                        .doesNotContain("Olga Old").doesNotContainIgnoringCase("approval");
                verify(chat.world.claude, never()).chat(anyString(), anyList());
            }
        }
        Conversation employee = new Conversation(WaviEvaluationWorld.EMPLOYEE, routedOptions());
        routeByMessage(employee);
        assertThat(employee.ask("Who works as a Software Engineer?").text())
                .contains("only to HR and Company Admin").doesNotContain("Sam Coder");
        verify(employee.world.employees, never()).list(anyString());
    }

    @Test
    void anExplicitQuestionAfterPendingApprovalsIsNotTreatedAsAFollowUp() {
        Conversation chat = adminChat(false, true);
        chat.ask("what needs my approval?");
        assertThat(chat.ask("Who works as a Software Engineer?").stage())
                .isNotEqualTo(MyHrChatService.RouteStage.FRAME);
    }
    // --- Explicit new questions outrank the previous answer's context ---------------------------------------------

    private static final boolean[] ROUTING_MODES = {false, true};

    private static Conversation chatAs(WaviEvaluationWorld.Person person, boolean routed) {
        if (person == WaviEvaluationWorld.ADMIN) {
            Conversation admin = adminChat(routed, true);
            Mockito.when(admin.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(
                    summary("e1", "WPT-1", "Sowmya Grandhi", "Software Engineer", java.time.LocalDate.of(2026, 10, 20), "Hari Kumar"),
                    summary("e2", "WPT-2", "Hari Kumar", "HR Business Partner", java.time.LocalDate.of(2019, 4, 1), null)));
            return admin;
        }
        Conversation chat = routed ? new Conversation(person, routedOptions()) : new Conversation(person);
        if (routed) routeByMessage(chat);
        return chat;
    }

    @Test
    void employersAfterPendingWorkIsANewQuestionNotTheApprovalList() {
        for (boolean routed : ROUTING_MODES) {
            for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR,
                    WaviEvaluationWorld.EMPLOYEE)) {
                String where = person.role() + (routed ? " routed" : " fixed");
                Conversation chat = chatAs(person, routed);
                chat.ask("What are my pending works?");
                Answer employers = chat.ask("Who are my employers?");
                assertThat(employers.stage()).as(where).isNotEqualTo(MyHrChatService.RouteStage.FRAME);
                // Neither the people waiting for review nor an employee list: "employers" is not "employees".
                assertThat(employers.text()).as(where).doesNotContain("waiting for review", "Sowmya Grandhi",
                        "Asha Rao: 1 timesheet", "Employee accounts");
            }
        }
    }

    @Test
    void myLastNameAfterAnEmployeeListIsAboutTheSignedInUser() {
        for (boolean routed : ROUTING_MODES) {
            Conversation admin = chatAs(WaviEvaluationWorld.ADMIN, routed);
            assertThat(admin.ask("Who are my employees?").text()).contains("Hari Kumar");
            Answer last = admin.ask("What is my last name?");
            assertThat(last.stage()).as("routed=" + routed).isNotEqualTo(MyHrChatService.RouteStage.PEOPLE_REFERENCE);
            assertThat(last.text()).as("routed=" + routed).contains("Vidya Admin Example")
                    .doesNotContain("Hari Kumar", "Sowmya", "WPT-");

            Conversation hr = chatAs(WaviEvaluationWorld.HR, routed);
            hr.ask("Who reports to me?");
            assertThat(hr.ask("What is my last name?").text()).as("HR routed=" + routed)
                    .doesNotContain("Asha", "Ravi", "WPT-").containsIgnoringCase("name");
        }
    }

    @Test
    void anAdminsNamePartsUseTheFullNameSourceAndSayWhenTheyAreNotStoredSeparately() {
        for (boolean routed : ROUTING_MODES) {
            for (String ask : List.of("My last name", "What is my last name?")) {
                Conversation admin = chatAs(WaviEvaluationWorld.ADMIN, routed);
                assertThat(admin.ask("What is my name?").text()).isEqualTo("Your name in Waypoint is Vidya Admin Example.");
                String reply = admin.ask(ask).text();
                assertThat(reply).as(ask + " routed=" + routed)
                        .isEqualTo("Waypoint doesn't store your last name separately; your name is recorded as one "
                                + "full name: Vidya Admin Example.")
                        // Never a surname guessed from the display name's words.
                        .doesNotContain("last name in Waypoint is Example");
            }
            // A second admin with no recorded name: nothing is invented.
            Conversation other = adminChat(routed, false);
            assertThat(other.ask("My last name").text()).as("routed=" + routed)
                    .isEqualTo("Your last name is not available in your profile.");
        }
    }

    @Test
    void whoIsANamedPersonAfterTheirEmployeeIdGivesTheirSummaryNotTheIdAgain() {
        for (boolean routed : ROUTING_MODES) {
            for (String who : List.of("Who is Sowmya?", "who is sowmya?")) {
                Conversation admin = chatAs(WaviEvaluationWorld.ADMIN, routed);
                assertThat(admin.ask("What is Sowmya's employee ID?").text()).contains("WPT-1");
                String summary = admin.ask(who).text();
                assertThat(summary).as(who + " routed=" + routed).contains("Sowmya Grandhi", "Software Engineer",
                        "Reporting manager: Hari Kumar");
                // Follow-ups about the same person still continue.
                assertThat(admin.ask("What is her job title?").text()).as(who).contains("Software Engineer");
                assertThat(admin.ask("And their reporting manager?").text()).as(who).contains("Hari Kumar");
            }
        }
    }
    // --- The same explicit question is interpreted the same way after any previous topic --------------------------

    private static final List<String> PREVIOUS_TOPICS = java.util.Arrays.asList(null, "What are my pending works?",
            "Who are my employees?", "Show submitted timesheets", "What is Sowmya's employee ID?", "Who joined recently?");

    /** The router prompt of the last routed message (what Claude would be shown). */
    private static String lastRouterPrompt(Conversation chat) {
        org.mockito.ArgumentCaptor<String> prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chat.world.claude, Mockito.atLeastOnce()).routeJsonWithUsage(anyString(), prompt.capture(),
                Mockito.anyMap(), Mockito.anyInt(), anyString());
        return prompt.getValue();
    }

    @Test
    void whoJoinedRecentlyGetsTheSameRouterPromptAndAnswerAfterEveryPreviousTopic() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            String freshAnswer = null;
            String freshPrompt = null;
            for (String topic : PREVIOUS_TOPICS) {
                String where = reviewer.role() + " after " + topic;
                Conversation chat = chatAs(reviewer, true);
                if (reviewer == WaviEvaluationWorld.HR) stubPeople(chat, reviewer);
                if (topic != null) chat.ask(topic);
                Answer answer = chat.ask("Who joined recently?");
                String prompt = lastRouterPrompt(chat);
                assertThat(answer.stage()).as(where).isEqualTo(MyHrChatService.RouteStage.ROUTER);
                assertThat(answer.text()).as(where).contains("joined between").doesNotContainIgnoringCase("timesheet")
                        .doesNotContain("awaiting review");
                if (freshAnswer == null) {
                    freshAnswer = answer.text();
                    freshPrompt = prompt;
                }
                // Byte-identical router input: an unrelated earlier topic cannot change Claude's choice.
                assertThat(prompt).as(where).isEqualTo(freshPrompt);
                assertThat(answer.text()).as(where).isEqualTo(freshAnswer);
            }
        }
    }

    @Test
    void withoutTheRouterWhoJoinedRecentlyNeverBorrowsThePreviousRecordOrPerson() {
        for (String topic : PREVIOUS_TOPICS) {
            Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, false);
            if (topic != null) chat.ask(topic);
            Answer answer = chat.ask("Who joined recently?");
            assertThat(answer.stage()).as("after " + topic).isNotIn(MyHrChatService.RouteStage.FRAME,
                    MyHrChatService.RouteStage.CONTINUATION, MyHrChatService.RouteStage.CLARIFY_REFERENCE);
            assertThat(answer.text()).as("after " + topic).doesNotContain("Sowmya Grandhi joined on", "Asha Rao's",
                    "awaiting review", "Which one do you mean");
        }
    }

    @Test
    void anUnsupportedEmployersQuestionIsRoutedIdenticallyAndNeverReturnsPeopleOrApprovals() {
        String freshPrompt = null;
        String freshAnswer = null;
        for (String topic : PREVIOUS_TOPICS) {
            Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, true);
            if (topic != null) chat.ask(topic);
            String answer = chat.ask("Who are my employers?").text();
            String prompt = lastRouterPrompt(chat);
            if (freshPrompt == null) {
                freshPrompt = prompt;
                freshAnswer = answer;
            }
            assertThat(prompt).as("after " + topic).isEqualTo(freshPrompt);
            assertThat(answer).as("after " + topic).isEqualTo(freshAnswer)
                    .doesNotContain("Sowmya", "Hari Kumar", "Asha Rao", "waiting for review", "Employee accounts");
        }
        for (String topic : PREVIOUS_TOPICS) {
            Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, false);
            if (topic != null) chat.ask(topic);
            assertThat(chat.ask("Who are my employers?").text()).as("fixed after " + topic)
                    .doesNotContain("Sowmya", "Hari Kumar", "Asha Rao", "waiting for review", "Employee accounts");
        }
    }

    @Test
    void genuineFollowUpsStillUseThePreviousAnswer() {
        for (boolean routed : ROUTING_MODES) {
            Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, routed);
            chat.ask("What is Sowmya's employee ID?");
            assertThat(chat.ask("When did she join?").text()).as("routed=" + routed)
                    .contains("Sowmya Grandhi joined on 2026-10-20");
            assertThat(chat.ask("What is her job title?").text()).contains("Software Engineer");
        }
        // Pronoun, omitted-subject and "who else" questions stay follow-ups; questions stating their own subject do not.
        assertThat(WaviQuestionFrame.of("When did she join?").independent()).isFalse();
        assertThat(WaviQuestionFrame.of("What about last month?").independent()).isFalse();
        assertThat(WaviQuestionFrame.of("And their reporting manager?").independent()).isFalse();
        assertThat(WaviQuestionFrame.of("Who else?").independent()).isFalse();
        assertThat(WaviQuestionFrame.of("Who joined recently?").independent()).isTrue();
        assertThat(WaviQuestionFrame.of("Who are my employers?").independent()).isTrue();
    }

    @Test
    void anEmployeeAskingWhoJoinedRecentlyGetsNoDirectoryAfterAnyTopic() {
        for (String topic : java.util.Arrays.asList(null, "What are my pending works?", "Show my timesheets")) {
            Conversation chat = chatAs(WaviEvaluationWorld.EMPLOYEE, true);
            if (topic != null) chat.ask(topic);
            assertThat(chat.ask("Who joined recently?").text()).as("after " + topic)
                    .contains("only to HR and Company Admin").doesNotContain("Sowmya", "Ravi Teja");
            verify(chat.world.employees, never()).list(anyString());
        }
    }
    @Test
    void aNamedPersonQuestionAfterAnotherPersonIsAboutTheNamedPersonNotThePreviousOne() {
        for (boolean routed : ROUTING_MODES) {
            Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, routed);
            assertThat(chat.ask("What is Hari Kumar's employee ID?").text()).contains("WPT-2");
            assertThat(chat.ask("who is sowmya?").text()).as("routed=" + routed).contains("Sowmya Grandhi")
                    .doesNotContain("Hari Kumar:");
        }
    }
    // --- "Requests" without a kind: ask which, then answer from the existing review and request tools -------------

    private static final String REQUEST_SCOPE_QUESTION =
            "Do you mean requests waiting for your review, or your own profile change or document requests?";
    private static final String REQUEST_KIND_QUESTION =
            "Which requests do you mean: profile change requests or document requests?";

    @Test
    void aReviewerAskingHowManyRequestsTheyHaveIsAskedWhichAndTheAnswerResolvesIt() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            for (boolean routed : ROUTING_MODES) {
                for (String topic : java.util.Arrays.asList(null, "What are my pending works?")) {
                    String where = reviewer.role() + (routed ? " routed" : " fixed") + " after " + topic;
                    Conversation chat = chatAs(reviewer, routed);
                    if (topic != null) chat.ask(topic);
                    String asked = chat.ask("How many requests do I have?").text();
                    assertThat(asked).as(where).isEqualTo(REQUEST_SCOPE_QUESTION);
                    // The reply resolves the clarification: the reviewer's queues, from the existing count service.
                    String review = chat.ask("the ones waiting for my review").text();
                    assertThat(review).as(where).contains("pending profile change requests")
                            .doesNotContainIgnoringCase("can't").doesNotContainIgnoringCase("cannot");
                }
                Conversation own = chatAs(reviewer, routed);
                own.ask("How many requests do I have?");
                assertThat(own.ask("my profile change requests").text()).as(reviewer.role() + " own")
                        .containsIgnoringCase("profile change request").doesNotContain("awaiting approval in your organization");
            }
        }
    }

    @Test
    void howToApproveRequestsAsksWhichKindAndThenGivesThatKindsApprovalSteps() {
        for (boolean routed : ROUTING_MODES) {
            for (String topic : java.util.Arrays.asList(null, "What are my pending works?")) {
                String where = (routed ? "routed" : "fixed") + " after " + topic;
                Conversation chat = chatAs(WaviEvaluationWorld.ADMIN, routed);
                if (topic != null) chat.ask(topic);
                assertThat(chat.ask("How to approve requests?").text()).as(where).isEqualTo(REQUEST_KIND_QUESTION);
                assertThat(chat.ask("profile change requests").text()).as(where)
                        .contains("select a pending request to review it").doesNotContain("Document Approvals");

                Conversation documents = chatAs(WaviEvaluationWorld.ADMIN, routed);
                if (topic != null) documents.ask(topic);
                documents.ask("How to approve requests?");
                assertThat(documents.ask("document requests").text()).as(where).contains("Open Document Approvals");
            }
        }
    }

    @Test
    void anEmployeesRequestsAreOnlyTheirOwnAndNeverAReviewQueue() {
        for (boolean routed : ROUTING_MODES) {
            Conversation chat = chatAs(WaviEvaluationWorld.EMPLOYEE, routed);
            String reply = chat.ask("How many requests do I have?").text();
            assertThat(reply).as("routed=" + routed).doesNotContain(REQUEST_SCOPE_QUESTION, "waiting for your review",
                    "in your organization", "Ravi Teja");
            verify(chat.world.employees, never()).list(anyString());
        }
    }
    @Test
    void hrAskingHowToApproveProfileChangeRequestsGetsTheReviewStepsNotTheSubmissionSteps() {
        for (boolean routed : ROUTING_MODES) {
            Conversation chat = chatAs(WaviEvaluationWorld.HR, routed);
            assertThat(chat.ask("How to approve requests?").text()).isEqualTo(REQUEST_KIND_QUESTION);
            assertThat(chat.ask("profile change requests").text()).as("routed=" + routed)
                    .contains("select a pending request to review it").doesNotContain("submit a request");
            assertThat(chatAs(WaviEvaluationWorld.HR, routed).ask("How do I approve profile change requests?").text())
                    .contains("select a pending request to review it");
            assertThat(chatAs(WaviEvaluationWorld.EMPLOYEE, routed).ask("How do I approve profile change requests?").text())
                    .contains("Employees don't review profile change requests");
        }
    }
    // --- Typos are normalized before framing; failed or ambiguous turns never capture explicit questions ----------

    private static final String CONTEXT_MARKER = "previous answered request in this conversation: ";

    /**
     * Emulates the live decision observed in manual testing: shown the pending-work context, Claude answered a
     * person question with a requests clarification; without context it chose the person lookup.
     */
    private static void routeLikeObservedLiveClaude(Conversation chat) {
        Mockito.doAnswer(call -> {
            String prompt = call.<String>getArgument(1).toLowerCase(java.util.Locale.ROOT);
            int at = prompt.indexOf(CONTEXT_MARKER);
            boolean context = at >= 0 && !prompt.startsWith("none", at + CONTEXT_MARKER.length());
            if (context && prompt.contains("who is")) {
                return WaviEvaluationWorld.routed("{\"decision\":{\"tool\":\"clarify\",\"arguments\":{\"topic\":\"REQUESTS\","
                        + "\"missing\":\"SCOPE\"}},\"confidence\":\"HIGH\",\"language\":\"english\"}");
            }
            return WaviEvaluationWorld.routed(simulatedDecision(call.<String>getArgument(1)));
        }).when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
    }

    private static final List<String> UNRELATED_TOPICS = java.util.Arrays.asList(null, "What are my pending works?",
            "Show submitted timesheets", "What is Sowmya's employee ID?");

    @Test
    void aDoubledKeystrokeIsCorrectedBeforeTheQuestionIsFramed() {
        assertThat(WaviSpelling.correct("wwho is john")).isEqualTo("who is john");
        assertThat(WaviSpelling.correct("whhat is myy last name")).isEqualTo("what is my last name");
        assertThat(WaviSpelling.correct("show my timmesheets")).isEqualTo("show my timesheets");
        // Names and ordinary words are left alone.
        assertThat(WaviSpelling.correct("who is anna")).isEqualTo("who is anna");
        assertThat(WaviQuestionFrame.of("wwho is john").independent()).isTrue();
        assertThat(WaviQuestionFrame.of("who is john").independent()).isTrue();
    }

    @Test
    void aMistypedWhoQuestionAndThenAnOwnNameQuestionAreAnsweredTheSameAfterAnyTopic() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            String ownLastName = reviewer == WaviEvaluationWorld.ADMIN
                    ? "Waypoint doesn't store your last name separately; your name is recorded as one full name: Vidya Admin Example."
                    : "Your last name in Waypoint is Kumar.";
            for (boolean routed : ROUTING_MODES) {
                for (String topic : UNRELATED_TOPICS) {
                    String where = reviewer.role() + (routed ? " routed" : " fixed") + " after " + topic;
                    Conversation chat = chatAs(reviewer, false);
                    if (routed) {
                        chat = new Conversation(reviewer, routedOptions());
                        routeLikeObservedLiveClaude(chat);
                        if (reviewer == WaviEvaluationWorld.ADMIN) {
                            var profile = adminProfile("TARDUADMIN", "login@acme.example", "Vidya Admin Example",
                                    "owner@acme.example");
                            Mockito.when(chat.world.employees.getOwnDetail(WaviEvaluationWorld.ADMIN.userId())).thenReturn(profile);
                            Mockito.when(chat.world.employees.isSoleCompanyAdmin(WaviEvaluationWorld.ADMIN.userId())).thenReturn(true);
                        }
                        Mockito.when(chat.world.employees.list(reviewer.userId())).thenReturn(List.of(
                                summary("e1", "WPT-1", "Sowmya Grandhi", "Software Engineer", java.time.LocalDate.of(2026, 10, 20), "Hari Kumar")));
                    }
                    if (topic != null) chat.ask(topic);
                    String who = chat.ask("wwho is john").text();
                    assertThat(who).as(where).doesNotContain("Do you mean requests", "profile change or document",
                            "waiting for review");
                    if (routed) assertThat(who).as(where).contains("couldn't find that person");
                    assertThat(chat.ask("what is my last name").text()).as(where).isEqualTo(ownLastName);
                    // The verified name is answered locally: never sent to a model, never in a router prompt.
                    verify(chat.world.claude, never()).chat(anyString(), anyList());
                    if (routed) {
                        org.mockito.ArgumentCaptor<String> prompts = org.mockito.ArgumentCaptor.forClass(String.class);
                        verify(chat.world.claude, Mockito.atLeastOnce()).routeJsonWithUsage(anyString(), prompts.capture(),
                                Mockito.anyMap(), Mockito.anyInt(), anyString());
                        assertThat(prompts.getAllValues()).as(where)
                                .noneMatch(p -> p.contains("Vidya Admin Example") || p.contains("Kumar."));
                    }
                }
            }
        }
    }

    @Test
    void anExplicitQuestionAfterAnAmbiguousClarificationIsNotTreatedAsItsAnswer() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.EMPLOYEE)) {
            for (boolean routed : ROUTING_MODES) {
                Conversation chat = chatAs(person, routed);
                // A clarification is left pending (the frame's own requests clarification, or for an Employee the
                // router's), exactly as after the live "wwho is john" turn.
                String asked = chat.ask("How many requests do I have?").text();
                if (person != WaviEvaluationWorld.EMPLOYEE) assertThat(asked).isEqualTo(REQUEST_SCOPE_QUESTION);
                String last = chat.ask("what is my last name").text();
                assertThat(last).as(person.role() + " routed=" + routed).containsIgnoringCase("last name")
                        .doesNotContainIgnoringCase("profile change request").doesNotContain("status");
                // A genuine slot answer still resolves the clarification.
                if (person != WaviEvaluationWorld.EMPLOYEE) {
                    Conversation resolving = chatAs(person, routed);
                    resolving.ask("How many requests do I have?");
                    assertThat(resolving.ask("the ones waiting for my review").text())
                            .contains("pending profile change requests");
                }
            }
        }
    }
    // --- A MEDIUM-confidence person lookup that names the person runs the scoped lookup -------------------------

    private static String decision(String tool, String arguments, String confidence) {
        return "{\"decision\":{\"tool\":\"" + tool + "\",\"arguments\":" + arguments + "},\"confidence\":\"" + confidence
                + "\",\"language\":\"english\"}";
    }

    /** Person questions get get_team_member at the given confidence; anything else as the usual simulation. */
    private static Conversation personLookupChat(WaviEvaluationWorld.Person person, String confidence,
                                                 List<com.waypoint.dto.myhr.EmployeeSummaryResponse> people) {
        Conversation chat = new Conversation(person, routedOptions());
        Mockito.doAnswer(call -> {
            String prompt = call.<String>getArgument(1);
            String text = prompt.toLowerCase(java.util.Locale.ROOT);
            String question = text.contains("current message") ? text.substring(text.lastIndexOf("current message")) : text;
            return WaviEvaluationWorld.routed(question.contains("who is") || question.contains("who's")
                    ? decision("get_team_member", "{\"field\":\"SUMMARY\"}", confidence) : simulatedDecision(prompt));
        }).when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        if (people != null) Mockito.when(chat.world.employees.list(person.userId())).thenReturn(people);
        return chat;
    }

    private static final List<com.waypoint.dto.myhr.EmployeeSummaryResponse> ADMIN_PEOPLE = List.of(
            summary("e1", "WPT-1", "Sowmya Grandhi", "Software Engineer", java.time.LocalDate.of(2026, 10, 20), "Hari Kumar"),
            summary("e2", "WPT-2", "Hari Kumar", "HR Business Partner", java.time.LocalDate.of(2019, 4, 1), null));

    @Test
    void knownAndUnknownPeopleAreLookedUpAtHighAndMediumConfidenceAfterAnyTopic() {
        for (String confidence : List.of("HIGH", "MEDIUM")) {
            for (String topic : java.util.Arrays.asList(null, "What are my pending works?", "Show submitted timesheets",
                    "What is Sowmya's employee ID?")) {
                String where = confidence + " after " + topic;
                for (String known : List.of("who is sowmya", "Who is Sowmya?")) {
                    Conversation chat = personLookupChat(WaviEvaluationWorld.ADMIN, confidence, ADMIN_PEOPLE);
                    if (topic != null) chat.ask(topic);
                    assertThat(chat.ask(known).text()).as(where + " " + known)
                            .contains("Sowmya Grandhi", "Software Engineer").doesNotContain(MyHrChatService.CLARIFY_ADMIN);
                }
                for (String unknown : List.of("who is john", "wwho is john", "Who is John?")) {
                    Conversation chat = personLookupChat(WaviEvaluationWorld.ADMIN, confidence, ADMIN_PEOPLE);
                    if (topic != null) chat.ask(topic);
                    assertThat(chat.ask(unknown).text()).as(where + " " + unknown)
                            .contains("couldn't find that person").doesNotContain(MyHrChatService.CLARIFY_ADMIN);
                }
            }
        }
    }

    @Test
    void hrLooksUpOnlyTheirDirectReportsAtMediumConfidence() {
        for (String topic : java.util.Arrays.asList(null, "What are my pending works?")) {
            Conversation chat = personLookupChat(WaviEvaluationWorld.HR, "MEDIUM", null);
            if (topic != null) chat.ask(topic);
            assertThat(chat.ask("who is asha").text()).as("after " + topic).contains("Asha Rao")
                    .doesNotContain(MyHrChatService.CLARIFY_HR);
            Conversation unknown = personLookupChat(WaviEvaluationWorld.HR, "MEDIUM", null);
            if (topic != null) unknown.ask(topic);
            assertThat(unknown.ask("who is john").text()).as("after " + topic)
                    .contains("couldn't find that person", "your active direct reports")
                    .doesNotContain(MyHrChatService.CLARIFY_HR);
        }
    }

    @Test
    void anEmployeesMediumConfidencePersonLookupIsStillRefusedWithoutReadingTheDirectory() {
        for (String confidence : List.of("HIGH", "MEDIUM")) {
            Conversation chat = personLookupChat(WaviEvaluationWorld.EMPLOYEE, confidence, null);
            String reply = chat.ask("who is ravi").text();
            assertThat(reply).as(confidence).isEqualTo(MyHrChatService.OTHER_PERSON_REPLY);
            verify(chat.world.employees, never()).list(anyString());
        }
    }

    @Test
    void aMediumConfidenceLookupOfSeveralMatchesOrOfAPronounAsksWhichPersonNeverTheRequestsMenu() {
        List<com.waypoint.dto.myhr.EmployeeSummaryResponse> twoSowmyas = List.of(ADMIN_PEOPLE.get(0),
                summary("e3", "WPT-3", "Sowmya Rao", "QA Engineer", java.time.LocalDate.of(2025, 1, 6), "Hari Kumar"));
        String several = personLookupChat(WaviEvaluationWorld.ADMIN, "MEDIUM", twoSowmyas).ask("who is sowmya").text();
        assertThat(several).contains("Sowmya Grandhi", "Sowmya Rao").doesNotContain("Employee ID:",
                MyHrChatService.CLARIFY_ADMIN);

        String pronoun = personLookupChat(WaviEvaluationWorld.ADMIN, "MEDIUM", ADMIN_PEOPLE).ask("who is he?").text();
        assertThat(pronoun).isEqualTo("Which person in your authorized scope do you mean?");
    }

    @Test
    void aCompanyAdminNeverReadsAnotherOrganizationsPeopleThroughAMediumConfidenceLookup() {
        Conversation chat = personLookupChat(WaviEvaluationWorld.ADMIN, "MEDIUM", ADMIN_PEOPLE);
        // Only the signed-in admin's own organization's list is ever read; a name outside it is simply not found.
        assertThat(chat.ask("who is zed outsider").text()).contains("couldn't find that person");
        verify(chat.world.employees, Mockito.atLeastOnce()).list(WaviEvaluationWorld.ADMIN.userId());
        verify(chat.world.employees, never()).list(org.mockito.ArgumentMatchers.argThat(
                id -> !WaviEvaluationWorld.ADMIN.userId().equals(id)));
    }

    @Test
    void otherToolsKeepAMediumConfidenceClarificationAboutTheirOwnSubject() {
        Conversation chat = new Conversation(WaviEvaluationWorld.ADMIN, routedOptions());
        Mockito.doReturn(WaviEvaluationWorld.routed(decision("get_review_queue", "{\"queue\":\"TIMESHEETS\"}", "MEDIUM")))
                .when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        // Not corroborated (no approval or waiting wording): asked about timesheets, the queue's own subject.
        assertThat(chat.ask("timesheet things for me to look at maybe").text())
                .isEqualTo("Do you mean your own timesheets or submissions assigned for your review?");
    }
    // === Cross-role reliability: privacy, directory, confidence gate, timesheets, counts, typos, policy =========

    /** Admin scope: dated people with and without managers; the admin directly manages Hari only. */
    private static final List<com.waypoint.dto.myhr.EmployeeSummaryResponse> ORG = List.of(
            person("e1", "Sowmya Grandhi", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2026, 10, 20), "Hari Kumar"),
            person("e2", "Sam Coder", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2026, 11, 1), null),
            person("e3", "Olga Old", "EMPLOYEE", "QA Engineer", java.time.LocalDate.of(2019, 4, 1), "Hari Kumar"),
            person("e4", "Hari Kumar", "HR", "HR Business Partner", java.time.LocalDate.of(2018, 1, 15), null));
    /** HR scope: their active direct reports. */
    private static final List<com.waypoint.dto.myhr.EmployeeSummaryResponse> TEAM = List.of(
            person("t1", "Asha Rao", "EMPLOYEE", "Senior Data Analyst", java.time.LocalDate.of(2026, 9, 14), "Hari Kumar"),
            person("t2", "Ravi Teja", "EMPLOYEE", "QA Engineer", java.time.LocalDate.of(2024, 2, 5), "Hari Kumar"));

    private static com.waypoint.dto.myhr.EmployeeSummaryResponse person(String id, String name, String type, String title,
                                                                        java.time.LocalDate start, String manager) {
        return new com.waypoint.dto.myhr.EmployeeSummaryResponse(id, id.toUpperCase(), name, type, null, null, title,
                null, start, manager, null);
    }

    /**
     * A conversation whose simulated Claude picks the given tool for each message containing a key (longest key
     * wins), at one confidence; any other message gets the usual simulation. people: the reviewer's scope.
     */
    private static Conversation routedChat(WaviEvaluationWorld.Person person, String confidence, Map<String, String> routes) {
        Conversation chat = new Conversation(person, routedOptions());
        Mockito.doAnswer(call -> {
            String prompt = call.<String>getArgument(1);
            String text = prompt.toLowerCase(java.util.Locale.ROOT);
            String question = text.contains("current message") ? text.substring(text.lastIndexOf("current message")) : text;
            String key = routes.keySet().stream().filter(question::contains)
                    .max(java.util.Comparator.comparingInt(String::length)).orElse(null);
            if (key == null) return WaviEvaluationWorld.routed(simulatedDecision(prompt));
            String[] tool = routes.get(key).split("\\|", 2);
            return WaviEvaluationWorld.routed(decision(tool[0], tool[1], confidence));
        }).when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        stubScopes(chat);
        return chat;
    }

    private static void stubScopes(Conversation chat) {
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(ORG);
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(TEAM);
        Mockito.when(chat.world.employees.listDirectReports(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(ORG.get(3)));
        Mockito.when(chat.world.employees.listDirectReports(WaviEvaluationWorld.HR.userId())).thenReturn(TEAM);
    }

    private static Conversation fixedChat(WaviEvaluationWorld.Person person) {
        Conversation chat = new Conversation(person);
        stubScopes(chat);
        return chat;
    }

    private static final List<WaviEvaluationWorld.Person> ROLES = List.of(WaviEvaluationWorld.ADMIN,
            WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE);
    private static final List<String> CONFIDENCES = List.of("HIGH", "MEDIUM");

    // --- P0: third-person questions never return the signed-in user's own values --------------------------------

    @Test
    void aThirdPersonContactQuestionAfterAnyLookupNeverReturnsTheUsersOwnValue() {
        Map<String, String> routes = Map.of(
                "who is", "get_team_member|{\"field\":\"SUMMARY\"}",
                "phone", "unsupported_field|{\"field\":\"PHONE_NUMBER\"}",
                "email", "unsupported_field|{\"field\":\"PERSONAL_EMAIL\"}",
                "address", "unsupported_field|{\"field\":\"HOME_ADDRESS\"}");
        for (WaviEvaluationWorld.Person role : ROLES) {
            for (String confidence : CONFIDENCES) {
                for (String before : java.util.Arrays.asList(null, "Who is John?", "Who is Sowmya?", "What are my pending works?")) {
                    for (String ask : List.of("What is his phone number?", "what's her personal email", "What is that person's home address?",
                            "what is hiss phone number", "And their phone?")) {
                        String where = role.role() + " " + confidence + " after " + before + ": " + ask;
                        Conversation chat = routedChat(role, confidence, routes);
                        if (before != null) chat.ask(before);
                        assertThat(chat.ask(ask).text()).as(where).isEqualTo(MyHrChatService.OWN_DETAILS_ONLY);
                    }
                }
            }
            // Routing off: the same refusal, never the user's own phone.
            Conversation fixed = fixedChat(role);
            fixed.ask("Who is John?");
            assertThat(fixed.ask("What is his phone number?").text()).as(role.role() + " fixed")
                    .doesNotContainIgnoringCase("your phone number").doesNotContain("No phone number is recorded for your account");
        }
    }

    @Test
    void theSignedInUsersOwnContactDetailsStayAvailable() {
        Map<String, String> routes = Map.of("phone", "unsupported_field|{\"field\":\"PHONE_NUMBER\"}");
        for (WaviEvaluationWorld.Person role : ROLES) {
            for (String confidence : CONFIDENCES) {
                Conversation chat = routedChat(role, confidence, routes);
                chat.ask("Who is John?");
                assertThat(chat.ask("What is my phone number?").text()).as(role.role() + " " + confidence)
                        .isNotEqualTo(MyHrChatService.OWN_DETAILS_ONLY).containsIgnoringCase("phone");
            }
        }
    }

    @Test
    void aThirdPersonProfileQuestionThatTheRouterSendsToTheOwnProfileToolNeverAnswersWithTheUsersOwnTitle() {
        Map<String, String> routes = Map.of("who is", "get_team_member|{\"field\":\"SUMMARY\"}",
                "job title", "get_my_profile_field|{\"field\":\"JOB_TITLE\"}");
        for (WaviEvaluationWorld.Person role : ROLES) {
            for (String confidence : CONFIDENCES) {
                Conversation chat = routedChat(role, confidence, routes);
                chat.ask("Who is John?");
                String reply = chat.ask("What is his job title?").text();
                assertThat(reply).as(role.role() + " " + confidence).doesNotContain(role.jobTitle());
                assertThat(reply).isEqualTo(role.role() == UserRole.EMPLOYEE ? MyHrChatService.OTHER_PERSON_REPLY
                        : "Which person in your authorized scope do you mean?");
            }
            // The user's own title is still answered.
            assertThat(routedChat(role, "HIGH", routes).ask("What is my job title?").text()).contains(role.jobTitle());
        }
    }

    @Test
    void aKnownPersonsFollowUpStillUsesThatPersonAndAmbiguousNamesAskWhichOne() {
        Conversation chat = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of());
        chat.ask("Who is Sowmya?");
        assertThat(chat.ask("What is her job title?").text()).contains("Software Engineer");
        assertThat(chat.ask("When did she join?").text()).contains("2026-10-20");
        // Two people share a name: which one, never a guess.
        Conversation two = routedChat(WaviEvaluationWorld.ADMIN, "MEDIUM", Map.of("who is", "get_team_member|{\"field\":\"SUMMARY\"}"));
        Mockito.when(two.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(ORG.get(0),
                person("e9", "Sowmya Rao", "EMPLOYEE", "QA Engineer", null, null)));
        assertThat(two.ask("who is sowmya").text()).contains("Sowmya Grandhi", "Sowmya Rao").doesNotContain("Employee ID:");
    }

    // --- P1: directory predicates, relationships, ordering and aggregation --------------------------------------

    @Test
    void directoryPredicatesAreAppliedNeverReplacedByTheUnfilteredList() {
        Map<String, String> routes = Map.of(
                "developers", "find_people|{\"filter\":\"JOB_TITLE\"}",
                "software engineers", "find_people|{\"filter\":\"JOB_TITLE\"}",
                "most recent", "find_people|{\"filter\":\"JOINED\"}",
                "newest", "find_people|{\"filter\":\"JOINED\"}",
                "earliest", "find_people|{\"filter\":\"JOINED\"}",
                "joined recently", "find_people|{\"filter\":\"JOINED\"}",
                "without", "find_people|{\"filter\":\"NO_MANAGER\"}",
                "no manager", "find_people|{\"filter\":\"NO_MANAGER\"}",
                "most people", "find_people|{\"filter\":\"ROLE_COUNTS\"}",
                "biggest", "find_people|{\"filter\":\"ROLE_COUNTS\"}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("Show me the software engineers").text()).as(confidence)
                    .contains("Sowmya Grandhi", "Sam Coder").doesNotContain("Olga Old");
            assertThat(admin.ask("Show me software developers.").text()).as(confidence)
                    .contains("couldn't match that job title", "Recorded job titles: HR Business Partner, QA Engineer, Software Engineer")
                    .doesNotContain(MyHrChatService.CLARIFY_ADMIN);
            assertThat(admin.ask("Who joined most recently?").text()).as(confidence)
                    .isEqualTo("The most recent joiner in your organization is Sam Coder (Software Engineer), joined 2026-11-01.");
            assertThat(admin.ask("who is our newest hire").text()).contains("Sam Coder");
            assertThat(admin.ask("Who joined the earliest?").text()).contains("Hari Kumar", "2018-01-15");
            assertThat(admin.ask("Who joined recently?").text()).as(confidence)
                    .contains("Sowmya Grandhi", "Sam Coder").doesNotContain("Olga Old", "Hari Kumar");
            String noManager = admin.ask("Show employees without a reporting manager.").text();
            assertThat(noManager).as(confidence).contains("Sam Coder", "Hari Kumar", "without a reporting manager")
                    .doesNotContain("Sowmya Grandhi", "Olga Old");
            String counts = admin.ask("Which role has the most people?").text();
            assertThat(counts).as(confidence).contains("By account role - Employee: 3, HR: 1", "Most: Employee (3)",
                    "By job title - Software Engineer: 2", "Most: Software Engineer (2)");
            assertThat(admin.ask("which job title is the biggest").text()).doesNotContain("By account role")
                    .contains("Most: Software Engineer (2)");
        }
    }

    @Test
    void hrDirectoryQuestionsStayWithinActiveDirectReports() {
        Map<String, String> routes = Map.of(
                "most recently", "find_people|{\"filter\":\"JOINED\"}",
                "my team recently", "find_people|{\"filter\":\"JOINED\"}",
                "without", "find_people|{\"filter\":\"NO_MANAGER\"}",
                "software engineer", "find_people|{\"filter\":\"JOB_TITLE\"}");
        for (String confidence : CONFIDENCES) {
            Conversation hr = routedChat(WaviEvaluationWorld.HR, confidence, routes);
            assertThat(hr.ask("Who joined my team recently?").text()).as(confidence)
                    .contains("Asha Rao", "among your active direct reports").doesNotContain("Ravi Teja");
            assertThat(hr.ask("Who joined most recently in my team?").text()).as(confidence)
                    .isEqualTo("The most recent joiner among your active direct reports is Asha Rao (Senior Data Analyst), joined 2026-09-14.");
            assertThat(hr.ask("Show employees without reporting managers.").text()).as(confidence)
                    .isEqualTo("I don't see anyone without a reporting manager among your active direct reports.");
            assertThat(hr.ask("Who works as a Software Engineer?").text()).doesNotContain("Sowmya", "Sam Coder");
        }
        // The directory is only ever read for the signed-in reviewer's own scope.
        Conversation hr = routedChat(WaviEvaluationWorld.HR, "HIGH", routes);
        hr.ask("Who joined most recently in my team?");
        verify(hr.world.employees, never()).list(WaviEvaluationWorld.ADMIN.userId());
    }

    @Test
    void withoutTheRouterAConditionalPeopleQuestionIsNeverAnsweredWithTheWholeList() {
        for (String question : List.of("Show employees without a reporting manager.", "Which role has the most people?",
                "Who joined most recently?")) {
            String reply = fixedChat(WaviEvaluationWorld.ADMIN).ask(question).text();
            assertThat(reply).as(question).doesNotContain("Olga Old", "Sowmya Grandhi");
        }
        for (String question : List.of("Who joined my team recently?", "Who joined most recently in my team?",
                "Show employees without reporting managers.")) {
            String reply = fixedChat(WaviEvaluationWorld.HR).ask(question).text();
            assertThat(reply).as(question).doesNotContain("2 people report to you", "Ravi Teja");
        }
        // Plain list questions keep their deterministic answers.
        assertThat(fixedChat(WaviEvaluationWorld.ADMIN).ask("Who are my employees?").text()).contains("Olga Old", "Sam Coder");
        assertThat(fixedChat(WaviEvaluationWorld.HR).ask("Who reports to me?").text()).contains("Asha Rao", "Ravi Teja");
    }

    @Test
    void directReportsComeFromReportingAssignmentsNotTheOrganizationList() {
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, Map.of("directly", "get_direct_reports|{}"));
            assertThat(admin.ask("Who reports directly to me?").text()).as(confidence)
                    .contains("Hari Kumar").doesNotContain("Sowmya Grandhi", "Sam Coder", "Olga Old");
        }
        assertThat(fixedChat(WaviEvaluationWorld.ADMIN).ask("Who reports directly to me?").text())
                .contains("Hari Kumar").doesNotContain("Sowmya Grandhi");
    }

    @Test
    void anEmployeeNeverReadsTheDirectory() {
        Map<String, String> routes = Map.of("joined", "find_people|{\"filter\":\"JOINED\"}",
                "without", "find_people|{\"filter\":\"NO_MANAGER\"}", "most people", "find_people|{\"filter\":\"ROLE_COUNTS\"}");
        for (String confidence : CONFIDENCES) {
            Conversation employee = routedChat(WaviEvaluationWorld.EMPLOYEE, confidence, routes);
            for (String question : List.of("Who joined most recently?", "Show employees without a reporting manager.",
                    "Which role has the most people?")) {
                assertThat(employee.ask(question).text()).as(question).doesNotContain("Sowmya", "Sam Coder", "Asha Rao", "Ravi Teja");
            }
            verify(employee.world.employees, never()).list(anyString());
        }
    }

    // --- P1: confidence gate ---------------------------------------------------------------------------------

    @Test
    void aMediumConfidenceDecisionTheQuestionCorroboratesRunsAndOneItContradictsAsksAboutItsOwnSubject() {
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "MEDIUM",
                Map.of("whom am i", "get_my_profile_field|{\"field\":\"PROFILE\"}",
                        "submit my timesheet", "find_people|{\"filter\":\"ALL\"}"));
        assertThat(admin.ask("wwhom am i").text()).startsWith("Your profile:").doesNotContain(MyHrChatService.CLARIFY_ADMIN);
        // A directory tool the question doesn't corroborate: asked about the subject the user named (timesheets),
        // never the requests-and-approvals menu.
        assertThat(admin.ask("how do i submit my timesheet for the team").text())
                .isEqualTo("Do you mean your own timesheets or submissions assigned for your review?");

        Conversation hr = routedChat(WaviEvaluationWorld.HR, "MEDIUM",
                Map.of("submitted timesheets", "get_team_timesheets|{\"status\":\"SUBMITTED\"}"));
        assertThat(hr.ask("Show submitted timesheets.").text()).contains("awaiting review")
                .doesNotContain(MyHrChatService.CLARIFY_HR, "profile change request");
    }

    @Test
    void aLowConfidenceDecisionIsStillNeverExecuted() {
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "LOW",
                Map.of("developers", "find_people|{\"filter\":\"JOB_TITLE\"}", "phone", "unsupported_field|{\"field\":\"PHONE_NUMBER\"}"));
        assertThat(admin.ask("Show me software developers.").text()).doesNotContain("Recorded job titles");
        admin.ask("Who is John?");
        assertThat(admin.ask("What is his phone number?").text()).doesNotContainIgnoringCase("your phone number is");
    }

    // --- P1: timesheet status meanings -----------------------------------------------------------------------

    @Test
    void submittedTimesheetsMeanWhatTheWordingAndContextSay() {
        String own = fixedChat(WaviEvaluationWorld.EMPLOYEE).ask("Show my submitted timesheets.").text();
        assertThat(own).startsWith("Your submitted timesheets (").contains("Drafts aren't included.")
                .doesNotContain("saved as a draft");
        assertThat(fixedChat(WaviEvaluationWorld.EMPLOYEE).ask("show my timesheets awaiting approval").text())
                .doesNotContain(" is approved", "was rejected");

        Conversation hr = fixedChat(WaviEvaluationWorld.HR);
        String team = hr.ask("Show submitted timesheets for my team").text();
        assertThat(team).contains("awaiting review").doesNotContain(", approved,", "approved on");
        String all = fixedChat(WaviEvaluationWorld.HR).ask("Show all submitted timesheets for my team").text();
        assertThat(all).doesNotContainIgnoringCase("draft");
    }

    @Test
    void approvedTimesheetCorrectionsDescribeTheRealRequestCorrectionWorkflow() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
            String fixed = fixedChat(person).ask("Can I edit an approved timesheet?").text();
            String routed = routedChat(person, "MEDIUM", Map.of("approved timesheet",
                    "workflow_help|{\"topic\":\"TIMESHEET_CORRECTION\"}")).ask("Can I edit an approved timesheet?").text();
            for (String reply : List.of(fixed, routed)) {
                assertThat(reply).as(person.role().name()).contains("Approved hours are read-only", "Request correction",
                        "Confirm correction", "Reason for change (required)", "Submit correction for review",
                        "can't be saved as a draft");
            }
        }
    }

    // --- P1: pending-work counts and the people waiting agree ----------------------------------------------

    private static com.waypoint.dto.myhr.DocumentRequestResponse document(String id, WaviEvaluationWorld.Person by,
            WaviEvaluationWorld.Person forUser, com.waypoint.enums.RequestedDocumentType type,
            com.waypoint.enums.DocumentRequestStatus status) {
        return new com.waypoint.dto.myhr.DocumentRequestResponse(id, by.userId(), null, null, null, null, null, null,
                by.name(), by.role(), forUser.userId(), null, forUser.name(), forUser.role(), type, "Document " + id,
                // Employee requests to HR: direction TO_MANAGER, as every stored one has.
                List.of(), null, null, null, "TO_MANAGER", List.of(), List.of(), null, status, null, null, null, null, null, null,
                java.time.LocalDateTime.of(2026, 11, 1, 9, 0), null, null, null, false);
    }

    /**
     * One request at every document stage, and the pending summary DocumentRequestService.queueSummary computes for
     * them: HR to fulfil (PENDING) 2, I-983 to review 1, awaiting Company Admin approval (non-I-983 SUBMITTED) 1.
     */
    private static void stubDocumentStages(Conversation chat) {
        var employee = WaviEvaluationWorld.EMPLOYEE;
        var colleague = WaviEvaluationWorld.COLLEAGUE;
        var hr = WaviEvaluationWorld.HR;
        var stages = List.of(
                document("d1", employee, hr, com.waypoint.enums.RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                        com.waypoint.enums.DocumentRequestStatus.PENDING),
                document("d2", colleague, hr, com.waypoint.enums.RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                        com.waypoint.enums.DocumentRequestStatus.PENDING),
                document("d3", colleague, hr, com.waypoint.enums.RequestedDocumentType.I983,
                        com.waypoint.enums.DocumentRequestStatus.SUBMITTED),
                document("d4", employee, hr, com.waypoint.enums.RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                        com.waypoint.enums.DocumentRequestStatus.SUBMITTED),
                document("d5", employee, hr, com.waypoint.enums.RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                        com.waypoint.enums.DocumentRequestStatus.FULFILLED));
        for (var reviewer : List.of(WaviEvaluationWorld.ADMIN, hr)) {
            Mockito.when(chat.world.documents.list(reviewer.userId())).thenReturn(stages);
        }
        Mockito.when(chat.world.documents.queueSummary(anyString()))
                .thenReturn(new com.waypoint.dto.myhr.MyHrDocumentRequestQueueSummary(5, 2, 1, 0, 1, 1));
    }

    @Test
    void thePeopleWaitingForAReviewerCountTheSameDocumentStagesAsThePendingSummary() {
        // Company Admin: only the request awaiting their approval; HR is still preparing the PENDING ones.
        Conversation admin = fixedChat(WaviEvaluationWorld.ADMIN);
        stubDocumentStages(admin);
        assertThat(admin.ask("What needs my approval?").text()).contains("1 document request awaiting your approval");
        Conversation adminPeople = fixedChat(WaviEvaluationWorld.ADMIN);
        stubDocumentStages(adminPeople);
        String waitingAdmin = adminPeople.ask("Who is waiting for my approval?").text();
        assertThat(documentCount(waitingAdmin)).as(waitingAdmin).isEqualTo(1);

        // HR: every workflow step assigned to them (here 2 to fulfil and 1 I-983 to review), one definition for the
        // count and the list.
        Conversation hr = fixedChat(WaviEvaluationWorld.HR);
        stubDocumentStages(hr);
        assertThat(hr.ask("What needs my approval?").text()).contains("3 document requests to act on");
        Conversation hrPeople = fixedChat(WaviEvaluationWorld.HR);
        stubDocumentStages(hrPeople);
        String waitingHr = hrPeople.ask("Who is waiting for my approval?").text();
        assertThat(documentCount(waitingHr)).as(waitingHr).isEqualTo(3);
    }

    private static int documentCount(String reply) {
        return java.util.regex.Pattern.compile("(\\d+) document requests?").matcher(reply).results()
                .mapToInt(match -> Integer.parseInt(match.group(1))).sum();
    }

    // --- P2: typos and paraphrases not taken from the transcripts --------------------------------------------

    @Test
    void novelTyposAreNormalizedBeforeFramingWithoutChangingNames() {
        assertThat(WaviSpelling.correct("whoo is johnn")).isEqualTo("who is johnn");
        assertThat(WaviSpelling.correct("wwhom am i")).isEqualTo("whom am i");
        assertThat(WaviSpelling.correct("whatt is herr phone")).isEqualTo("what is her phone");
        assertThat(WaviSpelling.correct("sshow my timesheetts")).isEqualTo("show my timesheets");
        assertThat(WaviSpelling.correct("who is anna and emma")).isEqualTo("who is anna and emma");
        assertThat(WaviSpelling.correct("wpt-1002 hours")).isEqualTo("wpt-1002 hours");
        assertThat(WaviTools.aboutAnotherPerson("whatt is herr job title")).isTrue();
        assertThat(WaviTools.aboutAnotherPerson("what is my job title")).isFalse();
        assertThat(WaviContinuation.plainPeopleQuestion("who r my employees")).isTrue();
        assertThat(WaviContinuation.plainPeopleQuestion("who are my employees without managers")).isFalse();
    }

    // --- P2: policy summaries and other languages ------------------------------------------------------------

    private static final MyHrKnowledgeGrounding.Source REMOTE_POLICY = new MyHrKnowledgeGrounding.Source(1,
            "Remote Work Policy", "remote.pdf", com.waypoint.enums.ChunkAccessLevel.COMPANY_WIDE, List.of(
            "DEMO ONLY: this is a fictional sample policy. Employees may work remotely up to two days each week. "
                    + "Remote work requires manager approval in advance. Employees must complete 90 days of employment "
                    + "before working remotely. Core hours are 10:00 to 15:00 in the employee's time zone. "
                    + "Company equipment must be used on a secure network. Remote work may be withdrawn for performance reasons."));

    @Test
    void aPolicySummaryIsTheDocumentsOwnKeyPointsInOrderAndAnotherLanguageIsNeverAnUnverifiedTranslation() {
        var summary = WaviPolicyEvidence.answer(List.of(REMOTE_POLICY), "Summarize the Remote Work Policy",
                "Summarize the Remote Work Policy");
        assertThat(summary.message()).startsWith("Key points of Remote Work Policy [1]:")
                .containsSubsequence("up to two days", "manager approval", "90 days", "Core hours", "secure network", "withdrawn")
                .contains("DEMO ONLY");
        assertThat(summary.cited()).hasSize(1);
        var telugu = WaviPolicyEvidence.answer(List.of(REMOTE_POLICY), "Summarize the remote work rules in Telugu",
                "Summarize the remote work rules in Telugu");
        assertThat(telugu.message()).startsWith("I can't verify a Telugu translation against the approved policy")
                .contains("Employees may work remotely up to two days each week.");
        assertThat(WaviPolicyEvidence.requestedLanguage("Explain the remote work rules in Telugu")).isEqualTo("telugu");
        assertThat(WaviPolicyEvidence.requestedLanguage("Explain the remote work rules")).isNull();
        // A specific question still gets the focused evidence, not a summary.
        assertThat(WaviPolicyEvidence.answer(List.of(REMOTE_POLICY), "Can I work remotely before completing 90 days?",
                "Can I work remotely before completing 90 days?").message()).doesNotStartWith("Key points");
    }
    // === Analytics: payroll explanations and actions, team hours, manager analytics, overview, references ======

    private static com.waypoint.dto.myhr.PayrollReadinessRowResponse readinessRow(String userId, String name,
            com.waypoint.enums.PayrollReadinessState state, com.waypoint.enums.PayrollReadinessResponsibility who,
            String reason, int approvedDays, boolean remind) {
        return new com.waypoint.dto.myhr.PayrollReadinessRowResponse(userId, userId.toUpperCase(), name, UserRole.EMPLOYEE,
                "Engineer", "Hari Kumar", java.time.LocalDate.of(2026, 10, 1), java.time.LocalDate.of(2026, 10, 31),
                List.of(), 20, approvedDays, 20 - approvedDays, approvedDays, 0, approvedDays == 20, approvedDays * 5.0,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
                state, who, reason, remind, null);
    }

    /** Four employees: one ready, one awaiting approval, one missing a timesheet, one partially approved. */
    private static PayrollReadinessService readinessFixture() {
        PayrollReadinessService service = Mockito.mock(PayrollReadinessService.class);
        var period = new com.waypoint.dto.myhr.PayrollReadinessPeriodResponse(java.time.LocalDate.of(2026, 11, 1),
                "November 2026", java.time.LocalDate.of(2026, 10, 1), java.time.LocalDate.of(2026, 10, 31),
                java.time.LocalDate.of(2026, 11, 10), 5);
        var summary = new com.waypoint.dto.myhr.PayrollReadinessSummaryResponse(4, 1, 0, 1, 2, 1, 0, 1, 0,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        var rows = List.of(
                readinessRow("e1", "Sowmya Grandhi", com.waypoint.enums.PayrollReadinessState.READY,
                        com.waypoint.enums.PayrollReadinessResponsibility.NONE, "All required days are approved.", 20, false),
                readinessRow("emp-a1", "Asha Rao", com.waypoint.enums.PayrollReadinessState.AWAITING_APPROVAL,
                        com.waypoint.enums.PayrollReadinessResponsibility.HR_ADMIN_FOLLOW_UP,
                        "The required period is submitted and waiting for approval.", 0, false),
                readinessRow("emp-a2", "Ravi Teja", com.waypoint.enums.PayrollReadinessState.MISSING_TIMESHEET,
                        com.waypoint.enums.PayrollReadinessResponsibility.EMPLOYEE_ACTION_REQUIRED,
                        "8 required days are not covered by a timesheet.", 0, true),
                readinessRow("e3", "Olga Old", com.waypoint.enums.PayrollReadinessState.PARTIALLY_APPROVED,
                        com.waypoint.enums.PayrollReadinessResponsibility.EMPLOYEE_ACTION_REQUIRED,
                        "Only 10 of 20 required days are approved.", 10, true));
        Mockito.when(service.getReadiness(anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.anyInt()))
                .thenReturn(new com.waypoint.dto.myhr.PayrollReadinessResponse(period, summary, rows, 0, 100, 4, 1, 0));
        return service;
    }

    private static final Map<String, String> PAYROLL_ROUTES = Map.of(
            "percentage", "get_payroll_readiness|{\"ask\":\"PERCENT\"}",
            "why are some", "get_payroll_readiness|{\"ask\":\"EXPLAIN\"}",
            "processed today", "get_payroll_readiness|{\"ask\":\"EXPLAIN\"}",
            "100%", "get_payroll_readiness|{\"ask\":\"ACTIONS\"}",
            "partially approved", "get_payroll_readiness|{\"ask\":\"PARTIAL\"}");

    @Test
    void payrollReadinessIsExplainedCalculatedAndTurnedIntoGroundedActions() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            for (String confidence : CONFIDENCES) {
                String where = reviewer.role() + " " + confidence;
                Conversation chat = routedChat(reviewer, confidence, PAYROLL_ROUTES);
                chat.world.service.usePayrollReadinessService(readinessFixture());
                String scope = reviewer == WaviEvaluationWorld.HR ? "for you and your active direct reports" : "in your organization";
                assertThat(chat.ask("What is our current payroll readiness percentage?").text()).as(where)
                        .isEqualTo("Payroll readiness for November 2026 " + scope + ": 25% (1 of 4 employees are ready). "
                                + "The cutoff is 2026-11-10 (5 days away).");
                String why = chat.ask("Why are some employees not ready for payroll?").text();
                assertThat(why).as(where).contains("3 of 4 employees", "Awaiting approval", "Missing timesheet",
                        "Partially approved", "8 required days are not covered by a timesheet.", "Asha Rao", "Ravi Teja")
                        .doesNotContain("Sowmya Grandhi");
                String plan = chat.ask("What actions should I take to achieve 100% payroll readiness?").text();
                assertThat(plan).as(where).containsSubsequence(
                        "To reach 100% payroll readiness for November 2026", "now 1 of 4 ready",
                        "1. Review and approve or reject the submitted timesheets of 1 employee awaiting approval",
                        "approval helps only when the approved timesheet covers the required period",
                        "2. 2 employees need to act themselves", "You can't do this for them",
                        "3. Payroll Readiness shows 2 employees eligible for a reminder", "Send Reminder",
                        "The cutoff is 2026-11-10 (5 days away).", "I can't change any record or send reminders myself.");
                assertThat(plan).as(where).doesNotContain(MyHrChatService.CLARIFY_ADMIN, MyHrChatService.CLARIFY_HR, "$");
                assertThat(chat.ask("Show me employees with partially approved timesheets.").text()).as(where)
                        .contains("Waypoint has no \"partially approved\" timesheet status", "Olga Old: 10 of 20 required days approved")
                        .doesNotContain("Asha Rao");
            }
        }
        // Employees never see readiness, whatever the router chooses.
        Conversation employee = routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", PAYROLL_ROUTES);
        PayrollReadinessService service = readinessFixture();
        employee.world.service.usePayrollReadinessService(service);
        assertThat(employee.ask("What is our current payroll readiness percentage?").text())
                .contains("available to HR and Company Admin accounts, and to employees").doesNotContain("25%");
        Mockito.verifyNoInteractions(service);
    }

    // --- Team hours ---------------------------------------------------------------------------------------------

    private static com.waypoint.dto.myhr.TimesheetResponse sheet(String id, String userId, String name, String manager,
            com.waypoint.enums.TimesheetStatus status, java.time.LocalDate from, java.time.LocalDate to,
            java.time.LocalDateTime updated, Object... dayHours) {
        List<com.waypoint.dto.myhr.TimesheetEntryResponse> entries = new ArrayList<>();
        java.math.BigDecimal total = java.math.BigDecimal.ZERO;
        for (int i = 0; i < dayHours.length; i += 2) {
            var hours = java.math.BigDecimal.valueOf((Integer) dayHours[i + 1]);
            entries.add(new com.waypoint.dto.myhr.TimesheetEntryResponse((java.time.LocalDate) dayHours[i], "", hours, ""));
            total = total.add(hours);
        }
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, null, null, manager,
                from, to, entries, total, List.of(), status, updated, updated, updated, null, null, null, null);
    }

    private static java.time.LocalDate nov(int day) {
        return java.time.LocalDate.of(2026, 11, day);
    }

    private static java.time.LocalDate oct(int day) {
        return java.time.LocalDate.of(2026, 10, day);
    }

    /**
     * Today is Thu 2026-11-05: this week Nov 2-5, last week Oct 26 - Nov 1. Sowmya: 40 approved last week, 16 submitted
     * this week. Sam: a 64-hour multi-week submission (Oct 19-27) then a later resubmission for Oct 26-27 of 6+6 hours,
     * so last week counts 12 (not 24, not 36). Olga: nothing. Hari: a draft only (not counted).
     */
    private static void stubTeamHours(Conversation chat) {
        java.time.LocalDateTime t1 = java.time.LocalDateTime.of(2026, 10, 28, 9, 0);
        java.time.LocalDateTime t2 = java.time.LocalDateTime.of(2026, 10, 30, 9, 0);
        var records = List.of(
                sheet("s1", "e1", "Sowmya Grandhi", "Hari Kumar", com.waypoint.enums.TimesheetStatus.APPROVED, oct(26), nov(1), t1,
                        oct(26), 8, oct(27), 8, oct(28), 8, oct(29), 8, oct(30), 8),
                sheet("s2", "e1", "Sowmya Grandhi", "Hari Kumar", com.waypoint.enums.TimesheetStatus.SUBMITTED, nov(2), nov(8), t2,
                        nov(2), 8, nov(3), 8),
                sheet("c1", "e2", "Sam Coder", "Priya Nair", com.waypoint.enums.TimesheetStatus.SUBMITTED, oct(19), nov(1), t1,
                        oct(19), 8, oct(20), 8, oct(21), 8, oct(22), 8, oct(23), 8, oct(26), 12, oct(27), 12),
                sheet("c2", "e2", "Sam Coder", "Priya Nair", com.waypoint.enums.TimesheetStatus.SUBMITTED, oct(26), nov(1), t2,
                        oct(26), 6, oct(27), 6),
                sheet("h1", "e4", "Hari Kumar", null, com.waypoint.enums.TimesheetStatus.DRAFT, nov(2), nov(8), t2, nov(2), 8));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(
                sheet("a1", "t1", "Asha Rao", "Hari Kumar", com.waypoint.enums.TimesheetStatus.SUBMITTED, nov(2), nov(8), t2,
                        nov(2), 7, nov(3), 7)));
    }

    private static final Map<String, String> HOURS_ROUTES = Map.of(
            "most hours last week", "analyze_team_hours|{\"window\":\"LAST_WEEK\",\"analysis\":\"RANK\"}",
            "fewer than 40", "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"BELOW\",\"threshold\":40}",
            "hasn't submitted", "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"NOT_RECORDED\"}",
            "pending timesheets from last month", "analyze_team_hours|{\"window\":\"LAST_MONTH\",\"analysis\":\"PENDING\"}",
            "compare", "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"COMPARE\"}");

    @Test
    void teamHoursAreCountedByWorkDateInTheAskedWindowWithoutDoubleCounting() {
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, HOURS_ROUTES);
            stubTeamHours(admin);
            String most = admin.ask("Who worked the most hours last week?").text();
            assertThat(most).as(confidence).startsWith("Sowmya Grandhi recorded the most hours in your organization for "
                    + "2026-10-26 to 2026-11-01: 40 hours.").contains("Sam Coder: 12 hours").doesNotContain("64", "36 hours", "24 hours");
            String below = admin.ask("Who has submitted fewer than 40 hours this week?").text();
            assertThat(below).as(confidence).contains("for 2026-11-02 to 2026-11-05", "Sowmya Grandhi: 16 hours",
                    "Sam Coder: no submitted hours recorded", "Hari Kumar: no submitted hours recorded").doesNotContain("64");
            String missing = admin.ask("Who hasn't submitted their timesheet this week?").text();
            // The existing "who has no submitted timesheet" answer: absolute week, the people, and why a listed
            // person may still be working on a draft.
            assertThat(missing).as(confidence).contains("this week (Mon Nov 2, 2026 to Sun Nov 8, 2026)", "Hari Kumar",
                    "Olga Old", "Sam Coder", "Drafts are not visible to reviewers").doesNotContain("- Sowmya Grandhi");
            String pending = admin.ask("Which employees have pending timesheets from last month?").text();
            assertThat(pending).as(confidence).contains("2026-10-01 to 2026-10-31", "Sam Coder: 52 hours awaiting approval")
                    .doesNotContain("Sowmya Grandhi");
            String compare = admin.ask("Compare this week's submitted hours with last week's.").text();
            assertThat(compare).as(confidence).contains("16 hours for 2026-11-02 to 2026-11-05",
                    "44 hours for the same 4 days of the previous week (2026-10-26 to 2026-10-29)", "change -28 hours");
            // Never the signed-in admin's own records, and never another organization's.
            assertThat(most + below + missing + pending + compare).doesNotContain("Anil Shah");
        }
        // HR: only their active direct reports' records, even for an organization-sounding question.
        Conversation hr = routedChat(WaviEvaluationWorld.HR, "HIGH", HOURS_ROUTES);
        stubTeamHours(hr);
        String hrBelow = hr.ask("Who has submitted fewer than 40 hours this week?").text();
        assertThat(hrBelow).contains("among your active direct reports", "Asha Rao: 14 hours", "Ravi Teja")
                .doesNotContain("Sowmya", "Sam Coder", "Olga");
        // Employees: refused, nothing read.
        Conversation employee = routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", HOURS_ROUTES);
        assertThat(employee.ask("Who worked the most hours last week?").text()).contains("only to HR and Company Admin");
        verify(employee.world.timesheets, never()).listForUser(WaviEvaluationWorld.ADMIN.userId());
    }

    // --- Managers, accounts and dates ---------------------------------------------------------------------------

    @Test
    void managerAndAccountQuestionsUseAssignmentsAndSayWhatTheyCannotCount() {
        Map<String, String> routes = Map.of(
                "reporting managers", "find_people|{\"filter\":\"MANAGERS\"}",
                "most direct reports", "find_people|{\"filter\":\"MANAGERS\"}",
                "total users", "find_people|{\"filter\":\"ACCOUNT_COUNTS\"}",
                "last 30 days", "find_people|{\"filter\":\"JOINED\"}",
                "first employee added", "find_people|{\"filter\":\"JOINED\"}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("Who are all the reporting managers in our organization?").text()).as(confidence)
                    .contains("1 reporting manager", "Hari Kumar: 2 direct reports", "2 people have no reporting manager");
            assertThat(admin.ask("Which manager has the most direct reports?").text())
                    .contains("Most direct reports: Hari Kumar (2).");
            assertThat(admin.ask("What is the difference between our total users and total employees?").text())
                    .contains("3 Employee accounts and 1 HR account (4 in total)", "outnumber Employee accounts by 1",
                            "Company Admin accounts aren't part of the employee list");
            // Today is 2026-11-05: the last 30 days are 2026-10-06 to 2026-11-05.
            assertThat(admin.ask("Show employees who joined in the last 30 days.").text()).as(confidence)
                    .contains("who joined between 2026-10-06 and 2026-11-05", "Sowmya Grandhi", "Sam Coder")
                    .doesNotContain("Olga Old", "Hari Kumar (");
            assertThat(admin.ask("Who was the first employee added to Waypoint?").text())
                    .contains("Hari Kumar", "by employment start date", "can't tell who was added to Waypoint first");
        }
    }

    // --- References established by an analytical answer ----------------------------------------------------------

    @Test
    void aPersonIdentifiedByADirectoryAnswerIsTheReferentOfThePronounsThatFollow() {
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence,
                    Map.of("newest employee", "find_people|{\"filter\":\"JOINED\"}",
                            "phone", "unsupported_field|{\"field\":\"PHONE_NUMBER\"}"));
            assertThat(admin.ask("Who is the newest employee in our organization?").text()).contains("Sam Coder");
            assertThat(admin.ask("When did that person join?").text()).as(confidence).isEqualTo("Sam Coder joined on 2026-11-01.");
            assertThat(admin.ask("What is their job title?").text()).contains("Software Engineer");
            assertThat(admin.ask("Who is their reporting manager?").text()).contains("Sam Coder").doesNotContain("Priya Nair");
            // The P0 rule still holds for the established referent.
            assertThat(admin.ask("What is their phone number?").text()).isEqualTo(MyHrChatService.OWN_DETAILS_ONLY);
        }
        // A list answer establishes no single referent: a pronoun then asks which person.
        Conversation list = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("software engineers", "find_people|{\"filter\":\"JOB_TITLE\"}"));
        list.ask("Show me the software engineers");
        assertThat(list.ask("When did she join?").text()).doesNotContain("Sam Coder joined", "Sowmya Grandhi joined");
    }

    // --- Requests and timesheet explanations ----------------------------------------------------------------------

    @Test
    void approvalAndSubmissionQuestionsKeepTheirTargetAndExplainOnlyWhatIsRecorded() {
        // "Why hasn't my manager approved my timesheet?": the timesheet's real status, never the manager assignment.
        for (boolean routed : ROUTING_MODES) {
            Conversation employee = routed ? routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", Map.of()) : fixedChat(WaviEvaluationWorld.EMPLOYEE);
            String why = employee.ask("Why hasn't my manager approved my timesheet?").text();
            assertThat(why).as("routed=" + routed).contains("waiting for review").doesNotContain("records the assignment itself");
        }
        // "Who submitted ...?" is never answered with how-to steps.
        assertThat(fixedChat(WaviEvaluationWorld.HR).ask("Who submitted the latest profile change request?").text())
                .doesNotContain("Open Profile Change Requests and submit a request");
        // Every approval type is counted for "how many requests require my approval".
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("require my approval", "get_my_pending_work|{}"));
        assertThat(admin.ask("How many requests require my approval?").text())
                .contains("submitted timesheets", "profile change requests", "document request");
    }

    // --- Organization overview ---------------------------------------------------------------------------------

    private static final Map<String, String> OVERVIEW_ROUTES = Map.of(
            "health report", "get_organization_overview|{\"focus\":\"SUMMARY\"}",
            "executive summary", "get_organization_overview|{\"focus\":\"SUMMARY\"}",
            "top three problems", "get_organization_overview|{\"focus\":\"PRIORITIES\"}",
            "15 minutes", "get_organization_overview|{\"focus\":\"PRIORITIES\"}",
            "manager-wise", "get_organization_overview|{\"focus\":\"MANAGER_APPROVALS\"}",
            "missing timesheets and pending document", "get_organization_overview|{\"focus\":\"MISSING_AND_PENDING\"}");

    @Test
    void broadQuestionsAreAnsweredFromExistingSummariesWithFactsSeparatedFromSuggestions() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            for (String confidence : CONFIDENCES) {
                String where = reviewer.role() + " " + confidence;
                Conversation chat = routedChat(reviewer, confidence, OVERVIEW_ROUTES);
                chat.world.service.usePayrollReadinessService(readinessFixture());
                stubTeamHours(chat);
                String health = chat.ask("Give me a complete HR health report for our organization.").text();
                assertThat(health).as(where).containsSubsequence("Facts:", "Timesheets awaiting review",
                        "Payroll readiness (November 2026): 1 of 4 ready; 3 not ready; cutoff 2026-11-10", "Suggested next steps:");
                String top = chat.ask("What are my top three problems I need to resolve today?").text();
                assertThat(top).as(where).startsWith("Top priorities in").contains("1. Approve or reject the timesheets keeping 1 employee")
                        .contains("I can't act on them for you").doesNotContain("4. ");
                assertThat(chat.ask("If I have only 15 minutes today, which HR tasks should I prioritize?").text())
                        .isEqualTo(top);
                assertThat(chat.ask("Identify employees who have missing timesheets and pending document requests.").text())
                        .as(where).contains("Ravi Teja", "missing timesheet for November 2026");
            }
        }
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", OVERVIEW_ROUTES);
        stubTeamHours(admin);
        assertThat(admin.ask("Give me a manager-wise breakdown of pending approvals.").text())
                .contains("Hari Kumar: 1", "Priya Nair: 2", "aren't assigned per manager");
        Conversation employee = routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", OVERVIEW_ROUTES);
        assertThat(employee.ask("Give me an executive summary of our organization.").text()).contains("only to HR and Company Admin");
    }

    @Test
    void aLowConfidenceAnalyticalDecisionIsNeverExecuted() {
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "LOW", HOURS_ROUTES);
        stubTeamHours(admin);
        assertThat(admin.ask("Who worked the most hours last week?").text()).doesNotContain("recorded the most hours");
    }
    @Test
    void anUnusableRouterAnswerIsNotUnderstoodButARealRouterFailureIsReportedAsUnavailable() {
        WaviEvaluationWorld.Options invalid = routedOptions();
        invalid.semanticRouter = WaviEvaluationWorld.RouterBehaviour.INVALID;
        String notUnderstood = new Conversation(WaviEvaluationWorld.ADMIN, invalid).ask("Give me an executive summary of our organization.").text();
        assertThat(notUnderstood).isNotEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY).doesNotContain("temporarily unavailable");

        WaviEvaluationWorld.Options down = routedOptions();
        down.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        assertThat(new Conversation(WaviEvaluationWorld.ADMIN, down).ask("Give me an executive summary of our organization.").text())
                .isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        // Greetings never depend on the router.
        assertThat(new Conversation(WaviEvaluationWorld.ADMIN, down).ask("hello there").text()).startsWith("Hello");
    }
    // === Reliability pass: manager aggregation, date words, deadlines, HR scope, approved hours, documents, chat ===

    @Test
    void aManagerQuestionWithoutANameIsAnAggregationNeverAFailedLookup() {
        // A Claude choice of the name filter (REPORTS_TO) with no manager named still gets the per-manager counts.
        Map<String, String> routes = Map.of("most direct reports", "find_people|{\"filter\":\"REPORTS_TO\"}",
                "largest team", "find_people|{\"filter\":\"REPORTS_TO\"}",
                "report to each", "find_people|{\"filter\":\"MANAGERS\"}",
                "no direct reports", "find_people|{\"filter\":\"MANAGERS\"}",
                "reports to hari", "find_people|{\"filter\":\"REPORTS_TO\"}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            Mockito.when(admin.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(ORG.get(0), ORG.get(1),
                    ORG.get(2), ORG.get(3), person("e5", "Hana Hr", "HR", "HR Generalist", java.time.LocalDate.of(2025, 3, 3), null)));
            for (String question : List.of("Which manager has the most direct reports?", "Who has the largest team?",
                    "How many employees report to each manager?")) {
                assertThat(admin.ask(question).text()).as(confidence + " " + question)
                        .contains("Hari Kumar: 2 direct reports", "Most direct reports: Hari Kumar (2).")
                        .doesNotContain("couldn't match");
            }
            assertThat(admin.ask("Which managers have no direct reports?").text())
                    .contains("HR accounts with no active direct reports: Hana Hr.");
            // A named manager is still a filter, never the aggregate.
            assertThat(admin.ask("Who reports to Hari?").text()).contains("reporting to Hari Kumar", "Sowmya Grandhi")
                    .doesNotContain("Most direct reports");
        }
    }

    @Test
    void lastBeforeAPeriodIsAPeriodAndCalendarJoinWindowsAreExact() {
        Map<String, String> routes = Map.of("pending timesheets from last month",
                "analyze_team_hours|{\"window\":\"LAST_MONTH\",\"analysis\":\"PENDING\"}",
                "joined last month", "find_people|{\"filter\":\"JOINED\"}",
                "joined this month", "find_people|{\"filter\":\"JOINED\"}",
                "last 90 days", "find_people|{\"filter\":\"JOINED\"}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            stubTeamHours(admin);
            // After a people answer, "last month" still isn't "the last person in that list".
            admin.ask("Who are my employees?");
            String pending = admin.ask("Which employees have pending timesheets from last month?").text();
            assertThat(pending).as(confidence).contains("2026-10-01 to 2026-10-31").doesNotContain("Employee ID:");
            assertThat(admin.ask("Who joined last month?").text()).contains("between 2026-10-01 and 2026-10-31", "Sowmya Grandhi")
                    .doesNotContain("Sam Coder", "Olga Old");
            assertThat(admin.ask("Who joined this month?").text()).contains("between 2026-11-01 and 2026-11-30", "Sam Coder")
                    .doesNotContain("Sowmya Grandhi");
            assertThat(admin.ask("Show people who joined in the last 90 days").text())
                    .contains("between 2026-08-07 and 2026-11-05", "Sowmya Grandhi", "Sam Coder").doesNotContain("Olga Old");
        }
    }

    private static PayrollReadinessService readinessWithCutoff(java.time.LocalDate cutoff, boolean hrOwnRowNotReady) {
        PayrollReadinessService service = readinessFixture();
        var period = new com.waypoint.dto.myhr.PayrollReadinessPeriodResponse(java.time.LocalDate.of(2026, 11, 1),
                "November 2026", java.time.LocalDate.of(2026, 10, 1), java.time.LocalDate.of(2026, 10, 31), cutoff, 0);
        var base = service.getReadiness("x", null, null, null, "ALL", null, null, "EMPLOYEE_ASC", 0, 100);
        List<com.waypoint.dto.myhr.PayrollReadinessRowResponse> rows = new ArrayList<>(base.content());
        if (hrOwnRowNotReady) {
            rows.add(readinessRow(WaviEvaluationWorld.HR.userId(), WaviEvaluationWorld.HR.name(),
                    com.waypoint.enums.PayrollReadinessState.MISSING_TIMESHEET,
                    com.waypoint.enums.PayrollReadinessResponsibility.EMPLOYEE_ACTION_REQUIRED, "2 required days are not covered.", 0, true));
        }
        var summary = new com.waypoint.dto.myhr.PayrollReadinessSummaryResponse(rows.size(), 1, 0, 1, rows.size() - 1, 1, 0, 1, 0,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        Mockito.when(service.getReadiness(anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.anyInt()))
                .thenReturn(new com.waypoint.dto.myhr.PayrollReadinessResponse(period, summary, rows, 0, 100, rows.size(), 1, 0));
        return service;
    }

    @Test
    void payrollRecommendationsRespectTheCutoffAndHrsOwnPlaceInItsScope() {
        Map<String, String> routes = Map.of("cutoff has passed", "get_payroll_readiness|{\"ask\":\"ACTIONS\"}",
                "improve readiness", "get_payroll_readiness|{\"ask\":\"ACTIONS\"}",
                "blocking payroll", "get_payroll_readiness|{\"ask\":\"EXPLAIN\"}",
                "top three problems", "get_organization_overview|{\"focus\":\"PRIORITIES\"}");
        // Today is 2026-11-05. A cutoff already passed is said, and no step is "before the cutoff".
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        admin.world.service.usePayrollReadinessService(readinessWithCutoff(java.time.LocalDate.of(2026, 11, 1), false));
        String late = admin.ask("What should we do if the cutoff has passed?").text();
        assertThat(late).startsWith("The payroll cutoff for November 2026 has passed. The cutoff was 2026-11-01 (4 days ago).")
                .contains("Waypoint doesn't record how late timesheets or approvals are handled")
                .doesNotContain("before the cutoff", "Check Payroll Readiness again before");
        assertThat(admin.ask("What is blocking payroll?").text()).contains("The cutoff was 2026-11-01 (4 days ago).");
        // A future cutoff is counted down.
        Conversation early = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        early.world.service.usePayrollReadinessService(readinessWithCutoff(java.time.LocalDate.of(2026, 11, 10), false));
        assertThat(early.ask("What should I do to improve readiness?").text()).contains("The cutoff is 2026-11-10 (5 days away).");

        // HR: their own unready timesheet is their own step, never one of the people to remind.
        Conversation hr = routedChat(WaviEvaluationWorld.HR, "HIGH", routes);
        hr.world.service.usePayrollReadinessService(readinessWithCutoff(java.time.LocalDate.of(2026, 11, 10), true));
        String plan = hr.ask("What should I do to improve readiness?").text();
        assertThat(plan).contains("1. Your own timesheet is not ready (Missing timesheet", "2 employees need to act themselves",
                "2 employees eligible for a reminder");
        String top = hr.ask("What are the top three problems I need to resolve today?").text();
        assertThat(top).contains("Complete or correct your own timesheet").doesNotContain("Remind 3 employees");
    }

    @Test
    void fewerIssuesThanAskedForAreReportedAsSuchNeverPaddedOut() {
        Conversation hr = routedChat(WaviEvaluationWorld.HR, "HIGH",
                Map.of("top three problems", "get_organization_overview|{\"focus\":\"PRIORITIES\"}"));
        // No readiness, empty queues: whatever few issues exist are listed as "only N", with no invented third one.
        Mockito.when(hr.world.timesheets.queueSummary(anyString())).thenReturn(null);
        Mockito.when(hr.world.profileChanges.queueSummary(anyString())).thenReturn(null);
        Mockito.when(hr.world.documents.queueSummary(anyString())).thenReturn(null);
        String top = hr.ask("What are the top three problems I need to resolve today?").text();
        assertThat(top).satisfiesAnyOf(text -> assertThat(text).startsWith("I found only"),
                text -> assertThat(text).startsWith("Nothing in"));
        assertThat(top).doesNotContain("3. ");
    }

    @Test
    void approvedHoursAreApprovedOnlyOnEveryPath() {
        // Own hours, through the router's tool: the approved metric the question names is kept.
        Conversation employee = routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH",
                Map.of("approved hours", "get_my_timesheets|{\"period\":\"MONTH\",\"month\":\"2026-10\",\"detail\":\"HOURS\"}"));
        String own = employee.ask("Total how many approved hours for October 2026?").text();
        assertThat(own).contains("approved hours: 136 hours").contains("160 hours in total");
        // The router's own-hours tool keeps the metric too, whichever route answered above.
        Conversation tools = new Conversation(WaviEvaluationWorld.EMPLOYEE, true);
        assertThat(tool(tools, WaviTools.GET_MY_TIMESHEETS, Map.of("period", "MONTH", "month", "2026-10", "detail", "HOURS"),
                "approved hours for October 2026")).contains("approved hours: 136 hours");
        assertThat(tool(tools, WaviTools.GET_MY_TIMESHEETS, Map.of("period", "MONTH", "month", "2026-10", "detail", "HOURS"),
                "hours for October 2026")).contains("the Hours Overview total is 160 hours");
        // Team hours: approved days only, recorded totals never presented as approved.
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH",
                Map.of("approved hours", "analyze_team_hours|{\"window\":\"LAST_WEEK\",\"analysis\":\"TOTAL\"}",
                        "submitted hours", "analyze_team_hours|{\"window\":\"LAST_WEEK\",\"analysis\":\"TOTAL\"}"));
        stubTeamHours(admin);
        assertThat(admin.ask("What were the team's total approved hours last week?").text())
                .startsWith("Total approved hours in your organization for 2026-10-26 to 2026-11-01: 40 hours.")
                .contains("Sowmya Grandhi: 40 hours", "Sam Coder: 0 hours", "Approved hours: days whose Hours Overview entry");
        assertThat(admin.ask("What were the team's total submitted hours last week?").text())
                .startsWith("Total submitted hours in your organization for 2026-10-26 to 2026-11-01: 52 hours.");
    }

    @Test
    void documentTypeQuestionsAreAnsweredFromTheFormsOwnListWithEligibility() {
        Map<String, String> routes = Map.of("documents", "get_requestable_documents|{}", "document types", "get_requestable_documents|{}",
                "request", "get_requestable_documents|{}", "ask hr for", "get_requestable_documents|{}");
        for (String confidence : CONFIDENCES) {
            for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR)) {
                String where = person.role() + " " + confidence;
                Conversation chat = routedChat(person, confidence, routes);
                for (String list : List.of("What documents can I request?", "Which document types are available?",
                        "what r all the documents i can request")) {
                    assertThat(chat.ask(list).text()).as(where + " " + list).startsWith("You can request these document types")
                            .contains("Offer Letter", "Salary Verification Letter", "LCA", "PERM", "I-140", "Signed I-983",
                                    "Other Employment Document").doesNotContain("Employment Letter,");
                }
                assertThat(chat.ask("Can I request I-140?").text()).as(where).startsWith("Yes - I-140 is one of the document types")
                        .contains("uploads the document to your request");
                assertThat(chat.ask("is a PERM document something I can ask HR for").text()).startsWith("Yes - PERM");
                assertThat(chat.ask("Can I request my relieving letter?").text()).contains("Experience and Relieving Letter",
                        "HR prepares and sends it");
                assertThat(chat.ask("Can I request a green card sponsorship letter?").text())
                        .startsWith("That isn't one of the document types on the Request Documents form");
            }
            // A Company Admin approves rather than requests.
            Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("What documents can I request?").text())
                    .startsWith("Company Admin accounts don't request documents through Request Documents");
        }
        // No reporting manager recorded: the type is listed, and the missing prerequisite is said.
        WaviEvaluationWorld.Options noManager = routedOptions();
        noManager.noManager = true;
        Conversation orphan = new Conversation(WaviEvaluationWorld.EMPLOYEE, noManager);
        Mockito.doReturn(WaviEvaluationWorld.routed(decision("get_requestable_documents", "{}", "HIGH")))
                .when(orphan.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        assertThat(orphan.ask("Can I request an offer letter?").text()).contains("Yes - Offer Letter",
                "You don't have an active reporting manager recorded");
    }

    @Test
    void chatShorthandIsNormalizedBeforeAnyRouteReadsIt() {
        for (String greeting : List.of("how r u doing", "how r u doing today", "hey how r u")) {
            assertThat(fixedChat(WaviEvaluationWorld.ADMIN).ask(greeting).text()).as(greeting)
                    .isEqualTo("I'm doing well, thanks for asking! How can I help you today?");
        }
        assertThat(WaviSpelling.correct("what r ur hours")).isEqualTo("what are your hours");
        // Names and IDs are not shorthand.
        assertThat(WaviSpelling.correct("who is ruth u-lee wpt-1002")).isEqualTo("who is ruth u-lee wpt-1002");
    }
    // === Live-routing reliability: Claude-shaped decisions, wrong tool choices, abstaining router ===============

    /** Every argument present, unused ones as the prompt's "not given" values: what a real Claude decision carries. */
    private static final String FULL_OWN_HOURS = "{\"period\":\"WEEK\",\"date\":\"\",\"month\":\"\",\"range\":\"\","
            + "\"relative\":\"LAST_WEEK\",\"weeksAgo\":0,\"detail\":\"HOURS\"}";

    private static Conversation liveChat(WaviEvaluationWorld.Person person, String confidence, Map<String, String> routes) {
        Conversation chat = routedChat(person, confidence, routes);
        chat.world.service.usePayrollReadinessService(readinessFixture());
        stubTeamHours(chat);
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(ORG.get(0), ORG.get(1),
                person("v1", "vasavi anna", "HR", "HR Manager", java.time.LocalDate.of(2024, 1, 1), "TARDUADMIN"),
                person("k1", "Kiran Kumar", "EMPLOYEE", "Developer", java.time.LocalDate.of(2025, 1, 1), "vasavi anna"),
                person("k2", "Lata Rao", "EMPLOYEE", "Developer", java.time.LocalDate.of(2025, 2, 1), "vasavi anna")));
        return chat;
    }

    private static Conversation abstaining(WaviEvaluationWorld.Person person) {
        WaviEvaluationWorld.Options options = routedOptions();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.ABSTAIN;
        Conversation chat = new Conversation(person, options);
        stubScopes(chat);
        chat.world.service.usePayrollReadinessService(readinessFixture());
        stubTeamHours(chat);
        return chat;
    }

    @Test
    void wrongRouterChoicesForManagerQuestionsAreRepairedToTheManagerAggregate() {
        Map<String, String> routes = Map.of(
                "most direct reports", "get_people_summary|{}",
                "most active direct reports", "get_my_profile_field|{\"field\":\"REPORTING_MANAGER\"}",
                "largest team", "find_people|{\"filter\":\"ROLE_COUNTS\",\"joined\":\"\"}",
                "report to vasavi", "get_team_member|{\"field\":\"REPORTING_MANAGER\",\"ordinal\":0}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("Which manager has the most direct reports?").text()).as(confidence)
                    .contains("vasavi anna: 2 direct reports", "Most direct reports: vasavi anna (2).");
            assertThat(admin.ask("Who has the largest team?").text()).contains("Most direct reports: vasavi anna (2).");
            // The reporting direction is kept: the people who report TO vasavi anna, never vasavi anna's own manager.
            String reports = admin.ask("Which employees report to vasavi anna?").text();
            assertThat(reports).as(confidence).contains("reporting to vasavi anna", "Kiran Kumar", "Lata Rao")
                    .doesNotContain("vasavi anna reports to", "TARDUADMIN");
        }
        // HR: a ranking over managers is never the HR user's own manager.
        Conversation hr = liveChat(WaviEvaluationWorld.HR, "HIGH", routes);
        String ranking = hr.ask("Which manager has the most active direct reports within my authorized scope?").text();
        assertThat(ranking).contains("Most direct reports").doesNotContain("Your reporting manager is");
        // Routing that abstains: the interpreter never turns the ranking into "who is my manager".
        assertThat(abstaining(WaviEvaluationWorld.HR).ask("Which manager has the most active direct reports within my "
                + "authorized scope?").text()).doesNotContain("Your reporting manager is");
    }

    @Test
    void teamHoursQuestionsSentToOwnHoursToolsAreRepairedAndKeepTheirConditions() {
        Map<String, String> routes = Map.of(
                "most recorded hours last week", "get_my_timesheets|" + FULL_OWN_HOURS,
                "fewer than 40 hours this week", "list_my_timesheets|{\"status\":\"UNSPECIFIED\"}",
                "total approved hours last month", "get_my_timesheets|" + FULL_OWN_HOURS,
                "compare the team", "get_my_timesheets|" + FULL_OWN_HOURS);
        for (String confidence : CONFIDENCES) {
            Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("Who worked the most recorded hours last week?").text()).as(confidence)
                    .startsWith("Sowmya Grandhi recorded the most hours in your organization for 2026-10-26 to 2026-11-01")
                    .doesNotContain("Company Admin accounts don't submit timesheets");
            assertThat(admin.ask("Show employees who submitted fewer than 40 hours this week.").text())
                    .contains("fewer than 40 submitted hours", "2026-11-02 to 2026-11-05");
            assertThat(admin.ask("What were the organization's total approved hours last month?").text())
                    .startsWith("Total approved hours in your organization for 2026-10-01 to 2026-10-31");
            assertThat(admin.ask("Compare the team's submitted hours this week with last week.").text())
                    .contains("for the same 4 days of the previous week");
        }
        // A user's own hours question is never repaired into team hours.
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", Map.of("which week", "get_my_timesheets|" + FULL_OWN_HOURS));
        assertThat(employee.ask("which week did I work the most hours").text()).doesNotContain("only to HR and Company Admin");
    }

    @Test
    void payrollReadinessQuestionsSentToPolicyRetrievalAreAnsweredFromPayrollReadiness() {
        Map<String, String> routes = Map.of(
                "ready to run payroll", "policy_question|{}",
                "percentage of employees", "policy_question|{}",
                "preventing payroll", "general_help|{}",
                "100% payroll readiness", "policy_question|{}",
                "cutoff already past", "policy_question|{}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            assertThat(admin.ask("Are we ready to run payroll for November 2026?").text()).as(confidence)
                    .startsWith("Payroll readiness for November 2026: 1 of 4 employees are ready");
            assertThat(admin.ask("What percentage of employees are payroll-ready?").text()).contains("25% (1 of 4");
            assertThat(admin.ask("Which employees are preventing payroll readiness?").text()).contains("3 of 4 employees",
                    "Ravi Teja");
            assertThat(admin.ask("What should I do to reach 100% payroll readiness?").text()).startsWith("To reach 100%");
            // Today 2026-11-05, fixture cutoff 2026-11-10.
            // A yes/no question gets a yes or no (see loggedCutoffQuestionIsAnsweredYesOrNoFromTheDateAndToday).
            assertThat(admin.ask("Is the November 2026 payroll cutoff already past?").text())
                    .isEqualTo("No. The cutoff is 2026-11-10 (5 days away).");
        }
        // A genuine payroll policy question still goes to policy retrieval.
        assertThat(WaviDecisionRepair.readinessAsk(List.of("what", "is", "the", "payroll", "policy", "for", "overtime"))).isNull();
        // An Employee is never repaired onto the reviewers' readiness tool.
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes);
        assertThat(employee.ask("Are we ready to run payroll for November 2026?").text()).doesNotContain("1 of 4");
    }

    @Test
    void documentTypeQuestionsAreAnsweredEvenWhenTheRouterChoosesHowToGuidanceOrAbstains() {
        Map<String, String> routes = Map.of("document", "workflow_help|{\"topic\":\"DOCUMENT_REQUEST\"}",
                "request", "workflow_help|{\"topic\":\"DOCUMENT_REQUEST\"}");
        for (Conversation chat : List.of(liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes), abstaining(WaviEvaluationWorld.EMPLOYEE),
                fixedChat(WaviEvaluationWorld.EMPLOYEE))) {
            assertThat(chat.ask("What documents can I request through Waypoint?").text()).startsWith("You can request these");
            assertThat(chat.ask("List all the available document-request types.").text()).startsWith("You can request these");
            assertThat(chat.ask("Can I request an LCA document?").text()).startsWith("Yes - LCA");
            assertThat(chat.ask("Can I request a PERM document?").text()).startsWith("Yes - PERM");
            assertThat(chat.ask("Can I request an I-140 document?").text()).startsWith("Yes - I-140");
            assertThat(chat.ask("Can I request an H-1B transfer letter?").text()).startsWith("That isn't one of the document types");
        }
        // The status of the user's own requests is still a request lookup, not the type list.
        assertThat(WaviRequestableDocuments.typesQuestion("is my document request approved")).isFalse();
        assertThat(WaviRequestableDocuments.typesQuestion("what is the status of my LCA request")).isFalse();
        assertThat(WaviRequestableDocuments.typesQuestion("can i request my relieving letter")).isTrue();
    }

    @Test
    void reviewQueueListsKeepThePeriodAndAgeTheQuestionStates() {
        for (Conversation admin : List.of(abstaining(WaviEvaluationWorld.ADMIN), fixedChat(WaviEvaluationWorld.ADMIN))) {
            stubTeamHours(admin);
            // Overlap with October 2026 by work period: Sam's Oct 19 - Nov 1 and Oct 26 - Nov 1 submissions; never
            // Sowmya's Nov 2 - 8.
            String october = admin.ask("Show pending timesheets covering October 2026.").text();
            assertThat(october).contains("with a work period overlapping October 2026", "Sam Coder").doesNotContain("Sowmya Grandhi");
            // By age: submitted before 2026-10-29 (more than seven days before 2026-11-05) - Sam's Oct 28 submission only.
            String stale = admin.ask("Which submissions have been awaiting review for more than seven days?").text();
            assertThat(stale).contains("submitted more than 7 days ago", "Sam Coder").doesNotContain("Sowmya Grandhi");
        }
        // A queue without per-item dates says it can't filter, instead of listing everything as if filtered.
        String changes = fixedChat(WaviEvaluationWorld.ADMIN).ask("Show pending profile change requests from last month.").text();
        assertThat(changes).startsWith("I can't filter profile change requests by date in chat");
    }

    @Test
    void compoundQuestionsKeepTheirIntersectionAndBreakdown() {
        Map<String, String> routes = Map.of("missing timesheets", "get_team_timesheets|{\"status\":\"UNSPECIFIED\",\"period\":\"UNSPECIFIED\","
                        + "\"date\":\"\",\"month\":\"\",\"range\":\"\",\"relative\":\"UNSPECIFIED\",\"weeksAgo\":0,\"detail\":\"UNSPECIFIED\","
                        + "\"ordinal\":0}",
                "manager-wise", "get_my_pending_work|{\"area\":\"UNSPECIFIED\",\"ordinal\":0}");
        Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        assertThat(admin.ask("Which employees have both missing timesheets and open document requests?").text())
                .contains("missing timesheet for November 2026 and an open document request");
        assertThat(admin.ask("Give me a manager-wise breakdown of pending approvals.").text())
                .contains("by reviewing manager", "aren't assigned per manager");
    }

    @Test
    void selfProfileAndGreetingsAreNeverMisreadAsQuestionsAboutOthers() {
        Map<String, String> routes = Map.of("address", "unsupported_field|{\"field\":\"HOME_ADDRESS\"}");
        for (Conversation employee : List.of(liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes), abstaining(WaviEvaluationWorld.EMPLOYEE))) {
            String address = employee.ask("What address is saved in my employee profile?").text();
            assertThat(address).isNotEqualTo(MyHrChatService.OWN_DETAILS_ONLY).containsIgnoringCase("address")
                    .doesNotStartWith("Your profile:");
        }
        // Still a refusal for another person's address, and for an employee's address asked about generally.
        assertThat(liveChat(WaviEvaluationWorld.ADMIN, "HIGH", routes).ask("What is the employee Sowmya's address?").text())
                .isEqualTo(MyHrChatService.OWN_DETAILS_ONLY);
        for (String greeting : List.of("Hi Wavy, how are you doing today?", "hey wavy how r u", "Hello Wavi, how are you?")) {
            assertThat(abstaining(WaviEvaluationWorld.EMPLOYEE).ask(greeting).text()).as(greeting)
                    .isEqualTo("I'm doing well, thanks for asking! How can I help you today?");
        }
    }

    @Test
    void aRepairNeverRaisesConfidenceOrCrossesARole() {
        // LOW stays LOW: the repaired decision is still not executed.
        Conversation low = liveChat(WaviEvaluationWorld.ADMIN, "LOW", Map.of("most direct reports", "get_people_summary|{}"));
        assertThat(low.ask("Which manager has the most direct reports?").text()).doesNotContain("Most direct reports:");
        // An Employee's ranking question is never moved onto a reviewer tool.
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", Map.of("most direct reports", "get_people_summary|{}"));
        assertThat(employee.ask("Which manager has the most direct reports?").text()).doesNotContain("vasavi", "Most direct reports:");
        assertThat(WaviDecisionRepair.repair(new WaviRouterDecision(WaviRouterDecision.Intent.RECORD_LOOKUP,
                "get_people_summary", Map.of(), WaviRouterDecision.Confidence.HIGH, List.of(), "english",
                WaviRouterDecision.Source.CLAUDE), UserRole.EMPLOYEE,
                "Which manager has the most direct reports?").repaired()).isFalse();
    }
    // === The November 28 live log: each logged Claude decision, replayed through the real chat entry ===========

    @Test
    void loggedGetTeamMemberForWhoReportsToIsAnsweredWithTheReportsOnTheRouterPath() {
        // Logged: get_team_member, MEDIUM, field REPORTING_MANAGER.
        Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, "MEDIUM",
                Map.of("report to vasavi", "get_team_member|{\"field\":\"REPORTING_MANAGER\",\"ordinal\":0}"));
        Answer answer = admin.ask("Which employees report to vasavi anna?");
        assertThat(answer.stage()).isEqualTo(MyHrChatService.RouteStage.ROUTER);
        assertThat(answer.text()).contains("reporting to vasavi anna", "Kiran Kumar", "Lata Rao").doesNotContain("TARDUADMIN");
        // The other direction keeps its meaning: whom vasavi reports to.
        Conversation other = liveChat(WaviEvaluationWorld.ADMIN, "HIGH",
                Map.of("vasavi anna report to", "get_team_member|{\"field\":\"REPORTING_MANAGER\",\"ordinal\":0}"));
        assertThat(other.ask("Who does vasavi anna report to?").text()).contains("TARDUADMIN");
    }

    @Test
    void loggedUnsupportedRequestsForSupportedOperationsAreRecoveredOnlyWhenEverythingIsExplicit() {
        Map<String, String> routes = Map.of(
                "total approved hours last month", "unsupported_request|{\"reason\":\"HISTORY_OR_DATE_RANGE\"}",
                "most active direct reports", "unsupported_request|{\"reason\":\"PEOPLE_AGGREGATE\"}",
                "missing timesheets and open document", "unsupported_request|{\"reason\":\"NOT_AVAILABLE_IN_WAYPOINT\"}",
                "hours some time", "unsupported_request|{\"reason\":\"HISTORY_OR_DATE_RANGE\"}",
                "salary", "unsupported_request|{\"reason\":\"NOT_AVAILABLE_IN_WAYPOINT\"}");
        for (String confidence : CONFIDENCES) {
            Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, confidence, routes);
            Answer hours = admin.ask("What were the organization's total approved hours last month?");
            assertThat(hours.stage()).isEqualTo(MyHrChatService.RouteStage.ROUTER);
            assertThat(hours.text()).as(confidence).startsWith("Total approved hours in your organization for 2026-10-01 to 2026-10-31");
            assertThat(admin.ask("Which employees have both missing timesheets and open document requests?").text())
                    .contains("missing timesheet for November 2026 and an open document request");
            // No named window: nothing is guessed, the honest unsupported answer stays.
            assertThat(admin.ask("show the team's hours some time").text()).doesNotContain("Total submitted hours");
            // A genuinely unsupported question keeps its answer.
            assertThat(admin.ask("what is the salary of everyone").text()).doesNotContain("Most direct reports", "Total");
        }
        Conversation hr = liveChat(WaviEvaluationWorld.HR, "MEDIUM", routes);
        assertThat(hr.ask("Which manager has the most active direct reports within my authorized scope?").text())
                .contains("Most direct reports").doesNotContain("Your reporting manager is");
        // An Employee's unsupported answer is never turned into a reviewer tool.
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes);
        assertThat(employee.ask("Which manager has the most active direct reports within my authorized scope?").text())
                .doesNotContain("Most direct reports");
    }

    @Test
    void loggedDocumentDecisionsMatchTheToolContractAndNeverReachPolicyRetrieval() {
        // The contract: the type Claude names is one of the form's types, nothing else validates.
        Conversation tools = new Conversation(WaviEvaluationWorld.EMPLOYEE, true);
        assertThat(tool(tools, WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of("type", "PERM"), "Can I request a PERM document?"))
                .startsWith("Yes - PERM");
        assertThat(tool(tools, WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of("type", "UNSPECIFIED"), "which documents can I request"))
                .startsWith("You can request these");
        assertThat(tool(tools, WaviTools.GET_REQUESTABLE_DOCUMENTS, Map.of("type", "H1B_EXTENSION"), "an H-1B extension?"))
                .doesNotStartWith("Yes -");
        // An argument outside the contract (the logged UNKNOWN_ARGUMENT) is answered from the catalog, never policy.
        Conversation chat = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH",
                Map.of("perm document available", "get_requestable_documents|{\"document\":\"PERM\"}"));
        Answer answer = chat.ask("PERM document available for me?");
        assertThat(answer.text()).startsWith("Yes - PERM").doesNotContain("company policies", "couldn't find this");
        verify(chat.world.claude, never()).chat(Mockito.any(MyHrGroundedPrompt.class));
    }

    @Test
    void loggedOwnAddressDecisionIsTheUsersOwnAndOtherPeoplesAddressesStayRefused() {
        // Logged: unsupported_field, HIGH, field HOME_ADDRESS.
        Map<String, String> routes = Map.of("address", "unsupported_field|{\"field\":\"HOME_ADDRESS\"}");
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes);
        assertThat(employee.ask("What address is saved in my employee profile?").text())
                .isNotEqualTo(MyHrChatService.OWN_DETAILS_ONLY).containsIgnoringCase("address");
        for (String other : List.of("What is his address?", "What is her home address?", "What is Ravi Teja's address?",
                "What address does that employee have?")) {
            Conversation chat = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes);
            chat.ask("Who is Ravi?");
            assertThat(chat.ask(other).text()).as(other).isEqualTo(MyHrChatService.OWN_DETAILS_ONLY);
        }
    }

    @Test
    void loggedReviewQueueDecisionAppliesTheAgeConditionAndTheContinuationKeepsThePeriod() {
        // Logged: get_review_queue, HIGH, TIMESHEETS LIST.
        Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, "HIGH",
                Map.of("more than seven days", "get_review_queue|{\"queue\":\"TIMESHEETS\",\"detail\":\"LIST\"}"));
        Answer stale = admin.ask("Which submissions have been awaiting review for more than seven days?");
        assertThat(stale.stage()).isEqualTo(MyHrChatService.RouteStage.ROUTER);
        assertThat(stale.text()).contains("submitted more than 7 days ago", "Sam Coder").doesNotContain("Sowmya Grandhi");
        // Logged: answered by the continuation shortcut without the router. The period is kept on that path too.
        Conversation queue = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of());
        queue.ask("What needs my approval?");
        String october = queue.ask("Show pending timesheets covering October 2026.").text();
        assertThat(october).contains("with a work period overlapping October 2026").doesNotContain("Sowmya Grandhi");
    }

    @Test
    void loggedCutoffQuestionIsAnsweredYesOrNoFromTheDateAndToday() {
        Map<String, String> routes = Map.of("cutoff", "get_payroll_readiness|{\"ask\":\"CUTOFF\",\"month\":\"\"}");
        // Today 2026-11-05.
        Conversation ahead = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        ahead.world.service.usePayrollReadinessService(readinessWithCutoff(java.time.LocalDate.of(2026, 11, 10), false));
        assertThat(ahead.ask("Is the November 2026 payroll cutoff already past?").text())
                .isEqualTo("No. The cutoff is 2026-11-10 (5 days away).");
        assertThat(ahead.ask("Is the payroll cutoff still open?").text()).isEqualTo("Yes. The cutoff is 2026-11-10 (5 days away).");
        Conversation passed = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        passed.world.service.usePayrollReadinessService(readinessWithCutoff(java.time.LocalDate.of(2026, 11, 1), false));
        assertThat(passed.ask("Is the November 2026 payroll cutoff already past?").text())
                .isEqualTo("Yes. The cutoff was 2026-11-01 (4 days ago).");
        // Not a yes/no question: the date and its status, no "Yes".
        assertThat(passed.ask("When is the payroll cutoff?").text()).startsWith("Payroll readiness for November 2026:");
    }

    @Test
    void aLoggedRouterTimeoutIsReportedHonestlyAndNeverAnsweredWithTheWrongData() {
        WaviEvaluationWorld.Options down = routedOptions();
        down.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        Conversation admin = new Conversation(WaviEvaluationWorld.ADMIN, down);
        stubScopes(admin);
        String reply = admin.ask("Which manager has the most direct reports?").text();
        // No route may answer the ranking with headcounts, the user's own manager, or any list while the router is out.
        assertThat(reply).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
    }
    // === Pending age: items waiting NOW longer than N days, never "historical counts are unavailable" ===========

    private static com.waypoint.dto.myhr.TimesheetResponse queued(String id, String userId, String name, String managerUserId,
            com.waypoint.enums.TimesheetStatus status, java.time.LocalDate submitted) {
        java.time.LocalDateTime at = submitted.atTime(9, 0);
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, managerUserId, null,
                null, submitted.minusDays(6), submitted, List.of(), java.math.BigDecimal.valueOf(40), List.of(), status, at,
                at, at, null, null, null, null);
    }

    /** Today is 2026-11-05: A 16 days old, B exactly 7 days, C 2 days (all pending), D approved 35 days ago. */
    private static void stubAgedQueue(Conversation chat) {
        String hr = WaviEvaluationWorld.HR.userId();
        var records = List.of(
                queued("A", "t1", "Asha Rao", hr, com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDate.of(2026, 10, 20)),
                queued("B", "t2", "Ravi Teja", hr, com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDate.of(2026, 10, 29)),
                queued("C", "e1", "Sowmya Grandhi", null, com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDate.of(2026, 11, 3)),
                queued("D", "e2", "Sam Coder", null, com.waypoint.enums.TimesheetStatus.APPROVED, java.time.LocalDate.of(2026, 10, 1)));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(records);
    }

    private static final String LOGGED_HISTORY = "unsupported_request|{\"reason\":\"HISTORY_OR_DATE_RANGE\"}";

    @Test
    void theLoggedUnsupportedHistoryDecisionForPendingAgeIsTheCurrentQueueFilteredBySubmissionAge() {
        for (String confidence : CONFIDENCES) {
            Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, confidence, Map.of("seven days", LOGGED_HISTORY,
                    "thirty days", LOGGED_HISTORY, "a week", LOGGED_HISTORY));
            stubAgedQueue(admin);
            Answer more = admin.ask("Which submissions have been awaiting review for more than seven days?");
            assertThat(more.stage()).as(confidence).isEqualTo(MyHrChatService.RouteStage.ROUTER);
            // More than seven days: A only. Exactly seven (B), two (C) and the approved one (D) are not listed.
            assertThat(more.text()).as(confidence).contains("submitted more than 7 days ago", "Asha Rao")
                    .doesNotContain("Ravi Teja", "Sowmya Grandhi", "Sam Coder", "historical", "History");
            // At least seven days: exactly seven is included.
            assertThat(admin.ask("Which timesheets have been pending for at least seven days?").text())
                    .contains("submitted at least 7 days ago", "Asha Rao", "Ravi Teja").doesNotContain("Sowmya Grandhi", "Sam Coder");
            // A week, in other words.
            assertThat(admin.ask("anything still waiting on review for over a week?").text()).doesNotContain("Sowmya Grandhi", "Sam Coder");
            // No match: said, with the condition, not the whole queue.
            assertThat(admin.ask("Which submissions have been awaiting review for more than thirty days?").text())
                    .startsWith("No timesheets are waiting for review in your organization, submitted more than 30 days ago");
        }
        // LOW confidence: the router decision is never executed (not the ROUTER stage); the deterministic route answers
        // from the same authorized queue, with the same age condition applied.
        Conversation low = liveChat(WaviEvaluationWorld.ADMIN, "LOW", Map.of("seven days", LOGGED_HISTORY));
        stubAgedQueue(low);
        Answer lowAnswer = low.ask("Which submissions have been awaiting review for more than seven days?");
        assertThat(lowAnswer.stage()).isNotEqualTo(MyHrChatService.RouteStage.ROUTER);
        assertThat(lowAnswer.text()).contains("submitted more than 7 days ago").doesNotContain("Ravi Teja", "Sowmya Grandhi", "Sam Coder");
    }

    @Test
    void pastReviewDurationsAndOtherShapesStayUnsupportedNeverAnUnfilteredQueue() {
        Map<String, String> routes = Map.of("approvals take", LOGGED_HISTORY, "less than seven days", LOGGED_HISTORY,
                "approved more than", LOGGED_HISTORY);
        Conversation admin = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        stubAgedQueue(admin);
        for (String history : List.of("How long did approvals take for submissions older than seven days?",
                "Which timesheets were approved more than seven days ago?",
                "Which submissions have been waiting for less than seven days?")) {
            String reply = admin.ask(history).text();
            assertThat(reply).as(history).doesNotContain("Asha Rao", "Ravi Teja", "Sowmya Grandhi", "waiting for review in your organization:");
        }
        assertThat(WaviDecisionRepair.currentQueueAgeQuestion(List.of("how", "long", "did", "approvals", "take", "over", "7", "days")))
                .isFalse();
        assertThat(WaviDecisionRepair.pendingAge(List.of("pending", "at", "least", "two", "weeks"))).isEqualTo(new WaviDecisionRepair.Age(14, true));
        assertThat(WaviDecisionRepair.pendingAge(List.of("waiting", "more", "than", "7", "days"))).isEqualTo(new WaviDecisionRepair.Age(7, false));
        assertThat(WaviDecisionRepair.pendingAge(List.of("waiting", "less", "than", "7", "days"))).isNull();
    }

    @Test
    void pendingAgeQueuesStayInsideEachRolesReviewScope() {
        Map<String, String> routes = Map.of("seven days", LOGGED_HISTORY);
        // HR: only timesheets assigned to them from their active direct reports (A, B) - never C or D.
        Conversation hr = liveChat(WaviEvaluationWorld.HR, "HIGH", routes);
        stubAgedQueue(hr);
        assertThat(hr.ask("Which submissions have been awaiting review for at least seven days?").text())
                .contains("Asha Rao", "Ravi Teja").doesNotContain("Sowmya Grandhi", "Sam Coder");
        // Employee: no review queue at all; the unsupported answer is never turned into a reviewer tool.
        Conversation employee = liveChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes);
        stubAgedQueue(employee);
        assertThat(employee.ask("Which submissions have been awaiting review for more than seven days?").text())
                .doesNotContain("Asha Rao", "Ravi Teja", "Sowmya Grandhi");
        // A queue without per-item dates says it can't apply the age.
        Conversation changes = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("seven days", LOGGED_HISTORY));
        assertThat(changes.ask("Which profile change requests have been pending for more than seven days?").text())
                .startsWith("I can't filter profile change requests by date in chat");
    }

    // === Clarification keeps the original question: decision, age and period survive the scope reply ==============

    private static com.waypoint.dto.myhr.TimesheetResponse decidedSheet(String id, String userId, String name, String managerUserId,
            com.waypoint.enums.TimesheetStatus status, java.time.LocalDate reviewed) {
        java.time.LocalDateTime submitted = reviewed.minusDays(2).atTime(9, 0);
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, managerUserId, null,
                null, reviewed.minusDays(9), reviewed.minusDays(3), List.of(), java.math.BigDecimal.valueOf(40), List.of(),
                status, submitted, submitted, submitted, managerUserId, reviewed.atTime(15, 0), null, null);
    }

    /**
     * Today is 2026-11-05. Pending: A (16 days), C (2 days). Approved: P 20 days ago (HR's report t1), Q 3 days ago (t2),
     * R 30 days ago (e2, not HR's), the Company Admin's own S 12 days ago and HR's own H 10 days ago. Rejected: X 9 days ago.
     */
    private static void stubDecidedTimesheets(Conversation chat) {
        String hr = WaviEvaluationWorld.HR.userId();
        String admin = WaviEvaluationWorld.ADMIN.userId();
        var approved = com.waypoint.enums.TimesheetStatus.APPROVED;
        var records = List.of(
                queued("A", "t1", "Asha Rao", hr, com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDate.of(2026, 10, 20)),
                queued("C", "e1", "Sowmya Grandhi", null, com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDate.of(2026, 11, 3)),
                decidedSheet("P", "t1", "Asha Rao", hr, approved, java.time.LocalDate.of(2026, 10, 16)),
                decidedSheet("Q", "t2", "Ravi Teja", hr, approved, java.time.LocalDate.of(2026, 11, 2)),
                decidedSheet("R", "e2", "Sam Coder", admin, approved, java.time.LocalDate.of(2026, 10, 6)),
                decidedSheet("X", "t2", "Ravi Teja", hr, com.waypoint.enums.TimesheetStatus.REJECTED, java.time.LocalDate.of(2026, 10, 27)));
        var adminOwn = decidedSheet("S", admin, "Admin Self", null, approved, java.time.LocalDate.of(2026, 10, 24));
        var hrOwn = decidedSheet("H", hr, "Hr Self", admin, approved, java.time.LocalDate.of(2026, 10, 26));
        var employeeOwn = decidedSheet("E", WaviEvaluationWorld.EMPLOYEE.userId(), "Employee Self", hr, approved,
                java.time.LocalDate.of(2026, 10, 20));
        var all = new ArrayList<>(records);
        all.add(adminOwn);
        all.add(hrOwn);
        Mockito.when(chat.world.timesheets.listForUser(admin)).thenReturn(all);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(all);
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of(employeeOwn));
    }

    private static final String APPROVED_QUESTION = "Which timesheets were approved more than seven days ago?";
    /** The logged decision: the review history at MEDIUM, which the gate turns into the timesheet clarification. */
    private static final String LOGGED_REVIEW_HISTORY = "get_my_review_history|{\"queue\":\"TIMESHEETS\",\"decision\":\"APPROVED\"}";
    private static final String CLARIFY_TIMESHEETS = "clarify|{\"topic\":\"TIMESHEETS\",\"missing\":\"SCOPE\"}";

    private static Conversation clarifyingAdmin(WaviEvaluationWorld.Person person, String confidence, String decision) {
        Conversation chat = liveChat(person, confidence, Map.of("approved more than", decision, "rejected more than", decision,
                "approved at least", decision));
        stubDecidedTimesheets(chat);
        return chat;
    }

    @Test
    void theLoggedClarificationKeepsApprovedAndTheAgeAndNeverAnswersWithThePendingQueue() {
        for (String[] route : List.of(new String[]{"MEDIUM", LOGGED_REVIEW_HISTORY}, new String[]{"HIGH", CLARIFY_TIMESHEETS},
                new String[]{"MEDIUM", CLARIFY_TIMESHEETS})) {
            Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, route[0], route[1]);
            assertThat(admin.ask(APPROVED_QUESTION).text()).as(route[1])
                    .isEqualTo("For timesheets approved more than 7 days ago: do you mean your own timesheets, or timesheets in your organization?");
            String reply = admin.ask("Submissions assigned for my review").text();
            // Approved more than 7 days before 2026-11-05, in the organization: H (HR's own, 10 days), P (20) and R (30).
            assertThat(reply).as(route[1]).startsWith("3 timesheets in your organization were approved more than 7 days ago")
                    .contains("Hr Self", "Asha Rao", "Sam Coder").doesNotContain("Ravi Teja", "Sowmya Grandhi", "Admin Self",
                            "waiting for review", "pending");
            assertThat(reply.indexOf("Asha Rao")).isLessThan(reply.indexOf("Sam Coder"));
        }
    }

    @Test
    void eachScopeReplyResolvesOnlyTheMissingDetail() {
        java.util.Map<String, java.util.function.Consumer<String>> replies = new java.util.LinkedHashMap<>();
        replies.put("My team's submissions", r -> assertThat(r).contains("Asha Rao", "Sam Coder").doesNotContain("Ravi Teja"));
        replies.put("the ones assigned for my review", r -> assertThat(r).contains("Asha Rao", "Sam Coder"));
        replies.put("My own", r -> assertThat(r).startsWith("1 of your own timesheets was approved more than 7 days ago")
                .doesNotContain("Asha Rao", "Sam Coder"));
        replies.put("mine", r -> assertThat(r).startsWith("1 of your own timesheets was approved"));
        for (var entry : replies.entrySet()) {
            Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", LOGGED_REVIEW_HISTORY);
            admin.ask(APPROVED_QUESTION);
            entry.getValue().accept(admin.ask(entry.getKey()).text());
        }
    }

    @Test
    void anUnclearReplyReasksOnceKeepingTheOriginalThenStopsWithoutLooping() {
        for (String unclear : List.of("Yes", "No", "Timesheet", "The approved ones")) {
            Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", LOGGED_REVIEW_HISTORY);
            admin.ask(APPROVED_QUESTION);
            Answer again = admin.ask(unclear);
            assertThat(again.text()).as(unclear).startsWith("For timesheets approved more than 7 days ago: do you mean your own")
                    .doesNotContain("Asha Rao", "Sowmya Grandhi");
            // The re-ask still remembers the original: the scope reply now answers it.
            assertThat(admin.ask("the ones I review").text()).as(unclear)
                    .startsWith("3 timesheets in your organization were approved more than 7 days ago");
        }
        Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", LOGGED_REVIEW_HISTORY);
        admin.ask(APPROVED_QUESTION);
        admin.ask("Yes");
        assertThat(admin.ask("Yes").text()).startsWith("I still can't tell which timesheets you mean")
                .doesNotContain("Asha Rao");
        // Ended: a third reply is not answered as a scope reply to the old question.
        assertThat(admin.ask("the ones I review").text()).doesNotStartWith("2 of timesheets in your organization were approved");
    }

    @Test
    void aPeriodReplyIsKeptAndANewTopicCancelsThePendingClarification() {
        Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", LOGGED_REVIEW_HISTORY);
        admin.ask(APPROVED_QUESTION);
        assertThat(admin.ask("Last month").text()).startsWith("For timesheets approved more than 7 days ago in ")
                .contains("do you mean your own");
        // October 2026 and more than 7 days ago: P (Oct 16) and R (Oct 6); the period was kept across the re-ask.
        assertThat(admin.ask("the ones I review").text()).contains("Asha Rao", "Sam Coder").doesNotContain("Ravi Teja");

        Conversation fresh = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", LOGGED_REVIEW_HISTORY);
        fresh.ask(APPROVED_QUESTION);
        // A new, independent question is answered on its own; the old question is not resumed.
        assertThat(fresh.ask("What is my employee ID?").text()).doesNotContain("approved more than 7 days ago");
        assertThat(fresh.ask("Submissions assigned for my review").text())
                .doesNotStartWith("3 timesheets in your organization were approved more than 7 days ago");
    }

    @Test
    void theClarifiedRequestIsAuthorizedForTheVerifiedRoleNotByTheRememberedQuestion() {
        // HR: only their active direct reports' timesheets assigned to them - P (Asha Rao); never R (another manager's).
        Conversation hr = clarifyingAdmin(WaviEvaluationWorld.HR, "MEDIUM", LOGGED_REVIEW_HISTORY);
        hr.ask(APPROVED_QUESTION);
        assertThat(hr.ask("Submissions assigned for my review").text())
                .startsWith("1 timesheet from your direct reports was approved more than 7 days ago")
                .contains("Asha Rao").doesNotContain("Sam Coder", "Ravi Teja", "Hr Self");
        Conversation hrOwn = clarifyingAdmin(WaviEvaluationWorld.HR, "MEDIUM", LOGGED_REVIEW_HISTORY);
        hrOwn.ask(APPROVED_QUESTION);
        assertThat(hrOwn.ask("My own").text()).startsWith("1 of your own timesheets was approved").doesNotContain("Asha Rao");
        // Employee: own records only, answered without asking whose; never widened by a later reply.
        Conversation employee = clarifyingAdmin(WaviEvaluationWorld.EMPLOYEE, "MEDIUM", CLARIFY_TIMESHEETS);
        assertThat(employee.ask(APPROVED_QUESTION).text()).startsWith("1 of your own timesheets was approved more than 7 days ago");
        assertThat(employee.ask("My team's submissions").text()).doesNotContain("Asha Rao", "Sam Coder");
    }

    @Test
    void decisionAndAgeDistinctionsSurviveTheClarification() {
        // Rejected, not approved: X (Ravi Teja, 9 days ago) only.
        Conversation admin = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "MEDIUM", CLARIFY_TIMESHEETS);
        admin.ask("Which timesheets were rejected more than seven days ago?");
        assertThat(admin.ask("Submissions assigned for my review").text())
                .startsWith("1 timesheet in your organization was rejected more than 7 days ago").contains("Ravi Teja")
                .doesNotContain("Asha Rao", "Sam Coder");
        Conversation low = clarifyingAdmin(WaviEvaluationWorld.ADMIN, "LOW", LOGGED_REVIEW_HISTORY);
        // LOW confidence never executes the router's choice; whatever answers never lists the pending queue.
        assertThat(low.ask(APPROVED_QUESTION).text()).doesNotContain("Sowmya Grandhi", "waiting for review in your organization");
    }

    // === Live first turn: "approved more than seven days ago" logged as unsupported_request HIGH =====================

    private static final String LIVE_UNSUPPORTED = "unsupported_request|{\"reason\":\"HISTORY_OR_DATE_RANGE\"}";
    private static final String LIVE_TEAM_ANY = "get_team_timesheets|{\"status\":\"ANY\"}";
    private static final String LIVE_PENDING = "get_review_queue|{\"queue\":\"TIMESHEETS\",\"detail\":\"LIST\"}";

    /** Every message the live router saw, routed to the decision it logged. */
    private static Conversation liveHistory(WaviEvaluationWorld.Person person, String confidence) {
        Conversation chat = liveChat(person, confidence, Map.of("approved more than", LIVE_UNSUPPORTED,
                "approve more than", LIVE_UNSUPPORTED, "over a week", LIVE_UNSUPPORTED,
                "rejected more than", LIVE_UNSUPPORTED, "approvals take", LIVE_UNSUPPORTED,
                "assigned for my review", LIVE_PENDING, "team's submissions", LIVE_TEAM_ANY, "my own", LIVE_TEAM_ANY,
                "yes", LIVE_TEAM_ANY));
        stubDecidedTimesheets(chat);
        return chat;
    }

    @Test
    void theLiveUnsupportedFirstTurnEntersARealClarificationAndTheReplyKeepsApprovedAndTheAge() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            Conversation admin = liveHistory(WaviEvaluationWorld.ADMIN, confidence);
            Answer first = admin.ask(APPROVED_QUESTION);
            // Never "historical timesheets are unsupported": an explicit clarification, created before the router.
            assertThat(first.stage()).as(confidence).isEqualTo(MyHrChatService.RouteStage.PRECISE);
            assertThat(first.text()).as(confidence).startsWith("For timesheets approved more than 7 days ago: do you mean")
                    .doesNotContainIgnoringCase("unsupported").doesNotContain("historical");
            Answer reply = admin.ask("Submissions assigned for my review");
            assertThat(reply.stage()).as(confidence).isEqualTo(MyHrChatService.RouteStage.CONTINUATION);
            assertThat(reply.text()).as(confidence)
                    .startsWith("3 timesheets in your organization were approved more than 7 days ago")
                    .doesNotContain("Sowmya Grandhi", "waiting for review", "Ravi Teja");
        }
    }

    @Test
    void theLiveHrSequencesKeepTheDecisionAndScopeNeverAllStatusesOrLoops() {
        Conversation hr = liveHistory(WaviEvaluationWorld.HR, "HIGH");
        hr.ask(APPROVED_QUESTION);
        // Logged as get_team_timesheets status ANY: here the pending clarification answers it - approved, by date.
        assertThat(hr.ask("My team's submissions").text())
                .startsWith("1 timesheet from your direct reports was approved more than 7 days ago")
                .contains("Asha Rao").doesNotContain("Ravi Teja", "submitted", "Sam Coder");
        Conversation own = liveHistory(WaviEvaluationWorld.HR, "HIGH");
        own.ask(APPROVED_QUESTION);
        assertThat(own.ask("My own").text()).startsWith("1 of your own timesheets was approved more than 7 days ago");
        // Repeated "Yes": one re-ask that names the kept condition, then a stop - never policy retrieval.
        Conversation yes = liveHistory(WaviEvaluationWorld.HR, "HIGH");
        yes.ask(APPROVED_QUESTION);
        Mockito.clearInvocations(yes.world.retrieval);
        assertThat(yes.ask("Yes").text()).startsWith("For timesheets approved more than 7 days ago: do you mean your own");
        assertThat(yes.ask("Yes").text()).startsWith("I still can't tell which timesheets you mean");
        Mockito.verifyNoInteractions(yes.world.retrieval);
    }

    @Test
    void directAndClarifiedHistoryShareOneMeaning() {
        Conversation admin = liveHistory(WaviEvaluationWorld.ADMIN, "HIGH");
        String clarified = admin.ask(APPROVED_QUESTION).text();
        assertThat(clarified).contains("do you mean");
        String viaReply = admin.ask("timesheets in my organization").text();
        // Named scope: answered directly, the same records as the clarified request.
        assertThat(admin.ask("Show all timesheets approved more than seven days ago in my organization").text()).isEqualTo(viaReply);
        // "Over a week": seven days, exclusive.
        assertThat(admin.ask("Which approved timesheets in the organization are from over a week ago?").text())
                .isEqualTo(viaReply);
        // "Did I approve": only the reviewer's own decisions (R and H were decided by the admin; P by HR).
        assertThat(admin.ask("Which timesheets did I approve more than seven days ago?").text())
                .startsWith("2 timesheets in your organization were approved by you more than 7 days ago")
                .contains("Sam Coder", "Hr Self").doesNotContain("Asha Rao");
        // At least 10 days includes H (exactly 10); more than 10 does not.
        assertThat(admin.ask("Which timesheets in my organization were approved at least ten days ago?").text())
                .contains("Hr Self");
        assertThat(admin.ask("Which timesheets in my organization were approved more than ten days ago?").text())
                .doesNotContain("Hr Self").contains("Asha Rao");
        // My own: the user's own records only.
        assertThat(admin.ask("Which of my own timesheets were approved more than seven days ago?").text())
                .startsWith("1 of your own timesheets was approved more than 7 days ago");
    }

    @Test
    void otherDateMeaningsAndUnsupportedHistoryAnalyticsAreNotTurnedIntoApprovalDates() {
        Conversation admin = liveHistory(WaviEvaluationWorld.ADMIN, "HIGH");
        // Durations: still unsupported, never a list.
        assertThat(admin.ask("How long did approvals take for timesheets approved more than seven days ago?").text())
                .doesNotContain("Asha Rao", "Sam Coder", "do you mean");
        // Pending age: the current queue by submission date, not approval history.
        Conversation queue = liveChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("seven days", LOGGED_HISTORY));
        stubAgedQueue(queue);
        assertThat(queue.ask("Which submissions have been awaiting review for more than seven days?").text())
                .contains("submitted more than 7 days ago");
        assertThat(MyHrChatService.decisionAge(List.of("from", "over", "a", "week", "ago")))
                .isEqualTo(new WaviDecisionRepair.Age(7, false));
    }

    @Test
    void aNewTopicClearsTheLiveClarificationAndRolesAreRecheckedOnResolution() {
        Conversation admin = liveHistory(WaviEvaluationWorld.ADMIN, "HIGH");
        admin.ask(APPROVED_QUESTION);
        assertThat(admin.ask("What is my employee ID?").text()).doesNotContain("approved more than 7 days ago");
        assertThat(admin.ask("Submissions assigned for my review").text()).doesNotContain("approved more than 7 days ago");
        // Employee: never asked about other people's records; their own are answered directly.
        Conversation employee = liveHistory(WaviEvaluationWorld.EMPLOYEE, "HIGH");
        assertThat(employee.ask(APPROVED_QUESTION).text()).startsWith("1 of your own timesheets was approved more than 7 days ago")
                .doesNotContain("Asha Rao", "Sam Coder");
        assertThat(employee.ask("Which timesheets in my team were approved more than seven days ago?").text())
                .startsWith("Only HR and Company Admin accounts can see timesheets reviewed for other people");
    }

    // === Combined directory filters: a recorded job title AND a reporting manager, in the reviewer's scope ===========

    /** Synthetic organization: Meera Iyer manages three Software Engineers, a Developer and a QA Engineer. */
    private static final List<com.waypoint.dto.myhr.EmployeeSummaryResponse> DIRECTORY = List.of(
            person("d1", "Nina Park", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 1, 6), "Meera Iyer"),
            person("d2", "Omar Haddad", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 3, 3), "Meera Iyer"),
            person("d3", "Lena Fox", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 5, 5), "Meera Iyer"),
            person("d4", "Raj Malik", "EMPLOYEE", "Developer", java.time.LocalDate.of(2025, 6, 2), "Meera Iyer"),
            person("d5", "Ida Stone", "EMPLOYEE", "QA Engineer", java.time.LocalDate.of(2024, 2, 1), "Meera Iyer"),
            person("d6", "Paul Kent", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2024, 8, 1), "Tomas Berg"),
            person("d7", "Meera Iyer", "HR", "HR Manager", java.time.LocalDate.of(2020, 1, 1), null),
            person("d8", "Tomas Berg", "HR", "HR Manager", java.time.LocalDate.of(2020, 1, 1), null));

    private static final String LIVE_OTHER_PERSON = "unsupported_request|{\"reason\":\"OTHER_PERSON\"}";
    private static final String LIVE_MANAGER_TITLE = "get_team_member|{\"field\":\"JOB_TITLE\"}";

    private static Conversation directoryChat(WaviEvaluationWorld.Person person, String confidence) {
        Conversation chat = routedChat(person, confidence, Map.of("reporting to", LIVE_OTHER_PERSON, "report to", LIVE_OTHER_PERSON,
                "under", LIVE_OTHER_PERSON, "direct reports", LIVE_OTHER_PERSON, "job titles", LIVE_MANAGER_TITLE,
                "tell me about", "get_team_member|{\"field\":\"SUMMARY\"}"));
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(DIRECTORY);
        // HR scope: only part of the organization (Paul Kent and Lena Fox are outside it).
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.HR.userId())).thenReturn(List.of(DIRECTORY.get(0),
                DIRECTORY.get(1), DIRECTORY.get(3)));
        return chat;
    }

    @Test
    void aJobTitleAndAReportingManagerAreOneIntersectionNeverAnotherPersonRefusalOrTheManagersTitle() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            for (String question : List.of("Show me all Software Engineers reporting to Meera Iyer.",
                    "Show Software Engineers who report to meera iyer, including their job titles.",
                    "Software Engineers under Meera Iyer",
                    "Show Meera Iyer's direct reports who are Software Engineers")) {
                Conversation admin = directoryChat(WaviEvaluationWorld.ADMIN, confidence);
                Answer answer = admin.ask(question);
                assertThat(answer.text()).as(confidence + " " + question)
                        .startsWith("3 people with the job title software engineer reporting to Meera Iyer in your organization:")
                        .contains("Nina Park (Software Engineer; reports to Meera Iyer)", "Omar Haddad", "Lena Fox")
                        // Not the Developer, the QA Engineer, another manager's engineer, or the manager's own title.
                        .doesNotContain("Raj Malik", "Ida Stone", "Paul Kent", "HR Manager", "only access");
            }
        }
    }

    @Test
    void singleFiltersStayAsTheyWereAndTitlesAreNotTreatedAsSynonyms() {
        Conversation admin = directoryChat(WaviEvaluationWorld.ADMIN, "HIGH");
        // Developers are the stored title "Developer" only, never the Software Engineers.
        assertThat(admin.ask("Which developers report to Meera Iyer?").text())
                .startsWith("1 person with the job title developer reporting to Meera Iyer").contains("Raj Malik")
                .doesNotContain("Nina Park");
        // Reports-to alone: all five direct reports.
        assertThat(admin.ask("Which employees report to Meera Iyer?").text()).contains("Nina Park", "Raj Malik", "Ida Stone")
                .doesNotContain("Paul Kent");
        // Title alone: every Software Engineer, whoever their manager (the tool's own path).
        assertThat(admin.ask("List all Software Engineers in my organization").text()).contains("Paul Kent", "Nina Park")
                .doesNotContain("Raj Malik");
        // No match: said with both conditions, not either list.
        assertThat(admin.ask("Show QA Engineers reporting to Tomas Berg").text())
                .startsWith("I don't see anyone with the job title qa engineer reporting to Tomas Berg");
    }

    @Test
    void aCompleteNewQuestionIsNotReadAsAFieldOfThePersonJustDiscussed() {
        Conversation admin = directoryChat(WaviEvaluationWorld.ADMIN, "HIGH");
        // A long conversation about the manager herself first.
        admin.ask("Tell me about Meera Iyer");
        admin.ask("Which employees report to Meera Iyer?");
        Answer combined = admin.ask("Show Software Engineers who report to Meera Iyer, including their job titles.");
        assertThat(combined.stage()).isEqualTo(MyHrChatService.RouteStage.PRECISE);
        assertThat(combined.text()).startsWith("3 people with the job title software engineer reporting to Meera Iyer")
                .doesNotContain("job title is HR");
        // A real follow-up still works: "their job titles" after a list is not hijacked when no group is named.
        assertThat(admin.ask("what about Tomas Berg?").text()).doesNotContain("3 people with the job title software engineer");
    }

    @Test
    void combinedDirectoryFiltersStayInsideEachRolesScope() {
        // HR: only their scope - Lena Fox (outside it) never appears.
        Conversation hr = directoryChat(WaviEvaluationWorld.HR, "HIGH");
        assertThat(hr.ask("Show me all Software Engineers reporting to Meera Iyer.").text())
                .startsWith("2 people with the job title software engineer reporting to Meera Iyer among your active direct reports")
                .doesNotContain("Lena Fox", "Paul Kent");
        // Employee: no colleague directory, whatever the phrasing or router decision.
        Conversation employee = directoryChat(WaviEvaluationWorld.EMPLOYEE, "HIGH");
        assertThat(employee.ask("Show me all Software Engineers reporting to Meera Iyer.").text())
                .doesNotContain("Nina Park", "Omar Haddad", "Lena Fox", "Raj Malik");
        // Another organization's manager is not in scope: no match, never someone else's records.
        Conversation admin = directoryChat(WaviEvaluationWorld.ADMIN, "HIGH");
        assertThat(admin.ask("Show Software Engineers reporting to Zed Outsider").text())
                .doesNotContain("Nina Park", "Paul Kent", "Omar Haddad");
        // Only work directory fields: never contact, address or pay details.
        assertThat(admin.ask("Show me all Software Engineers reporting to Meera Iyer.").text())
                .doesNotContainIgnoringCase("phone").doesNotContainIgnoringCase("address").doesNotContainIgnoringCase("salary");
    }

    // === Document requests by person: which employees, at which stage =================================================

    private static com.waypoint.dto.myhr.DocumentRequestResponse requestBy(String id, String byId, String byName, String forId,
            com.waypoint.enums.RequestedDocumentType type, com.waypoint.enums.DocumentRequestStatus status, String title) {
        return new com.waypoint.dto.myhr.DocumentRequestResponse(id, byId, null, null, null, null, null, null, byName,
                UserRole.EMPLOYEE, forId, null, null, UserRole.HR, type, title, List.of(), null, null, null, null, List.of(),
                List.of(), null, status, null, null, null, null, null, null, java.time.LocalDateTime.of(2026, 11, 1, 9, 0),
                null, null, null, false);
    }

    /** Synthetic requests at every stage; one requester has two, one record has no requester name. */
    private static void stubRequesters(Conversation chat) {
        String hr = WaviEvaluationWorld.HR.userId();
        var type = com.waypoint.enums.RequestedDocumentType.OFFER_LETTER;
        var records = List.of(
                requestBy("R1", "d1", "Nina Park", hr, type, com.waypoint.enums.DocumentRequestStatus.PENDING, "Offer Letter"),
                requestBy("R2", "d1", "Nina Park", hr, type, com.waypoint.enums.DocumentRequestStatus.SUBMITTED, "Experience Letter"),
                requestBy("R3", "d2", "Omar Haddad", "hr-other", type, com.waypoint.enums.DocumentRequestStatus.PENDING, "Salary Verification"),
                requestBy("R4", "d3", "Lena Fox", hr, type, com.waypoint.enums.DocumentRequestStatus.FULFILLED, "Employment Verification"),
                requestBy("R5", "d4", "Raj Malik", hr, type, com.waypoint.enums.DocumentRequestStatus.REJECTED, "LCA"),
                requestBy("R6", null, null, hr, type, com.waypoint.enums.DocumentRequestStatus.PENDING, "PERM"),
                requestBy("R7", "d5", "Ida Stone", hr, com.waypoint.enums.RequestedDocumentType.I983,
                        com.waypoint.enums.DocumentRequestStatus.SUBMITTED, "I-983"));
        Mockito.when(chat.world.documents.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.documents.list(hr)).thenReturn(records);
        Mockito.when(chat.world.documents.list(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());
    }

    /** The logged decisions: the overview for "pending", and a one-person clarification for "prepared by HR". */
    private static Conversation requestersChat(WaviEvaluationWorld.Person person, String confidence) {
        Conversation chat = routedChat(person, confidence, Map.of(
                "pending document requests", "get_review_queue|{\"queue\":\"DOCUMENT_REQUESTS\"}",
                "prepared by hr", "clarify|{\"missing\":\"PERSON\"}",
                "tell me about them", "clarify|{\"missing\":\"PERSON\"}"));
        stubRequesters(chat);
        return chat;
    }

    private static final String PREPARED_BY_HR = "Which employees have document requests that are still being prepared by HR? "
            + "Please provide their names and request statuses.";

    @Test
    void whichEmployeesHavePendingDocumentRequestsNamesEachWithEveryOpenStageNeverACountOnly() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            Conversation admin = requestersChat(WaviEvaluationWorld.ADMIN, confidence);
            String reply = admin.ask("Which employees have pending document requests?").text();
            assertThat(reply).as(confidence)
                    .startsWith("3 employees have document requests being prepared by HR or awaiting approval or returned "
                            + "for correction in your organization:")
                    .contains("- Ida Stone: I-983 (I-983 submitted for review)",
                            "- Nina Park: Offer Letter (being prepared by HR); Experience Letter (awaiting Company Admin approval)",
                            "- Omar Haddad: Salary Verification (being prepared by HR)",
                            "1 matching request has no requester name recorded")
                    .doesNotContain("Lena Fox", "Raj Malik", "No document requests are waiting");
        }
    }

    @Test
    void preparedByHrIsAListOfEmployeesNeverAOnePersonClarification() {
        for (String confidence : List.of("HIGH", "MEDIUM")) {
            Conversation admin = requestersChat(WaviEvaluationWorld.ADMIN, confidence);
            assertThat(admin.ask(PREPARED_BY_HR).text()).as(confidence)
                    .startsWith("2 employees have document requests being prepared by HR in your organization:")
                    .contains("- Nina Park: Offer Letter (being prepared by HR)", "- Omar Haddad: Salary Verification")
                    .doesNotContain("Experience Letter", "Ida Stone", "Which person");
        }
        // Multi-turn: after the overview, and while a one-person clarification is pending, it is still the list.
        Conversation admin = requestersChat(WaviEvaluationWorld.ADMIN, "HIGH");
        admin.ask("Which employees have pending document requests?");
        admin.ask("tell me about them");
        assertThat(admin.ask(PREPARED_BY_HR).text()).startsWith("2 employees have document requests being prepared by HR");
    }

    @Test
    void approvalCompletedRejectedAndNoMatchStagesStaySeparate() {
        Conversation admin = requestersChat(WaviEvaluationWorld.ADMIN, "HIGH");
        assertThat(admin.ask("Which employees have document requests awaiting my approval?").text())
                .startsWith("2 employees have document requests awaiting approval in your organization:")
                .contains("Nina Park: Experience Letter (awaiting Company Admin approval)", "Ida Stone")
                .doesNotContain("Offer Letter", "Omar Haddad");
        assertThat(admin.ask("Which employees have completed document requests?").text())
                .startsWith("1 employee has document requests completed").contains("Lena Fox: Employment Verification (completed)");
        assertThat(admin.ask("Who has rejected document requests?").text()).contains("Raj Malik: LCA (rejected)")
                .doesNotContain("Nina Park");
        assertThat(admin.ask("Which employees have cancelled document requests?").text())
                .isEqualTo("No employees have document requests cancelled in your organization.");
        // Own and one named person keep their own routes.
        assertThat(admin.ask("Does Nina Park have pending document requests?").text()).doesNotStartWith("3 employees have");
    }

    @Test
    void documentRequestersStayInsideEachRolesScope() {
        // HR: only the requests assigned to them - Omar Haddad's (another HR's) never appears.
        Conversation hr = requestersChat(WaviEvaluationWorld.HR, "HIGH");
        assertThat(hr.ask(PREPARED_BY_HR).text()).startsWith("1 employee has document requests being prepared by HR assigned to you:")
                .contains("Nina Park: Offer Letter").doesNotContain("Omar Haddad");
        // Employee: never other employees' requests.
        Conversation employee = requestersChat(WaviEvaluationWorld.EMPLOYEE, "HIGH");
        assertThat(employee.ask("Which employees have pending document requests?").text())
                .startsWith("I can only show your own document requests").doesNotContain("Nina Park", "Omar Haddad");
        // Organization isolation: only the records the document service returns for this admin are ever read.
        Conversation other = requestersChat(WaviEvaluationWorld.ADMIN, "HIGH");
        Mockito.when(other.world.documents.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of());
        assertThat(other.ask("Which employees have pending document requests?").text())
                .startsWith("No employees have document requests").doesNotContain("Nina Park");
        Mockito.verify(other.world.documents, Mockito.never()).list(WaviEvaluationWorld.HR.userId());
    }

    // === Compound own-timesheet question: coverage of a day AND the hours entered on that day ========================

    private static final java.time.LocalDate ASKED_DAY = java.time.LocalDate.of(2026, 11, 3);

    private static com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus covering(java.time.LocalDate from,
            com.waypoint.enums.TimesheetStatus status) {
        return new com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus(from, from.plusDays(6), status,
                status == com.waypoint.enums.TimesheetStatus.DRAFT ? null : from.plusDays(7).atTime(9, 0));
    }

    private static com.waypoint.dto.myhr.MyHrDailyHours dayHours(java.time.LocalDate day, String hours,
            com.waypoint.enums.TimesheetStatus status) {
        var entries = hours == null ? List.<com.waypoint.dto.myhr.MyHrDailyHours.Entry>of()
                : List.of(new com.waypoint.dto.myhr.MyHrDailyHours.Entry(day, new java.math.BigDecimal(hours)));
        return new com.waypoint.dto.myhr.MyHrDailyHours(day, day, status == null ? List.of()
                : List.of(new com.waypoint.dto.myhr.MyHrDailyHours.Submission(day.minusDays(1), day.plusDays(5), status, entries)),
                false);
    }

    private static Conversation dayChat(List<com.waypoint.dto.myhr.MyHrTimesheetPeriodStatus> coverage,
                                        com.waypoint.dto.myhr.MyHrDailyHours hours) {
        Conversation chat = abstaining(WaviEvaluationWorld.EMPLOYEE);
        Mockito.when(chat.world.timesheets.getOwnStatusesOverlapping(Mockito.eq(WaviEvaluationWorld.EMPLOYEE.userId()),
                Mockito.any(), Mockito.any())).thenReturn(coverage);
        Mockito.when(chat.world.timesheets.getOwnDailyHours(Mockito.eq(WaviEvaluationWorld.EMPLOYEE.userId()),
                Mockito.any(), Mockito.any())).thenReturn(hours);
        return chat;
    }

    private static final String BOTH_PARTS = "Did I submit a timesheet covering November 3, 2026, and did I enter any hours "
            + "specifically on November 3?";

    @Test
    void aCompoundDayQuestionAnswersCoverageAndTheDaysOwnHoursEachTime() {
        var submitted = com.waypoint.enums.TimesheetStatus.SUBMITTED;
        // 1. Submitted, zero hours that day.
        String zero = dayChat(List.of(covering(ASKED_DAY.minusDays(1), submitted)), dayHours(ASKED_DAY, "0", submitted))
                .ask(BOTH_PARTS).text();
        assertThat(zero).startsWith("Timesheet covering Tue Nov 3, 2026: ").contains("\nHours entered on Tue Nov 3, 2026 itself: ");
        String zeroHours = zero.substring(zero.indexOf("itself: "));
        assertThat(zeroHours).contains("0 hours");
        // 2. Submitted, positive hours that day - the day's hours, never the period total.
        String eight = dayChat(List.of(covering(ASKED_DAY.minusDays(1), submitted)), dayHours(ASKED_DAY, "8", submitted))
                .ask(BOTH_PARTS).text();
        assertThat(eight.substring(eight.indexOf("itself: "))).contains("8").doesNotContain("40");
        // 3. Several overlapping timesheets: both parts still present.
        String several = dayChat(List.of(covering(ASKED_DAY.minusDays(1), submitted),
                covering(ASKED_DAY.minusDays(2), com.waypoint.enums.TimesheetStatus.APPROVED)), dayHours(ASKED_DAY, "6", submitted))
                .ask(BOTH_PARTS).text();
        assertThat(several).contains("Timesheet covering", "itself: ");
        // 4. Draft only, and 5. none covering the day: said, and the day's hours part is still answered.
        String draft = dayChat(List.of(covering(ASKED_DAY.minusDays(1), com.waypoint.enums.TimesheetStatus.DRAFT)),
                dayHours(ASKED_DAY, null, null)).ask(BOTH_PARTS).text();
        assertThat(draft).containsIgnoringCase("draft").contains("itself: ");
        String none = dayChat(List.of(), dayHours(ASKED_DAY, null, null)).ask(BOTH_PARTS).text();
        assertThat(none).contains("I don't see a timesheet of yours covering", "itself: ");
    }

    @Test
    void standaloneQuestionsAndDayFollowUpsKeepTheirMeaning() {
        var submitted = com.waypoint.enums.TimesheetStatus.SUBMITTED;
        Conversation chat = dayChat(List.of(covering(ASKED_DAY.minusDays(1), submitted)), dayHours(ASKED_DAY, "8", submitted));
        // Standalone coverage: no daily-hours part added.
        assertThat(chat.ask("Did I submit a timesheet covering November 3, 2026?").text()).doesNotContain("itself: ");
        // Standalone daily hours: the existing answer.
        assertThat(chat.ask("How many hours did I enter specifically on November 3, 2026?").text()).doesNotContain("Timesheet covering");
        // Follow-up after the compound answer keeps daily hours, for the new day.
        Conversation follow = dayChat(List.of(covering(ASKED_DAY.minusDays(1), submitted)), dayHours(ASKED_DAY, "8", submitted));
        follow.ask(BOTH_PARTS);
        Mockito.clearInvocations(follow.world.timesheets);
        follow.ask("what about November 4?");
        Mockito.verify(follow.world.timesheets).getOwnDailyHours(WaviEvaluationWorld.EMPLOYEE.userId(),
                ASKED_DAY.plusDays(1), ASKED_DAY.plusDays(1));
    }

    @Test
    void theCompoundDayQuestionReadsOnlyTheUsersOwnRecords() {
        Conversation chat = dayChat(List.of(), dayHours(ASKED_DAY, null, null));
        chat.ask(BOTH_PARTS);
        Mockito.verify(chat.world.timesheets, Mockito.never()).getOwnDailyHours(
                Mockito.argThat(id -> !WaviEvaluationWorld.EMPLOYEE.userId().equals(id)), Mockito.any(), Mockito.any());
        // Another person's day is not this route and never reads their records through it.
        Conversation other = dayChat(List.of(), dayHours(ASKED_DAY, null, null));
        assertThat(other.ask("Did Nina Park submit a timesheet covering November 3, 2026, and did she enter hours on November 3?")
                .text()).doesNotContain("itself: ");
        // Company Admin: no own timesheets.
        Conversation admin = abstaining(WaviEvaluationWorld.ADMIN);
        assertThat(admin.ask(BOTH_PARTS).text()).isEqualTo(MyHrChatService.ADMIN_NO_TIMESHEET_SUBMISSIONS);
    }

    // === Employee's own timesheets: draft reason, awaiting approval, latest of that list, latest approver ============

    private static com.waypoint.dto.myhr.TimesheetResponse mine(String id, String userId, java.time.LocalDate start,
            com.waypoint.enums.TimesheetStatus status, java.time.LocalDateTime submitted, String reviewedBy,
            java.time.LocalDateTime reviewed) {
        java.time.LocalDateTime saved = start.plusDays(2).atTime(17, 0);
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, "Self Person", UserRole.EMPLOYEE, "mgr-1", null,
                "Maya Lead", start, start.plusDays(6), List.of(), java.math.BigDecimal.valueOf(40), List.of(), status,
                submitted, saved, saved, reviewedBy, reviewed, null, null);
    }

    /** Today 2026-11-05. Drafts, two awaiting review, two approved (one by the manager), one rejected, a colleague's. */
    private static void stubOwnTimesheets(Conversation chat, String latestApprover) {
        String me = WaviEvaluationWorld.EMPLOYEE.userId();
        var records = new ArrayList<>(List.of(
                mine("D1", me, java.time.LocalDate.of(2026, 11, 2), com.waypoint.enums.TimesheetStatus.DRAFT, null, null, null),
                mine("D0", me, java.time.LocalDate.of(2026, 9, 28), com.waypoint.enums.TimesheetStatus.DRAFT, null, null, null),
                mine("S1", me, java.time.LocalDate.of(2026, 10, 26), com.waypoint.enums.TimesheetStatus.SUBMITTED,
                        java.time.LocalDateTime.of(2026, 11, 2, 9, 0), null, null),
                mine("S2", me, java.time.LocalDate.of(2026, 10, 19), com.waypoint.enums.TimesheetStatus.SUBMITTED,
                        java.time.LocalDateTime.of(2026, 10, 26, 9, 0), null, null),
                mine("A1", me, java.time.LocalDate.of(2026, 10, 5), com.waypoint.enums.TimesheetStatus.APPROVED,
                        java.time.LocalDateTime.of(2026, 10, 12, 9, 0), "mgr-1", java.time.LocalDateTime.of(2026, 10, 20, 9, 0)),
                mine("A2", me, java.time.LocalDate.of(2026, 10, 12), com.waypoint.enums.TimesheetStatus.APPROVED,
                        java.time.LocalDateTime.of(2026, 10, 19, 9, 0), latestApprover, java.time.LocalDateTime.of(2026, 10, 25, 9, 0)),
                mine("R1", me, java.time.LocalDate.of(2026, 9, 21), com.waypoint.enums.TimesheetStatus.REJECTED,
                        java.time.LocalDateTime.of(2026, 9, 28, 9, 0), "mgr-1", java.time.LocalDateTime.of(2026, 9, 30, 9, 0)),
                mine("X1", "colleague", java.time.LocalDate.of(2026, 10, 26), com.waypoint.enums.TimesheetStatus.SUBMITTED,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), null, null)));
        Mockito.when(chat.world.timesheets.listForUser(me)).thenReturn(records);
    }

    private static Conversation ownChat(String confidence, String latestApprover) {
        Conversation chat = routedChat(WaviEvaluationWorld.EMPLOYEE, confidence, Map.of(
                "waiting for approval", "get_review_queue|{\"queue\":\"TIMESHEETS\"}",
                "submitted most recently", "clarify|{\"topic\":\"TIMESHEETS\"}",
                "who approved", "get_my_timesheets|{}"));
        stubOwnTimesheets(chat, latestApprover);
        return chat;
    }

    @Test
    void whyIsMyLatestTimesheetStillInDraftNamesTheLatestDraftAndInventsNoReason() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            String reply = ownChat(confidence, "someone-else").ask("Why is my latest timesheet still in draft?").text();
            assertThat(reply).as(confidence).startsWith("Your latest draft is ").contains("Nov 2, 2026",
                    "hasn't been submitted", "doesn't record why", "You have 2 drafts")
                    .doesNotContain("waiting for review", "Oct 26, 2026", "Maya Lead to review");
        }
    }

    @Test
    void myOwnTimesheetsAwaitingApprovalThenTheLatestOfThatListKeepTheContext() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            Conversation chat = ownChat(confidence, "someone-else");
            String waiting = chat.ask("Which of my timesheets is waiting for approval?").text();
            assertThat(waiting).as(confidence).contains("Oct 26, 2026", "Oct 19, 2026")
                    .doesNotContain("available only to HR", "Mon Nov 2, 2026 to", "Oct 5, 2026", "Sep 21, 2026", "draft");
            String latest = chat.ask("Which one was submitted most recently?").text();
            assertThat(latest).as(confidence).startsWith("Of your submitted (awaiting approval) timesheets, the most recently "
                    + "submitted is ").contains("Oct 26, 2026", "It is one of 2").doesNotContain("Which one do you mean");
        }
    }

    @Test
    void whoApprovedMyMostRecentlyApprovedTimesheetUsesTheApprovalTimeAndOnlyARecordedApprover() {
        // A2 was approved after A1; its approver isn't the manager on the record, so no name is invented.
        String unnamed = ownChat("HIGH", "someone-else").ask("Who approved my most recently approved timesheet?").text();
        assertThat(unnamed).startsWith("Your most recently approved timesheet is ").contains("Oct 12, 2026", "approved on Sun Oct 25, 2026",
                "approver's name isn't recorded").doesNotContain("not reviewed yet", "Maya Lead", "Oct 26, 2026");
        // Approved by the reporting manager on the record: named.
        assertThat(ownChat("MEDIUM", "mgr-1").ask("Who approved my most recently approved timesheet?").text())
                .contains("approved on Sun Oct 25, 2026 by Maya Lead");
    }

    @Test
    void ownTimesheetIntentsNeverReachOtherPeopleOrTheReviewerQueue() {
        Conversation chat = ownChat("HIGH", "someone-else");
        // A colleague's submission (X1, submitted Nov 3 - the newest) never appears in the employee's own answers.
        chat.ask("Which of my timesheets is waiting for approval?");
        assertThat(chat.ask("Which one was submitted most recently?").text()).doesNotContain("Nov 3, 2026");
        // A new topic after the list: not answered from the list.
        Conversation fresh = ownChat("HIGH", "someone-else");
        fresh.ask("Which of my timesheets is waiting for approval?");
        assertThat(fresh.ask("What is my employee ID?").text()).doesNotContain("most recently submitted");
        // Company Admin: no own timesheets.
        Conversation admin = abstaining(WaviEvaluationWorld.ADMIN);
        assertThat(admin.ask("Which of my timesheets is waiting for approval?").text())
                .isEqualTo(MyHrChatService.ADMIN_NO_TIMESHEET_SUBMISSIONS);
        // A reviewer's own queue question keeps the reviewer route.
        Conversation hr = abstaining(WaviEvaluationWorld.HR);
        assertThat(hr.ask("Which timesheets are waiting for my approval?").text()).doesNotStartWith("Of your");
    }

    // === Precedence: own pending timesheets after an own-timesheet answer, never the reviewer-only queue ============

    private static final String OWN_WAITING = "Which of my timesheets is waiting for approval?";

    @Test
    void afterAnOwnTimesheetAnswerTheEmployeesPendingQuestionListsTheirOwnNeverTheReviewerQueue() {
        for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
            for (String earlier : List.of("What is the status of my latest timesheet?", "Show my timesheets",
                    "Why is my latest timesheet still in draft?")) {
                Conversation chat = ownChat(confidence, "someone-else");
                chat.ask(earlier);
                Answer waiting = chat.ask(OWN_WAITING);
                assertThat(waiting.text()).as(confidence + " after " + earlier)
                        .startsWith("Your submitted (awaiting approval) timesheets (2):")
                        .doesNotContain("available only to HR", "draft");
                Answer latest = chat.ask("Which one was submitted most recently?");
                assertThat(latest.text()).as(confidence + " after " + earlier)
                        .startsWith("Of your submitted (awaiting approval) timesheets, the most recently submitted is Mon Oct 26, 2026")
                        .doesNotContain("Nov 3, 2026", "policy", "Which one do you mean");
                Mockito.verifyNoInteractions(chat.world.retrieval);
            }
        }
    }

    @Test
    void equivalentWordingNoPendingAndNoPrecedingListStayOnOwnRecords() {
        Conversation chat = ownChat("HIGH", "someone-else");
        chat.ask("Show my timesheets");
        assertThat(chat.ask("Are any of my timesheets still pending approval?").text())
                .startsWith("Your submitted (awaiting approval) timesheets (2):");
        // No pending submissions: said, never the reviewer refusal.
        Conversation none = abstaining(WaviEvaluationWorld.EMPLOYEE);
        Mockito.when(none.world.timesheets.listForUser(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());
        none.ask("Show my timesheets");
        assertThat(none.ask(OWN_WAITING).text()).doesNotContain("available only to HR").contains("submitted (awaiting approval)");
        // No preceding list: nothing inferred, no policy retrieval.
        Conversation fresh = ownChat("LOW", "someone-else");
        assertThat(fresh.ask("Which one was submitted most recently?").text())
                .startsWith("I don't have a list from earlier in this conversation");
        Mockito.verifyNoInteractions(fresh.world.retrieval);
        // A prior unrelated subject is not a list.
        Conversation unrelated = ownChat("HIGH", "someone-else");
        unrelated.ask("What is my employee ID?");
        assertThat(unrelated.ask("Which one was submitted most recently?").text()).doesNotStartWith("Of your submitted");
    }

    @Test
    void reviewerQueuesAndOtherOwnRoutesAreUnchanged() {
        // HR after an own-timesheet answer: "waiting for MY approval" is their review queue.
        Conversation hr = abstaining(WaviEvaluationWorld.HR);
        hr.ask("Show my timesheets");
        assertThat(hr.ask("Which timesheets are waiting for my approval?").text()).doesNotStartWith("Your submitted");
        // Company Admin: no own timesheets.
        assertThat(abstaining(WaviEvaluationWorld.ADMIN).ask(OWN_WAITING).text())
                .isEqualTo(MyHrChatService.ADMIN_NO_TIMESHEET_SUBMISSIONS);
        // Latest draft and latest approved still answer.
        Conversation chat = ownChat("HIGH", "mgr-1");
        chat.ask(OWN_WAITING);
        assertThat(chat.ask("Why is my latest timesheet still in draft?").text()).startsWith("Your latest draft is ");
        assertThat(chat.ask("Who approved my most recently approved timesheet?").text()).contains("by Maya Lead");
    }

    // === pendingAge: a number with any unit other than days or weeks is not an age, and never throws ==============

    private static final List<String> NON_AGE_QUANTITIES = List.of(
            "Who worked more than 40 hours last week?", "Which teams have over 2 people?",
            "Show employees with at least 3 timesheets", "Which timesheets have more than 8 hours on a day?",
            "Are there more than five document requests?", "Did anyone log over 10 hours?",
            "Which managers have more than two direct reports?", "Which timesheets were approved more than 40 hours ago?");

    @Test
    void pendingAgeIgnoresNonDayUnitsInsteadOfThrowing() {
        for (String question : NON_AGE_QUANTITIES) {
            List<String> tokens = List.of(question.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+"));
            assertThatCode(() -> WaviDecisionRepair.pendingAge(tokens)).as(question).doesNotThrowAnyException();
            assertThatCode(() -> WaviDecisionRepair.currentQueueAgeQuestion(tokens)).as(question).doesNotThrowAnyException();
            assertThatCode(() -> MyHrChatService.decisionAge(tokens)).as(question).doesNotThrowAnyException();
            assertThat(WaviDecisionRepair.pendingAge(tokens)).as(question).isNull();
        }
        // A non-day quantity before a real age does not hide the age.
        assertThat(WaviDecisionRepair.pendingAge(List.of("more", "than", "40", "hours", "pending", "over", "3", "days")))
                .isEqualTo(new WaviDecisionRepair.Age(3, false));
        // Days and weeks are unchanged.
        assertThat(WaviDecisionRepair.pendingAge(List.of("waiting", "more", "than", "7", "days")))
                .isEqualTo(new WaviDecisionRepair.Age(7, false));
        assertThat(WaviDecisionRepair.pendingAge(List.of("pending", "at", "least", "two", "weeks")))
                .isEqualTo(new WaviDecisionRepair.Age(14, true));
        assertThat(WaviDecisionRepair.pendingAge(List.of("open", "over", "1", "day"))).isEqualTo(new WaviDecisionRepair.Age(1, false));
    }

    @Test
    void nonAgeQuantityQuestionsNeverCrashTheChatForAnyRole() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.ADMIN)) {
            for (String confidence : List.of("HIGH", "MEDIUM", "LOW")) {
                // The router repair (reviewers) and the deterministic checks before the router both read the age.
                Conversation chat = liveChat(person, confidence, Map.of("more than", LOGGED_HISTORY, "over", LOGGED_HISTORY,
                        "at least", LOGGED_HISTORY));
                for (String question : NON_AGE_QUANTITIES) {
                    assertThatCode(() -> chat.ask(question)).as(person.role() + " " + confidence + " " + question)
                            .doesNotThrowAnyException();
                }
            }
        }
    }

    // === Team hours: the comparison direction the question states, never reversed ===================================

    /** Every threshold question gets the live router's wrong decision: BELOW 40 (the only direction it could say). */
    private static final String LIVE_BELOW_40 = "analyze_team_hours|{\"window\":\"LAST_WEEK\",\"analysis\":\"BELOW\",\"threshold\":40}";

    private static Conversation hoursChat(WaviEvaluationWorld.Person person, String confidence, String decision) {
        Conversation chat = routedChat(person, confidence, Map.of("hours", decision));
        stubTeamHours(chat);
        return chat;
    }

    @Test
    void theStatedComparisonDirectionWinsOverABelowDecisionAtEveryBoundary() {
        // Last week (2026-10-26 to 2026-11-01): Sowmya Grandhi 40 hours, Sam Coder 12, Olga Old and Hari Kumar none.
        Map<String, String[]> cases = new java.util.LinkedHashMap<>();
        cases.put("Who worked more than 40 hours last week?", new String[]{"No one in your organization has more than 40"});
        cases.put("Who worked at least 40 hours last week?", new String[]{"1 person has at least 40", "Sowmya Grandhi: 40 hours"});
        cases.put("Who worked 40 or more hours last week?", new String[]{"1 person has at least 40", "Sowmya Grandhi"});
        cases.put("Who worked more than 12 hours last week?", new String[]{"1 person has more than 12", "Sowmya Grandhi"});
        cases.put("Who worked over 12 hours last week?", new String[]{"1 person has more than 12", "Sowmya Grandhi"});
        cases.put("Who logged above 39 hours last week?", new String[]{"1 person has more than 39", "Sowmya Grandhi"});
        cases.put("Who worked at least 12 hours last week?", new String[]{"2 people have at least 12", "Sowmya Grandhi", "Sam Coder: 12 hours"});
        cases.put("Who worked less than 12 hours last week?", new String[]{"2 people have fewer than 12", "Hari Kumar", "Olga Old"});
        cases.put("Who worked at most 12 hours last week?", new String[]{"3 people have at most 12", "Sam Coder", "Hari Kumar"});
        cases.put("Who worked no more than 12 hours last week?", new String[]{"3 people have at most 12", "Sam Coder", "Hari Kumar"});
        cases.put("Who worked below 40 hours last week?", new String[]{"3 people have fewer than 40", "Sam Coder", "Hari Kumar"});
        cases.put("Who worked exactly 12 hours last week?", new String[]{"1 person has exactly 12", "Sam Coder"});
        cases.put("Who worked exactly forty hours last week?", new String[]{"1 person has exactly 40", "Sowmya Grandhi"});
        Map<String, String[]> excluded = Map.of(
                "Who worked more than 12 hours last week?", new String[]{"Sam Coder", "Hari Kumar"},
                "Who worked at least 40 hours last week?", new String[]{"Sam Coder", "Hari Kumar"},
                "Who worked less than 12 hours last week?", new String[]{"Sam Coder", "Sowmya Grandhi"},
                "Who worked exactly 12 hours last week?", new String[]{"Sowmya Grandhi", "Hari Kumar"});
        List<String> wrong = new ArrayList<>();
        for (String confidence : List.of("HIGH", "MEDIUM")) {
            for (var entry : cases.entrySet()) {
                String reply = hoursChat(WaviEvaluationWorld.ADMIN, confidence, LIVE_BELOW_40).ask(entry.getKey()).text();
                boolean ok = java.util.Arrays.stream(entry.getValue()).allMatch(reply::contains) && reply.contains("2026-10-26 to 2026-11-01")
                        && (!excluded.containsKey(entry.getKey())
                            || java.util.Arrays.stream(excluded.get(entry.getKey())).noneMatch(reply::contains));
                if (!ok) wrong.add(confidence + " " + entry.getKey() + " => " + reply.lines().findFirst().orElse(""));
            }
        }
        assertThat(wrong).as("comparison direction").isEmpty();
    }

    @Test
    void anExplicitComparisonArgumentIsHonouredAndARepairedDecisionCarriesTheDirection() {
        // A decision that states the direction itself, with no comparison in the message: each direction applied.
        Conversation admin = hoursChat(WaviEvaluationWorld.ADMIN, "HIGH", LIVE_BELOW_40);
        var actor = admin.world.actor;
        var last = WaviTools.HoursWindow.LAST_WEEK;
        var threshold = WaviTools.HoursAnalysis.THRESHOLD;
        assertThat(admin.world.service.teamHoursReply(actor, last, threshold, 12, WaviTools.HoursComparison.MORE_THAN, null))
                .startsWith("1 person has more than 12").doesNotContain("Sam Coder");
        assertThat(admin.world.service.teamHoursReply(actor, last, threshold, 12, WaviTools.HoursComparison.AT_LEAST, null))
                .startsWith("2 people have at least 12");
        assertThat(admin.world.service.teamHoursReply(actor, last, threshold, 12, WaviTools.HoursComparison.EXACTLY, null))
                .startsWith("1 person has exactly 12").contains("Sam Coder");
        // An old BELOW decision without a comparison keeps its meaning: fewer than N.
        assertThat(admin.world.service.teamHoursReply(actor, last, WaviTools.HoursAnalysis.BELOW, 12, null, null))
                .startsWith("2 people have fewer than 12");
        // An unsupported_request for an explicit window and comparison is repaired with the stated direction.
        WaviRouterDecision unsupported = WaviRouterDecisionParser.parse(decision("unsupported_request",
                "{\"reason\":\"OTHER\"}", "HIGH"), WaviRouterDecision.Source.CLAUDE).orElseThrow();
        WaviDecisionRepair.Outcome repaired = WaviDecisionRepair.repair(unsupported, UserRole.COMPANY_ADMIN,
                "Who in the team worked more than 12 hours last week?");
        assertThat(repaired.decision().tool()).isEqualTo(WaviTools.ANALYZE_TEAM_HOURS);
        assertThat(repaired.decision().arguments()).containsEntry("analysis", "THRESHOLD").containsEntry("threshold", 12)
                .containsEntry("comparison", "MORE_THAN").containsEntry("window", "LAST_WEEK");
        // Existing BELOW questions are unchanged.
        assertThat(hoursChat(WaviEvaluationWorld.ADMIN, "HIGH", LIVE_BELOW_40).ask("Who has submitted fewer than 40 hours last week?")
                .text()).startsWith("3 people have fewer than 40");
    }

    @Test
    void hoursComparisonsStayInsideEachRolesScope() {
        // HR: their direct reports only (Asha Rao, 14 hours this week).
        String hrDecision = "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"BELOW\",\"threshold\":40}";
        assertThat(hoursChat(WaviEvaluationWorld.HR, "HIGH", hrDecision).ask("Who worked more than 10 hours this week?").text())
                .startsWith("1 person has more than 10").contains("Asha Rao").doesNotContain("Sowmya Grandhi", "Sam Coder");
        // Employee: no team hours at all, in any direction.
        String employee = hoursChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", LIVE_BELOW_40).ask("Who worked more than 40 hours last week?").text();
        assertThat(employee).doesNotContain("Sowmya Grandhi", "Sam Coder", "Asha Rao");
    }

    @Test
    void hoursConditionReadsEveryDirectionAndIgnoresOtherUnits() {
        Map<String, WaviDecisionRepair.HoursCondition> expected = new java.util.LinkedHashMap<>();
        expected.put("more than 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.MORE_THAN, 40));
        expected.put("over 40", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.MORE_THAN, 40));
        expected.put("above 40 hrs", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.MORE_THAN, 40));
        expected.put("at least 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_LEAST, 40));
        expected.put("40 or more hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_LEAST, 40));
        expected.put("no less than 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_LEAST, 40));
        expected.put("less than 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.LESS_THAN, 40));
        expected.put("fewer than 40", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.LESS_THAN, 40));
        expected.put("under 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.LESS_THAN, 40));
        expected.put("below 40", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.LESS_THAN, 40));
        expected.put("at most 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_MOST, 40));
        expected.put("no more than 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_MOST, 40));
        expected.put("up to 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_MOST, 40));
        expected.put("40 or fewer hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.AT_MOST, 40));
        expected.put("exactly 40 hours", new WaviDecisionRepair.HoursCondition(WaviTools.HoursComparison.EXACTLY, 40));
        for (var entry : expected.entrySet()) {
            assertThat(WaviDecisionRepair.hoursCondition(List.of(entry.getKey().split(" ")))).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        for (String other : List.of("more than 2 people", "over 3 weeks", "at least 5 timesheets", "over a week",
                "under Meera Iyer", "the most hours", "more than 0 hours", "more than 500 hours")) {
            assertThat(WaviDecisionRepair.hoursCondition(List.of(other.split(" ")))).as(other).isNull();
        }
    }

    // === Whose records: own, another person, the team, the organization - never the user's own by default ==========

    private static final Map<String, String> SCOPE_ROUTES = Map.of(
            "submitted timesheets last week", "get_team_timesheets|{\"period\":\"WEEK\",\"relative\":\"LAST\"}",
            "team's timesheets", "get_team_timesheets|{\"period\":\"WEEK\",\"relative\":\"LAST\"}",
            "pending timesheets", "get_review_queue|{\"queue\":\"TIMESHEETS\",\"detail\":\"LIST\"}",
            "more than 40", "analyze_team_hours|{\"window\":\"LAST_WEEK\",\"analysis\":\"BELOW\",\"threshold\":40}");

    /** One answer with the tool that produced it (the last tool-layer outcome of the turn; "none" if no tool ran). */
    private record Scoped(String text, String tool, MyHrChatService.RouteStage stage) { }

    private static Scoped askScoped(WaviEvaluationWorld.Person person, String confidence, String question) {
        Conversation chat = routedChat(person, confidence, SCOPE_ROUTES);
        stubTeamHours(chat);
        AtomicReference<String> tool = new AtomicReference<>("none");
        if (chat.world.service.toolLayer() != null) {
            chat.world.service.toolLayer().observe(outcome -> tool.set(outcome.tool() == null ? "none" : outcome.tool()));
        }
        Answer answer = chat.ask(question);
        return new Scoped(answer.text(), tool.get(), answer.stage());
    }

    private static final String OWN_ADMIN = "Company Admin accounts don't submit timesheets";
    private static final String OWN_HOURS_TOTAL = "the Hours Overview total is";

    @Test
    void ownTimesheetQuestionsReadOnlyTheUsersOwnRecords() {
        for (String confidence : List.of("HIGH", "LOW")) {
            // Employee: their own approved timesheets and their own last week.
            Scoped approved = askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Which of my timesheets was approved?");
            assertThat(approved.text()).as(confidence).startsWith("Your approved timesheets (4):")
                    .doesNotContain("Sam Coder", "Asha Rao");
            Scoped lastWeek = askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Show my timesheets for last week.");
            assertThat(lastWeek.text()).as(confidence).startsWith("Your timesheets covering last week (1):")
                    .contains("Mon Oct 26, 2026 to Sun Nov 1, 2026").doesNotContain("Nov 2, 2026 to", "Sam Coder");
            assertThat(lastWeek.tool()).as(confidence).isIn("get_my_timesheets", "list_my_timesheets", "none");
            // HR: their own records (none here), never their reports'.
            assertThat(askScoped(WaviEvaluationWorld.HR, confidence, "Show my timesheets for last week.").text())
                    .as(confidence).isEqualTo("I don't see any timesheets of yours covering last week.");
            assertThat(askScoped(WaviEvaluationWorld.HR, confidence, "Which of my timesheets was approved?").text())
                    .as(confidence).isEqualTo("You don't have any approved timesheets.");
            // Company Admin: no own timesheets - said, never the organization's.
            for (String own : List.of("Show my timesheets for last week.", "Which of my timesheets was approved?")) {
                assertThat(askScoped(WaviEvaluationWorld.ADMIN, confidence, own).text()).as(confidence + " " + own)
                        .startsWith(OWN_ADMIN).doesNotContain("Sam Coder", "Sowmya Grandhi");
            }
        }
    }

    @Test
    void organizationAndTeamTimesheetQuestionsNeverBecomeTheUsersOwn() {
        for (String confidence : List.of("HIGH", "LOW")) {
            // Company Admin: the organization's timesheets for LAST week (Oct 26 - Nov 1), never "nothing of yours".
            Scoped admin = askScoped(WaviEvaluationWorld.ADMIN, confidence, "Who submitted timesheets last week?");
            // "Submitted last week" is by submission date (Oct 26 - Nov 1): the four submissions made then, including
            // Sowmya Grandhi's Nov 2-8 timesheet submitted Oct 30.
            assertThat(admin.text()).as(confidence)
                    .startsWith("4 timesheets for your organization submitted last week (Mon Oct 26, 2026 to Sun Nov 1, 2026):")
                    .contains("Sam Coder", "Sowmya Grandhi").doesNotContain(OWN_ADMIN);
            // Answered from the organization's records - by the team timesheet tool or its deterministic route - never
            // by an own-timesheet tool.
            assertThat(admin.tool()).as(confidence).isNotIn(List.of("get_my_timesheets", "list_my_timesheets", "get_my_requests").toArray());
            // HR: only their review scope (no submissions from their reports last week), never their own records.
            Scoped hr = askScoped(WaviEvaluationWorld.HR, confidence, "Who submitted timesheets last week?");
            assertThat(hr.text()).as(confidence)
                    .isEqualTo("I don't see any timesheets for your review scope submitted last week (Mon Oct 26, 2026 to Sun Nov 1, 2026).");
            assertThat(hr.tool()).as(confidence).isNotIn(List.of("get_my_timesheets", "list_my_timesheets", "get_my_requests").toArray());
            // Employee: no one else's records, and not their own instead.
            Scoped employee = askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Who submitted timesheets last week?");
            assertThat(employee.text()).as(confidence).containsAnyOf("available only to HR and Company Admin accounts",
                    "I can only look up your own Waypoint records").doesNotContain("Your timesheets", "Sam Coder", "is approved");
            // "My team's timesheets": the reviewer's scope; an Employee is told they can see only their own.
            assertThat(askScoped(WaviEvaluationWorld.ADMIN, confidence, "Show my team's timesheets for last week").text())
                    .as(confidence).startsWith("3 timesheets for your organization covering last week");
            assertThat(askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Show my team's timesheets for last week").text())
                    .as(confidence).containsAnyOf("available only to HR and Company Admin accounts",
                            "I can only look up your own Waypoint records").doesNotContain("Your most recent timesheet");
        }
    }

    @Test
    void pendingTimesheetsByEmployeeStayInEachRolesScope() {
        Scoped admin = askScoped(WaviEvaluationWorld.ADMIN, "HIGH", "Which employees have pending timesheets?");
        // A Company Admin may review all of them; the reply says which are assigned to the Admin (none here).
        assertThat(admin.text()).startsWith("3 timesheets from 2 people are waiting for review in your organization "
                        + "(0 assigned to you; 3 assigned to other reviewers, which you can also review as Company Admin):")
                .contains("Sowmya Grandhi", "Sam Coder").doesNotContain(OWN_ADMIN);
        assertThat(askScoped(WaviEvaluationWorld.HR, "HIGH", "Which employees have pending timesheets?").text())
                .isEqualTo("1 timesheet from 1 person is waiting for your review:\n"
                        + "- Asha Rao - Mon Nov 2, 2026 to Sun Nov 8, 2026, submitted Fri Oct 30, 2026 at 09:00\n"
                        + "Open the page below to review them.");
        for (String confidence : List.of("HIGH", "LOW")) {
            assertThat(askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Which employees have pending timesheets?").text())
                    .as(confidence).doesNotContain("Sowmya Grandhi", "Sam Coder", "Your timesheets", "Your approved");
        }
    }

    @Test
    void whoWorkedMoreThanFortyHoursIsTheScopedThresholdNeverTheUsersOwnHours() {
        for (String confidence : List.of("HIGH", "LOW")) {
            // Last week: Sowmya Grandhi exactly 40 - not MORE than 40.
            Scoped admin = askScoped(WaviEvaluationWorld.ADMIN, confidence, "Who worked more than 40 hours last week?");
            Scoped hr = askScoped(WaviEvaluationWorld.HR, confidence, "Who worked more than 40 hours last week?");
            if (confidence.equals("HIGH")) {
                assertThat(admin.text()).startsWith(
                        "No one in your organization has more than 40 submitted hours recorded for 2026-10-26 to 2026-11-01.");
                assertThat(admin.tool()).isEqualTo("analyze_team_hours");
                assertThat(hr.text()).startsWith(
                        "No one among your active direct reports has more than 40 submitted hours recorded for 2026-10-26 to 2026-11-01.");
                assertThat(hr.tool()).isEqualTo("analyze_team_hours");
            } else {
                // LOW: no analytical answer from a guess - a precise re-ask in the reviewer's own scope, no lookup.
                assertThat(admin.text()).startsWith("I couldn't work out that hours question reliably")
                        .contains("in my organization worked more than 40 hours last week");
                assertThat(hr.text()).startsWith("I couldn't work out that hours question reliably")
                        .contains("among my direct reports worked more than 40 hours last week");
            }
            for (Scoped reviewer : List.of(admin, hr)) {
                assertThat(reviewer.text()).as(confidence).doesNotContain(OWN_ADMIN, "I don't see a timesheet of yours",
                        OWN_HOURS_TOTAL, "fewer than", "General guidance");
                assertThat(reviewer.tool()).as(confidence).isNotIn(List.of("get_my_timesheets", "list_my_timesheets", "get_my_requests").toArray());
            }
            // Employee: never their own 40 hours as if that answered "who".
            Scoped employee = askScoped(WaviEvaluationWorld.EMPLOYEE, confidence, "Who worked more than 40 hours last week?");
            assertThat(employee.text()).as(confidence).containsAnyOf("Team hours are available only to HR and Company Admin accounts",
                    "I can only look up your own Waypoint records").doesNotContain(OWN_HOURS_TOTAL, "Sowmya Grandhi", "Sam Coder");
        }
    }

    @Test
    void recordScopeDistinguishesOwnPersonTeamAndOrganization() {
        Map<String, MyHrChatService.RecordScope> expected = new java.util.LinkedHashMap<>();
        expected.put("which of my timesheets was approved", MyHrChatService.RecordScope.OWN);
        expected.put("show my timesheets for last week", MyHrChatService.RecordScope.OWN);
        expected.put("who approved my timesheet last week", MyHrChatService.RecordScope.OWN);
        expected.put("was last week's timesheet approved", MyHrChatService.RecordScope.OWN);
        expected.put("who submitted timesheets last week", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("which employees have pending timesheets", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("who worked more than 40 hours last week", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("show my team's timesheets for last week", MyHrChatService.RecordScope.TEAM);
        expected.put("hours of my direct reports last week", MyHrChatService.RecordScope.TEAM);
        expected.put("show her timesheets for last week", MyHrChatService.RecordScope.PERSON);
        expected.put("my manager's hours last week", MyHrChatService.RecordScope.PERSON);
        for (var entry : expected.entrySet()) {
            assertThat(MyHrChatService.recordScope(entry.getKey(), entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    // === Periods: one reading, applied to the date the question names (coverage, submission, review, work date) ======

    private static com.waypoint.dto.myhr.TimesheetResponse dated(String id, String userId, String name, String managerUserId,
            java.time.LocalDate start, com.waypoint.enums.TimesheetStatus status, java.time.LocalDate submitted,
            java.time.LocalDate reviewed, int hoursPerDay) {
        List<com.waypoint.dto.myhr.TimesheetEntryResponse> entries = new ArrayList<>();
        for (int day = 0; day < 5; day++) entries.add(new com.waypoint.dto.myhr.TimesheetEntryResponse(start.plusDays(day),
                start.plusDays(day).getDayOfWeek().name(), java.math.BigDecimal.valueOf(hoursPerDay), null));
        java.time.LocalDateTime at = submitted == null ? null : submitted.atTime(10, 0);
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, managerUserId, null,
                "Manager Example", start, start.plusDays(6), entries, java.math.BigDecimal.valueOf(hoursPerDay * 5L), List.of(),
                status, at, at, at, reviewed == null ? null : managerUserId, reviewed == null ? null : reviewed.atTime(15, 0),
                null, null);
    }

    /**
     * Today 2026-11-05; last week = Mon 2026-10-26 to Sun 2026-11-01. Each person's records, deliberately mixed:
     * A covers Oct 19-25 but was SUBMITTED last week (Oct 27); B covers last week but was submitted Nov 3 and APPROVED
     * Nov 4 (this week); C covers Oct 12-18 and was APPROVED last week (Oct 28); D covers last week, submitted Oct 30
     * and REJECTED Oct 31; E is approved with no recorded review date.
     */
    private static List<com.waypoint.dto.myhr.TimesheetResponse> mixedDates(String userId, String name, String manager) {
        var submitted = com.waypoint.enums.TimesheetStatus.SUBMITTED;
        var approved = com.waypoint.enums.TimesheetStatus.APPROVED;
        return List.of(
                dated(userId + "-A", userId, name, manager, java.time.LocalDate.of(2026, 10, 19), submitted,
                        java.time.LocalDate.of(2026, 10, 27), null, 7),
                dated(userId + "-B", userId, name, manager, java.time.LocalDate.of(2026, 10, 26), approved,
                        java.time.LocalDate.of(2026, 11, 3), java.time.LocalDate.of(2026, 11, 4), 9),
                dated(userId + "-C", userId, name, manager, java.time.LocalDate.of(2026, 10, 12), approved,
                        java.time.LocalDate.of(2026, 10, 19), java.time.LocalDate.of(2026, 10, 28), 8),
                dated(userId + "-D", userId, name, manager, java.time.LocalDate.of(2026, 10, 26),
                        com.waypoint.enums.TimesheetStatus.REJECTED, java.time.LocalDate.of(2026, 10, 30),
                        java.time.LocalDate.of(2026, 10, 31), 6),
                dated(userId + "-E", userId, name, manager, java.time.LocalDate.of(2026, 10, 5), approved,
                        java.time.LocalDate.of(2026, 10, 12), null, 8));
    }

    private static final String LAST_WEEK_TEAM = "get_team_timesheets|{\"period\":\"WEEK\",\"relative\":\"LAST\"}";

    /** Nina Park (HR's direct report) and Paul Kent (another manager's) for reviewers; the Employee's own records. */
    private static Conversation datedChat(WaviEvaluationWorld.Person person, String confidence, Map<String, String> routes) {
        Conversation chat = routedChat(person, confidence, routes);
        String hr = WaviEvaluationWorld.HR.userId();
        String employee = WaviEvaluationWorld.EMPLOYEE.userId();
        var team = new ArrayList<>(mixedDates("dn1", "Nina Park", hr));
        team.addAll(mixedDates("dp5", "Paul Kent", "mgr-other"));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(team);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(team);
        Mockito.when(chat.world.employees.list(hr)).thenReturn(List.of(
                person("dn1", "Nina Park", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 1, 6), "Hari Kumar")));
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(
                person("dn1", "Nina Park", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 1, 6), "Hari Kumar"),
                person("dp5", "Paul Kent", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2025, 1, 6), "Tomas Berg")));
        Mockito.when(chat.world.timesheets.listForUser(employee)).thenReturn(mixedDates(employee, "Asha Rao", hr));
        return chat;
    }

    private static final String LAST_WEEK_DATES = "last week (Mon Oct 26, 2026 to Sun Nov 1, 2026)";

    @Test
    void submittedApprovedAndCoveringLastWeekReadDifferentDatesForReviewers() {
        Map<String, String> routes = Map.of("timesheets last week", LAST_WEEK_TEAM, "timesheets were", LAST_WEEK_TEAM,
                "timesheets for last week", LAST_WEEK_TEAM, "organization's timesheets", LAST_WEEK_TEAM);
        for (String confidence : List.of("HIGH", "MEDIUM")) {
            // SUBMITTED last week: A (Oct 27) and D (Oct 30) - not B (submitted Nov 3) though B covers last week.
            String submitted = datedChat(WaviEvaluationWorld.ADMIN, confidence, routes).ask("Who submitted timesheets last week?").text();
            assertThat(submitted).as(confidence).contains("submitted " + LAST_WEEK_DATES, "Oct 19, 2026 to Sun Oct 25, 2026")
                    .doesNotContain("covering last week", "Mon Oct 12, 2026 to", "Mon Oct 5, 2026 to");
            assertThat(countOf(submitted, " - Mon Oct 26, 2026 to Sun Nov 1, 2026: rejected")).as(confidence).isEqualTo(2);
            assertThat(submitted).as(confidence).doesNotContain("Mon Oct 26, 2026 to Sun Nov 1, 2026: approved");
            // APPROVED last week: only C (approved Oct 28) - not B (approved Nov 4), not D (rejected), not E (no date).
            String approved = datedChat(WaviEvaluationWorld.ADMIN, confidence, routes)
                    .ask("Which timesheets were approved last week?").text();
            assertThat(approved).as(confidence).contains("approved " + LAST_WEEK_DATES, "Mon Oct 12, 2026 to Sun Oct 18, 2026")
                    .doesNotContain("Park - Mon Oct 26, 2026", "Kent - Mon Oct 26, 2026", "Mon Oct 5, 2026 to", "covering");
            // REJECTED last week: D.
            String rejected = datedChat(WaviEvaluationWorld.ADMIN, confidence, routes)
                    .ask("Which timesheets were rejected last week?").text();
            assertThat(rejected).as(confidence).contains("rejected " + LAST_WEEK_DATES, "Mon Oct 26, 2026 to Sun Nov 1, 2026")
                    .doesNotContain("Mon Oct 12, 2026 to", "Mon Oct 19, 2026 to");
            // COVERING last week: B and D, whatever their submission or review dates.
            String covering = datedChat(WaviEvaluationWorld.ADMIN, confidence, routes).ask("Show the organization's timesheets for last week").text();
            assertThat(covering).as(confidence).contains("covering " + LAST_WEEK_DATES)
                    .doesNotContain("Mon Oct 19, 2026 to Sun Oct 25", "Mon Oct 12, 2026 to");
            assertThat(countOf(covering, "Park - Mon Oct 26, 2026 to Sun Nov 1, 2026")).as(confidence).isEqualTo(2);
            assertThat(countOf(covering, "Kent - Mon Oct 26, 2026 to Sun Nov 1, 2026")).as(confidence).isEqualTo(2);
        }
    }

    @Test
    void eventDatesStayInsideEachRolesScope() {
        Map<String, String> routes = Map.of("timesheets last week", LAST_WEEK_TEAM, "timesheets were", LAST_WEEK_TEAM);
        // HR: only Nina Park (their direct report); Paul Kent is another manager's.
        String hr = datedChat(WaviEvaluationWorld.HR, "HIGH", routes).ask("Who submitted timesheets last week?").text();
        assertThat(hr).contains("Nina Park", "submitted " + LAST_WEEK_DATES).doesNotContain("Paul Kent");
        // Company Admin: the organization - both.
        String admin = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes).ask("Which timesheets were approved last week?").text();
        assertThat(admin).contains("Nina Park", "Paul Kent");
        // Organization isolation: the service returns nothing else, and nothing else is ever read.
        Conversation isolated = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        isolated.ask("Who submitted timesheets last week?");
        Mockito.verify(isolated.world.timesheets, Mockito.never()).listForUser(WaviEvaluationWorld.HR.userId());
        Mockito.verify(isolated.world.timesheets, Mockito.never()).listForUser(WaviEvaluationWorld.EMPLOYEE.userId());
        // Employee: no one else's, never their own instead.
        assertThat(datedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", routes).ask("Who submitted timesheets last week?").text())
                .doesNotContain("Nina Park", "Paul Kent", "Your timesheets");
    }

    @Test
    void ownTimesheetsByEventDateAndByCoverage() {
        Conversation employee = datedChat(WaviEvaluationWorld.EMPLOYEE, "LOW", Map.of());
        // Submitted last week: A (covers Oct 19-25) and D - never B, which covers last week but was submitted Nov 3.
        String submitted = employee.ask("Which of my timesheets were submitted last week?").text();
        assertThat(submitted).startsWith("Your timesheets submitted " + LAST_WEEK_DATES + " (2):")
                .contains("Mon Oct 19, 2026 to Sun Oct 25, 2026: submitted on Tue Oct 27, 2026",
                        "Mon Oct 26, 2026 to Sun Nov 1, 2026: submitted on Fri Oct 30, 2026; now rejected")
                .doesNotContain("Nov 3, 2026");
        // Approved last week: C only; E has no recorded review date and is said, not guessed.
        String approved = datedChat(WaviEvaluationWorld.EMPLOYEE, "LOW", Map.of())
                .ask("Which of my timesheets were approved last week?").text();
        assertThat(approved).startsWith("Your timesheets approved " + LAST_WEEK_DATES + " (1):")
                .contains("Mon Oct 12, 2026 to Sun Oct 18, 2026: approved on Wed Oct 28, 2026",
                        "1 timesheet of yours has no recorded review date")
                .doesNotContain("Nov 4, 2026", "- Mon Oct 26, 2026 to Sun Nov 1, 2026");
        assertThat(datedChat(WaviEvaluationWorld.EMPLOYEE, "LOW", Map.of()).ask("Which of my timesheets were rejected last week?")
                .text()).startsWith("Your timesheets rejected " + LAST_WEEK_DATES + " (1):");
        // Company Admin: no own timesheets for any event.
        assertThat(datedChat(WaviEvaluationWorld.ADMIN, "LOW", Map.of()).ask("Which of my timesheets were submitted last week?")
                .text()).isEqualTo(MyHrChatService.ADMIN_NO_TIMESHEET_SUBMISSIONS);
    }

    @Test
    void hoursUseTheStatedPeriodNeverASilentThisWeek() {
        // The router gives no window (or the wrong one); the question says last week / October.
        for (String decision : List.of("analyze_team_hours|{\"analysis\":\"TOTAL\"}",
                "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"TOTAL\"}")) {
            String lastWeek = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("hours", decision))
                    .ask("What were the total hours recorded last week?").text();
            // By work date in last week (B and D both cover Oct 26-30), never this week's dates.
            assertThat(lastWeek).as(decision).contains("for 2026-10-26 to 2026-11-01", "Nina Park", "Paul Kent")
                    .doesNotContain("2026-11-02 to 2026-11-05");
            String october = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("hours", decision))
                    .ask("What were the total hours recorded in October 2026?").text();
            assertThat(october).as(decision).contains("for 2026-10-01 to 2026-10-31");
        }
        // No period stated: this week, said with its dates.
        assertThat(datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("hours", "analyze_team_hours|{\"analysis\":\"TOTAL\"}"))
                .ask("What are the total team hours?").text()).contains("for 2026-11-02 to 2026-11-05");
        // The comparison and crash fixes still hold under a stated period.
        assertThat(datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("hours", LIVE_BELOW_40))
                .ask("Who worked more than 40 hours last week?").text()).contains("more than 40")
                .contains("for 2026-10-26 to 2026-11-01");
    }

    @Test
    void dateEventReadsTheVerbNotTheStatusAdjective() {
        Map<String, MyHrChatService.DateEvent> expected = new java.util.LinkedHashMap<>();
        expected.put("who submitted timesheets last week", MyHrChatService.DateEvent.SUBMITTED);
        expected.put("which timesheets were submitted in october", MyHrChatService.DateEvent.SUBMITTED);
        expected.put("timesheets submitted last week", MyHrChatService.DateEvent.SUBMITTED);
        expected.put("which of my timesheets were submitted last week", MyHrChatService.DateEvent.SUBMITTED);
        // The user's own "did I submit ... in October" asks about the timesheets FOR October (existing behaviour).
        expected.put("what timesheets did i submit in october", MyHrChatService.DateEvent.COVERAGE);
        expected.put("did i submit my timesheet this week", MyHrChatService.DateEvent.COVERAGE);
        expected.put("was my timesheet for last week approved", MyHrChatService.DateEvent.COVERAGE);
        expected.put("which timesheets were approved last week", MyHrChatService.DateEvent.REVIEWED);
        expected.put("who rejected timesheets last week", MyHrChatService.DateEvent.REVIEWED);
        expected.put("show submitted timesheets for last week", MyHrChatService.DateEvent.COVERAGE);
        expected.put("approved timesheets covering last week", MyHrChatService.DateEvent.COVERAGE);
        expected.put("show timesheets for last week", MyHrChatService.DateEvent.COVERAGE);
        expected.put("did i submit a timesheet covering november 14", MyHrChatService.DateEvent.COVERAGE);
        for (var entry : expected.entrySet()) {
            assertThat(MyHrChatService.dateEvent(entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    private static int countOf(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) count++;
        return count;
    }

    // === Event dates: unknown dates are said even when other records match; status, event and period together =========

    @Test
    void matchesNeverHideRecordsWithAnUnknownReviewDate() {
        Map<String, String> routes = Map.of("timesheets were", LAST_WEEK_TEAM);
        String reply = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes).ask("Which timesheets were approved last week?").text();
        // Exactly C for each person (approved Oct 28), each with the date that placed it in the period.
        assertThat(reply).startsWith("2 approved timesheets for your organization approved " + LAST_WEEK_DATES + ":");
        assertThat(countOf(reply, "Mon Oct 12, 2026 to Sun Oct 18, 2026: approved")).isEqualTo(2);
        assertThat(countOf(reply, "approved on Wed Oct 28, 2026")).isEqualTo(2);
        // E (approved, no review date) for each person: unknown - neither listed, nor dated, nor silently dropped.
        assertThat(reply).contains("2 matching timesheets have no recorded review date, so I can't tell whether they "
                + "belong in that period; they aren't included.");
        assertThat(reply).doesNotContain("Mon Oct 5, 2026 to Sun Oct 11, 2026", "approved on Wed Nov 4", "Mon Oct 26, 2026 to Sun Nov 1, 2026: approved");
        // HR: the same rule in their scope - one person, one match, one unknown.
        String hr = datedChat(WaviEvaluationWorld.HR, "HIGH", routes).ask("Which timesheets were approved last week?").text();
        assertThat(hr).startsWith("1 approved timesheet for your review scope approved " + LAST_WEEK_DATES + ":")
                .contains("Nina Park - Mon Oct 12, 2026 to Sun Oct 18, 2026", "1 matching timesheet has no recorded review date")
                .doesNotContain("Paul Kent");
    }

    @Test
    void statusEventDateAndPeriodAreAppliedTogether() {
        // The router adds a status; the question names the submission event and the period. All three apply.
        String rejected = "get_team_timesheets|{\"status\":\"REJECTED\",\"period\":\"WEEK\",\"relative\":\"LAST\"}";
        String reply = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("timesheets were", rejected))
                .ask("Which rejected timesheets were submitted last week?").text();
        // Submitted last week: A (still submitted) and D (rejected) per person. REJECTED keeps only D - two records.
        assertThat(reply).contains("submitted " + LAST_WEEK_DATES);
        assertThat(countOf(reply, " - Mon Oct 26, 2026 to Sun Nov 1, 2026: rejected")).isEqualTo(2);
        assertThat(reply).doesNotContain("Mon Oct 19, 2026 to Sun Oct 25, 2026", "Nov 3, 2026", "approved,", "no recorded");
        // APPROVED + submitted last week: nothing (B, the approved one covering last week, was submitted Nov 3).
        String approved = "get_team_timesheets|{\"status\":\"APPROVED\",\"period\":\"WEEK\",\"relative\":\"LAST\"}";
        String none = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("timesheets were", approved))
                .ask("Which approved timesheets were submitted last week?").text();
        assertThat(none).startsWith("I don't see any approved timesheets for your organization submitted " + LAST_WEEK_DATES + ".")
                .doesNotContain("Nina Park", "Paul Kent", "In other statuses");
        // The decision named by the event and the period: rejected last week is D only, never A, B, C or E.
        String rejectedLastWeek = datedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("timesheets were", LAST_WEEK_TEAM))
                .ask("Which timesheets were rejected last week?").text();
        assertThat(rejectedLastWeek).startsWith("2 rejected (waiting for the employee to correct and resubmit) timesheets for your organization rejected " + LAST_WEEK_DATES + ":");
        assertThat(countOf(rejectedLastWeek, "rejected on Sat Oct 31, 2026")).isEqualTo(2);
        assertThat(rejectedLastWeek).doesNotContain("Mon Oct 12, 2026 to", "Mon Oct 19, 2026 to", "Mon Oct 5, 2026 to",
                "approved,", "no recorded review date");
    }

    @Test
    void ownEventRecordsAndUnknownDatesAreCountedExactly() {
        String submitted = datedChat(WaviEvaluationWorld.EMPLOYEE, "LOW", Map.of())
                .ask("Which of my timesheets were submitted last week?").text();
        // Exactly two lines (A, D), each with its submission date; every own record has a submission date.
        assertThat(countOf(submitted, "\n- ")).isEqualTo(2);
        assertThat(submitted).doesNotContain("no recorded");
        String approved = datedChat(WaviEvaluationWorld.EMPLOYEE, "LOW", Map.of())
                .ask("Which of my timesheets were approved last week?").text();
        // One line (C), and E reported as unknown - not a zero, not a date.
        assertThat(countOf(approved, "\n- ")).isEqualTo(1);
        assertThat(approved).contains("1 timesheet of yours has no recorded review date, so it isn't included.")
                .doesNotContain("approved on Mon Oct 12", "Oct 5, 2026 to");
    }

    // === Unresolved fallback: never an unrelated answer, never a policy search for a records question ================

    private static boolean retrieved(Conversation chat) {
        return Mockito.mockingDetails(chat.world.retrieval).getInvocations().stream()
                .anyMatch(call -> call.getMethod().getName().equals("retrieve"));
    }

    /** A general (non-router) Claude answer was generated in this conversation. */
    private static boolean generalAnswer(Conversation chat) {
        return Mockito.mockingDetails(chat.world.claude).getInvocations().stream()
                .anyMatch(call -> call.getMethod().getName().startsWith("chat"));
    }

    private static Conversation unavailableRouter(WaviEvaluationWorld.Person person) {
        WaviEvaluationWorld.Options down = routedOptions();
        down.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        Conversation chat = new Conversation(person, down);
        stubScopes(chat);
        return chat;
    }

    private static final List<String> EMPLOYEE_REFUSALS = List.of("available only to HR and Company Admin accounts",
            "I can only look up your own Waypoint records", "I can only show your own");

    @Test
    void anEmployeesQuestionAboutOtherPeoplesTimesheetsIsRefusedInEveryRouterState() {
        String question = "Which employees have pending timesheets?";
        List<Conversation> chats = List.of(abstaining(WaviEvaluationWorld.EMPLOYEE),
                routedChat(WaviEvaluationWorld.EMPLOYEE, "MEDIUM", Map.of("pending timesheets",
                        "get_review_queue|{\"queue\":\"TIMESHEETS\",\"detail\":\"LIST\"}")),
                routedChat(WaviEvaluationWorld.EMPLOYEE, "HIGH", Map.of("pending timesheets",
                        "get_review_queue|{\"queue\":\"TIMESHEETS\",\"detail\":\"LIST\"}")),
                unavailableRouter(WaviEvaluationWorld.EMPLOYEE));
        for (Conversation chat : chats) {
            String reply = chat.ask(question).text();
            assertThat(EMPLOYEE_REFUSALS).as(reply).anyMatch(reply::contains);
            assertThat(reply).doesNotContain("Sowmya Grandhi", "Sam Coder", "General guidance", "policy");
            assertThat(retrieved(chat)).as(reply).isFalse();
            assertThat(generalAnswer(chat)).as(reply).isFalse();
        }
    }

    @Test
    void aBareYesWithNothingToConfirmIsNeverSearchedInPolicies() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.ADMIN)) {
            Conversation chat = abstaining(person);
            chat.ask("What is my employee ID?");
            Mockito.clearInvocations(chat.world.retrieval, chat.world.claude);
            String reply = chat.ask("Yes").text();
            assertThat(reply).as(person.role().name()).startsWith("I'm not sure what that refers to, so I haven't looked anything up.");
            assertThat(retrieved(chat)).isFalse();
            assertThat(generalAnswer(chat)).isFalse();
        }
    }

    @Test
    void aRejectedOrganizationDecisionNeverBecomesTheUsersOwnTimesheets() {
        // The router names the team tool with an invalid argument: the decision is rejected, never executed.
        String rejected = "get_team_timesheets|{\"status\":\"NOT_A_STATUS\",\"period\":\"WEEK\",\"relative\":\"LAST\"}";
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("submitted timesheets", rejected));
        stubTeamHours(admin);
        String reply = admin.ask("Who submitted timesheets last week?").text();
        assertThat(reply).startsWith("4 timesheets for your organization submitted last week")
                .doesNotContain(OWN_ADMIN, "nothing of yours");
        assertThat(retrieved(admin)).isFalse();
        Conversation hr = routedChat(WaviEvaluationWorld.HR, "HIGH", Map.of("submitted timesheets", rejected));
        stubTeamHours(hr);
        assertThat(hr.ask("Who submitted timesheets last week?").text())
                .startsWith("I don't see any timesheets for your review scope submitted last week")
                .doesNotContain("of yours");
    }

    @Test
    void recordQuestionsNoRouteAnswersGetAClarificationThatKeepsTheirSubjectNotAPolicySearch() {
        Map<WaviEvaluationWorld.Person, String> examples = Map.of(
                WaviEvaluationWorld.HR, "Which of my direct reports have pending requests?",
                WaviEvaluationWorld.ADMIN, "Which employees in my organization have pending requests?");
        for (var entry : examples.entrySet()) {
            for (Conversation chat : List.of(abstaining(entry.getKey()), unavailableRouter(entry.getKey()))) {
                String reply = chat.ask("Which requests are overdue?").text();
                assertThat(reply).as(entry.getKey().role().name()).satisfiesAnyOf(
                        text -> assertThat(text).startsWith("I couldn't work out exactly which requests you mean, so I "
                                + "haven't looked anything up.").contains(entry.getValue()),
                        text -> assertThat(text).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY));
                assertThat(retrieved(chat)).isFalse();
                assertThat(generalAnswer(chat)).isFalse();
            }
        }
        // An Employee's question about other people's records: their own only, said - never a policy search.
        Conversation employee = abstaining(WaviEvaluationWorld.EMPLOYEE);
        assertThat(employee.ask("Which people have stale requests?").text()).contains("I can only look up your own Waypoint records");
        assertThat(retrieved(employee)).isFalse();
        // Every operational question at LOW, for every role: answered in scope or clarified, never searched in policies.
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.ADMIN)) {
            for (String question : List.of("Which employees have pending timesheets?", "Who submitted timesheets last week?",
                    "How many timesheets are waiting?", "Which requests are overdue?", "List the approvals that are pending")) {
                Conversation chat = abstaining(person);
                String reply = chat.ask(question).text();
                assertThat(retrieved(chat)).as(person.role() + " " + question).isFalse();
                assertThat(generalAnswer(chat)).as(person.role() + " " + question).isFalse();
                assertThat(reply).as(person.role() + " " + question).doesNotContain("General guidance");
            }
        }
    }

    @Test
    void realPolicyQuestionsStillUseAuthorizedPolicyRetrievalInEveryRouterState() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.HR,
                WaviEvaluationWorld.ADMIN)) {
            List<Conversation> chats = List.of(abstaining(person), unavailableRouter(person),
                    routedChat(person, "HIGH", Map.of("leave", "policy_question|{}", "policy", "policy_question|{}")),
                    routedChat(person, "MEDIUM", Map.of("leave", "policy_question|{}", "policy", "policy_question|{}")));
            for (Conversation chat : chats) {
                String leave = chat.ask("How many days of annual leave do I get?").text();
                assertThat(leave).as(person.role().name()).contains("1.5 days of annual leave per month");
                assertThat(retrieved(chat)).as(person.role().name()).isTrue();
            }
            Conversation timesheetPolicy = abstaining(person);
            String rule = timesheetPolicy.ask("What is the timesheet submission policy?").text();
            assertThat(retrieved(timesheetPolicy)).as(person.role().name()).isTrue();
            assertThat(rule).doesNotStartWith("I couldn't work out exactly");
        }
    }

    // === RC-A: whose records - a Company Admin's question is never their own unless they say so ===================

    /** The live wrong decision for an Admin's hours question: their own timesheets. */
    private static final String OWN_HOURS_DECISION = "get_my_timesheets|{\"period\":\"WEEK\",\"relative\":\"LAST\",\"detail\":\"HOURS\"}";

    private record Routed(String text, List<String> tools) { }

    /** Every tool the layer ran or answered with during one question. */
    private static Routed askRouted(Conversation chat, String question) {
        List<String> tools = new ArrayList<>();
        if (chat.world.service.toolLayer() != null) {
            chat.world.service.toolLayer().observe(outcome -> tools.add(outcome.tool() == null ? "none" : outcome.tool()));
        }
        return new Routed(chat.ask(question).text(), tools);
    }

    private static List<Conversation> everyRouterState(WaviEvaluationWorld.Person person, Map<String, String> routes) {
        Conversation high = routedChat(person, "HIGH", routes);
        Conversation medium = routedChat(person, "MEDIUM", routes);
        Conversation low = abstaining(person);
        WaviEvaluationWorld.Options down = routedOptions();
        down.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        Conversation unavailable = new Conversation(person, down);
        stubScopes(unavailable);
        List<Conversation> all = List.of(high, medium, low, unavailable);
        all.forEach(WaviContinuationTest::stubTeamHours);
        return all;
    }

    @Test
    void anAdminsQuestionAboutANamedEmployeeIsThatEmployeeNeverTheAdminsOwnRecords() {
        Map<String, String> routes = Map.of("hours did", OWN_HOURS_DECISION);
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.ADMIN, routes)) {
            // Nobody called Priya in the Admin's organization: said - not the Admin's own timesheets.
            Routed unknown = askRouted(chat, "How many hours did Priya log last week?");
            assertThat(unknown.text()).isEqualTo(MyHrChatService.PERSON_NOT_IN_SCOPE_ADMIN);
            assertThat(unknown.tools()).doesNotContain("get_my_timesheets", "list_my_timesheets");
        }
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.ADMIN, routes)) {
            // An employee in scope, typed in lower case: their hours, for last week.
            Routed sam = askRouted(chat, "How many hours did sam log last week?");
            assertThat(sam.text()).startsWith("Hours recorded for Sam Coder covering last week (Mon Oct 26, 2026 to Sun Nov 1, 2026)")
                    .doesNotContain(OWN_ADMIN);
            assertThat(sam.tools()).doesNotContain("get_my_timesheets", "list_my_timesheets");
        }
        // Two people with the same first name: asked which one, nothing guessed.
        Conversation ambiguous = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(ambiguous);
        Mockito.when(ambiguous.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(List.of(
                person("e2", "Sam Coder", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2026, 11, 1), null),
                person("e9", "Sam Rivers", "EMPLOYEE", "QA Engineer", java.time.LocalDate.of(2025, 3, 1), null)));
        assertThat(ambiguous.ask("How many hours did Sam log last week?").text())
                .startsWith("More than one person matches: Sam Coder; Sam Rivers. Which one do you mean?");
    }

    @Test
    void anAdminsOrganizationComparisonIsNeverTheirOwnTimesheets() {
        // The live wrong decision (get_my_timesheets) is repaired to the organization's hours comparison.
        Conversation repaired = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("compare", OWN_HOURS_DECISION));
        stubTeamHours(repaired);
        Routed compared = askRouted(repaired, "Compare this week's submitted hours with last week's");
        assertThat(compared.tools()).contains("analyze_team_hours").doesNotContain("get_my_timesheets");
        assertThat(compared.text()).doesNotContain(OWN_ADMIN, "no hours of yours");
        // A router that chooses the comparison itself.
        Conversation direct = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("compare",
                "analyze_team_hours|{\"window\":\"THIS_WEEK\",\"analysis\":\"COMPARE\"}"));
        stubTeamHours(direct);
        assertThat(askRouted(direct, "Compare this week's submitted hours with last week's").tools()).contains("analyze_team_hours");
        // No router decision (LOW or unavailable): a short re-ask in the organization's scope - never the Admin's own.
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.ADMIN, Map.of()).subList(2, 4)) {
            Routed unclear = askRouted(chat, "Compare this week's submitted hours with last week's");
            assertThat(unclear.text()).startsWith("I couldn't work out that hours question reliably")
                    .contains("in my organization").doesNotContain(OWN_ADMIN, "no hours of yours");
            assertThat(unclear.tools()).doesNotContain("get_my_timesheets");
        }
    }

    @Test
    void myTimesheetsAndMyOrganizationAreDifferentScopesForAnAdmin() {
        VerifiedMyHrActor admin = new Conversation(WaviEvaluationWorld.ADMIN).world.actor;
        Conversation chat = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(chat);
        Map<String, MyHrChatService.RecordScope> expected = new java.util.LinkedHashMap<>();
        expected.put("Show my timesheets", MyHrChatService.RecordScope.OWN);
        expected.put("How many hours did I log last week?", MyHrChatService.RecordScope.OWN);
        expected.put("Show all employees in my organization", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("Show my organization's employees", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("Show my team's pending timesheets", MyHrChatService.RecordScope.TEAM);
        expected.put("Compare this week's submitted hours with last week's", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("Who has pending approvals in our company?", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("Who are the inactive employees?", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("How many hours did Priya work last week?", MyHrChatService.RecordScope.PERSON);
        expected.put("How many hours did sam log last week?", MyHrChatService.RecordScope.PERSON);
        expected.put("Was last week's timesheet approved?", MyHrChatService.RecordScope.ORGANIZATION);
        for (var entry : expected.entrySet()) {
            String question = entry.getKey();
            assertThat(chat.world.service.resolveScope(chat.world.actor, question.toLowerCase(java.util.Locale.ROOT), question))
                    .as(question).isEqualTo(entry.getValue());
        }
        // "My timesheets" is honoured as the Admin's own - who has none - and "my organization" is the organization.
        assertThat(chat.ask("Show my timesheets for last week").text()).startsWith(OWN_ADMIN);
        String organization = chat.ask("Who submitted timesheets last week?").text();
        assertThat(organization).startsWith("4 timesheets for your organization submitted last week").doesNotContain(OWN_ADMIN);
        String inactive = chat.ask("Who are the inactive employees?").text();
        assertThat(inactive).doesNotContain(OWN_ADMIN, "only look up your own", "available only to HR");
        assertThat(admin.role()).isEqualTo(UserRole.COMPANY_ADMIN);
    }

    @Test
    void hrKeepsSelfServiceAndResolvesOnlyPeopleInTheirScope() {
        Map<String, MyHrChatService.RecordScope> expected = new java.util.LinkedHashMap<>();
        Conversation hr = abstaining(WaviEvaluationWorld.HR);
        expected.put("Show my timesheets for last week", MyHrChatService.RecordScope.OWN);
        expected.put("Was last week's timesheet approved?", MyHrChatService.RecordScope.OWN);
        expected.put("How many hours did asha log last week?", MyHrChatService.RecordScope.PERSON);
        expected.put("How many hours did Priya log last week?", MyHrChatService.RecordScope.PERSON);
        expected.put("Show my team's timesheets", MyHrChatService.RecordScope.TEAM);
        for (var entry : expected.entrySet()) {
            String question = entry.getKey();
            assertThat(hr.world.service.resolveScope(hr.world.actor, question.toLowerCase(java.util.Locale.ROOT), question))
                    .as(question).isEqualTo(entry.getValue());
        }
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.HR, Map.of("hours did", OWN_HOURS_DECISION))) {
            // Their own records stay their own.
            assertThat(chat.ask("Show my timesheets for last week.").text()).isEqualTo("I don't see any timesheets of yours covering last week.");
            // A name outside their direct reports: said - never their own, never anyone outside the scope.
            Routed outside = askRouted(chat, "How many hours did Priya log last week?");
            assertThat(outside.text()).isEqualTo(MyHrChatService.PERSON_NOT_IN_SCOPE_HR);
            assertThat(outside.tools()).doesNotContain("get_my_timesheets");
            // A direct report by first name, in lower case: theirs (no submissions last week in this fixture).
            String asha = chat.ask("How many hours did asha log last week?").text();
            assertThat(asha).contains("Asha Rao").doesNotContain("of yours", "Sowmya Grandhi", "Sam Coder");
        }
    }

    @Test
    void employeesKeepTheirOwnRecordsAndNeverReachAnotherPersons() {
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.EMPLOYEE, Map.of("hours did", OWN_HOURS_DECISION))) {
            String own = chat.ask("Show my timesheets for last week.").text();
            assertThat(own).startsWith("Your timesheets covering last week (1):");
            // Another person's hours: refused - not their own hours instead, not the other person's.
            Routed other = askRouted(chat, "How many hours did Priya log last week?");
            assertThat(other.text()).containsAnyOf("I can only look up your own Waypoint records",
                    "available only to HR and Company Admin accounts").doesNotContain("Hours recorded for last week");
            assertThat(other.tools()).doesNotContain("get_my_timesheets", "analyze_team_hours");
            // A question with no owner is still their own (the self-service default).
            assertThat(chat.world.service.resolveScope(chat.world.actor, "was last week's timesheet approved",
                    "Was last week's timesheet approved?")).isEqualTo(MyHrChatService.RecordScope.OWN);
            // Organization isolation: the directory is never read for an Employee's question about another person.
            Mockito.verify(chat.world.employees, Mockito.never()).list(WaviEvaluationWorld.ADMIN.userId());
            Mockito.verify(chat.world.employees, Mockito.never()).list(WaviEvaluationWorld.HR.userId());
        }
    }

    // === RC-A review: named subjects win over incidental first person; a singular timesheet is never a broad list =====

    @Test
    void aNamedEmployeeIsTheSubjectEvenWithIncidentalFirstPersonOrMyOrganization() {
        Conversation scopeChat = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(scopeChat);
        Map<String, MyHrChatService.RecordScope> expected = new java.util.LinkedHashMap<>();
        expected.put("Can I see Priya's timesheets?", MyHrChatService.RecordScope.PERSON);
        expected.put("Show me Priya's hours.", MyHrChatService.RecordScope.PERSON);
        expected.put("How many hours did Priya log in my organization?", MyHrChatService.RecordScope.PERSON);
        expected.put("Can I see Sam's timesheets for last week?", MyHrChatService.RecordScope.PERSON);
        expected.put("Show my organization's timesheets.", MyHrChatService.RecordScope.ORGANIZATION);
        expected.put("Show my team's timesheets.", MyHrChatService.RecordScope.TEAM);
        expected.put("Show my timesheets.", MyHrChatService.RecordScope.OWN);
        for (var entry : expected.entrySet()) {
            String question = entry.getKey();
            assertThat(scopeChat.world.service.resolveScope(scopeChat.world.actor, question.toLowerCase(java.util.Locale.ROOT),
                    question)).as(question).isEqualTo(entry.getValue());
        }
        // Answers: never the Admin's own records for a named employee, in any router state.
        for (Conversation chat : everyRouterState(WaviEvaluationWorld.ADMIN, Map.of("priya", OWN_HOURS_DECISION))) {
            for (String question : List.of("Can I see Priya's timesheets?", "Show me Priya's hours.",
                    "How many hours did Priya log in my organization?")) {
                Routed reply = askRouted(chat, question);
                assertThat(reply.text()).as(question).doesNotContain(OWN_ADMIN, "no hours of yours", "nothing of yours");
                assertThat(reply.tools()).as(question).doesNotContain("get_my_timesheets", "list_my_timesheets");
            }
        }
        // An employee in scope, named with an incidental "I": their records.
        Conversation sam = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(sam);
        assertThat(sam.ask("Can I see Sam Coder's timesheets for last week?").text()).contains("Sam Coder")
                .doesNotContain(OWN_ADMIN, "Sowmya Grandhi");
        // "My organization's timesheets": the organization's, for an Admin.
        Conversation organization = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(organization);
        assertThat(organization.ask("Show my organization's timesheets for last week.").text())
                .contains("for your organization covering last week").doesNotContain(OWN_ADMIN);
    }

    @Test
    void aSingularTimesheetQuestionUsesTheEstablishedPersonOrAsksWhichNeverListsTheOrganization() {
        // No established reference, several timesheets cover last week: asked which - not listed, not the Admin's own.
        Conversation fresh = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(fresh);
        String ask = fresh.ask("Was last week's timesheet approved?").text();
        assertThat(ask).startsWith("Which employee's timesheet for last week do you mean?")
                .contains("3 timesheets in your organization cover that period")
                .doesNotContain(OWN_ADMIN, "Sowmya Grandhi -", "Sam Coder -");
        // An established person: their timesheet for last week, nobody else's.
        Conversation established = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(established);
        established.ask("Show Sowmya Grandhi's timesheets");
        String theirs = established.ask("Was last week's timesheet approved?").text();
        assertThat(theirs).contains("Sowmya Grandhi").contains("Mon Oct 26, 2026 to Sun Nov 1, 2026")
                .doesNotContain("Sam Coder", "Which employee's timesheet", OWN_ADMIN);
        // The established person's OTHER timesheets never stand in for last week's: the period is kept.
        Conversation earlier = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(earlier);
        earlier.ask("Show Sam Coder's timesheets");
        String samLastWeek = earlier.ask("Was last week's timesheet approved?").text();
        assertThat(samLastWeek).contains("Sam Coder", "covering last week").doesNotContain("Sowmya Grandhi", OWN_ADMIN,
                "Which employee's timesheet");
        // The plural question still lists every timesheet covering the period.
        Conversation plural = abstaining(WaviEvaluationWorld.ADMIN);
        stubTeamHours(plural);
        assertThat(plural.ask("Were last week's timesheets approved?").text()).contains("for your organization covering last week")
                .doesNotContain("Which employee's timesheet");
        // HR: the same rule in their scope; Employee: their own, unchanged.
        Conversation hr = abstaining(WaviEvaluationWorld.HR);
        stubTeamHours(hr);
        assertThat(hr.ask("Was last week's timesheet approved?").text()).doesNotContain("Which employee's timesheet", "Sam Coder");
        Conversation employee = abstaining(WaviEvaluationWorld.EMPLOYEE);
        assertThat(employee.ask("Was last week's timesheet approved?").text()).contains("Oct 26, 2026").doesNotContain("Which employee");
    }

    // === RC-B: an independent question is never a follow-up; a real follow-up keeps context and takes new values =====

    private record Turned(String text, MyHrChatService.RouteStage stage, List<String> tools, boolean retrieved) { }

    private static Turned askTurn(Conversation chat, String question) {
        List<String> tools = new ArrayList<>();
        if (chat.world.service.toolLayer() != null) {
            chat.world.service.toolLayer().observe(outcome -> tools.add(outcome.tool() + outcome.arguments()));
        }
        Mockito.clearInvocations(chat.world.retrieval);
        Answer answer = chat.ask(question);
        boolean retrieved = Mockito.mockingDetails(chat.world.retrieval).getInvocations().stream()
                .anyMatch(call -> call.getMethod().getName().equals("retrieve"));
        return new Turned(answer.text(), answer.stage(), tools, retrieved);
    }

    private static Conversation contextChat(WaviEvaluationWorld.Person person) {
        Conversation chat = abstaining(person);
        stubTeamHours(chat);
        return chat;
    }

    @Test
    void aTimeExpressionIsNotAReferenceBackButARealReferenceStillIs() {
        // "this month" / "this week" are times; "that timesheet" / "this one" / "those" still refer back.
        assertThat(WaviQuestionFrame.of("Show all rejected requests this month.").contextual()).isFalse();
        assertThat(WaviQuestionFrame.of("Show approved requests this week").contextual()).isFalse();
        assertThat(WaviQuestionFrame.of("When was that timesheet approved?").contextual()).isTrue();
        assertThat(WaviQuestionFrame.of("Show me this one").contextual()).isTrue();
        assertThat(WaviQuestionFrame.of("What about those from last week?").contextual()).isTrue();
    }

    @Test
    void scenarioA_anIndependentRejectedQuestionNeverRepeatsThePendingApprovals() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            Conversation chat = contextChat(reviewer);
            chat.ask("What needs my approval?");
            Turned rejected = askTurn(chat, "Show all rejected requests this month.");
            // Not a follow-up of the approvals answer: no pending list, no "waiting for", no continuation of it.
            assertThat(rejected.text()).as(reviewer.role().name()).doesNotContain("waiting for", "Waiting for you",
                    "to review", "Sowmya Grandhi:", "Asha Rao:");
            // Independent: exactly the reply the same question gets in a fresh conversation, so the pending context
            // played no part (the FRAME-stage limitation is the pre-routing capability check, not a frame follow-up).
            Turned fresh = askTurn(contextChat(reviewer), "Show all rejected requests this month.");
            assertThat(rejected.text()).as(reviewer.role().name()).isEqualTo(fresh.text());
            assertThat(rejected.stage()).as(reviewer.role().name()).isEqualTo(fresh.stage());
            // No tool lists rejected requests of every kind: the limitation, keeping the status and period, never
            // asking for them again, and never claiming none were rejected.
            assertThat(rejected.text()).startsWith("I can't list rejected requests of every kind in chat")
                    .contains("rejected this month", "that doesn't mean none were")
                    .doesNotContain("status or period", "the status", "I don't see any rejected");
            assertThat(rejected.tools()).isEmpty();
            assertThat(rejected.retrieved()).isFalse();
        }
    }

    @Test
    void scenarioB_anExplicitApprovedStatusAndPeriodReplaceThePendingContext() {
        Conversation admin = contextChat(WaviEvaluationWorld.ADMIN);
        admin.ask("Show pending timesheets.");
        Turned approved = askTurn(admin, "Show approved timesheets last week.");
        // The organization's APPROVED timesheets covering LAST week - not the pending queue for last week.
        assertThat(approved.text()).startsWith("1 approved timesheet for your organization covering last week (Mon Oct 26, 2026 to Sun Nov 1, 2026):")
                .contains("Sowmya Grandhi - Mon Oct 26, 2026 to Sun Nov 1, 2026: approved")
                .doesNotContain("waiting for review", "Sam Coder");
        // HR asks with no owner: their own (the HR self-service default), approved, for last week.
        Conversation hr = contextChat(WaviEvaluationWorld.HR);
        hr.ask("Show pending timesheets.");
        Turned hrApproved = askTurn(hr, "Show approved timesheets last week.");
        assertThat(hrApproved.text()).doesNotContain("waiting for your review");
        assertThat(hrApproved.tools()).allMatch(tool -> !tool.startsWith("get_review_queue"));
    }

    @Test
    void scenarioC_aRealFollowUpKeepsThePersonAndTakesTheNewStatusAndPeriod() {
        Conversation admin = contextChat(WaviEvaluationWorld.ADMIN);
        admin.ask("Show Sam Coder's timesheets.");
        Turned adminRejected = askTurn(admin, "Were any rejected last month?");
        assertThat(adminRejected.text()).startsWith("I don't see any rejected").contains("for Sam Coder", "rejected last month")
                .doesNotContain("Sowmya Grandhi");
        Conversation hr = contextChat(WaviEvaluationWorld.HR);
        hr.ask("Show Asha Rao's timesheets.");
        assertThat(askTurn(hr, "Were any rejected last month?").text()).contains("for Asha Rao", "rejected last month")
                .doesNotContain("Ravi Teja", "Sowmya Grandhi");
    }

    @Test
    void scenarioD_aPeriodFollowUpToTheWaitingWorkAppliesThePeriod() {
        Conversation admin = contextChat(WaviEvaluationWorld.ADMIN);
        admin.ask("Who is waiting for my approval?");
        Turned lastWeek = askTurn(admin, "What about those from last week?");
        // The waiting timesheets for last week (by work period), and plainly that requests can't be date-filtered.
        assertThat(lastWeek.text()).contains("waiting for review in your organization, with a work period overlapping last week")
                .contains("Sam Coder").contains("can't be filtered by date in chat")
                .doesNotContain("Which one do you mean", "Sowmya Grandhi - Mon Nov 2, 2026");
        assertThat(lastWeek.retrieved()).isFalse();
    }

    @Test
    void scenarioE_eachJoinedQuestionUsesItsOwnPeriod() {
        Map<String, String> routes = Map.of("joined", "find_people|{\"filter\":\"JOINED\"}");
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", routes);
        stubTeamHours(admin);
        Turned thisMonth = askTurn(admin, "Show employees who joined this month.");
        Turned lastMonth = askTurn(admin, "Who joined last month?");
        // November (Sam Coder, Nov 1) then October (Sowmya Grandhi, Oct 20) - the second never inherits November.
        assertThat(thisMonth.text()).contains("Sam Coder").doesNotContain("Sowmya Grandhi");
        assertThat(lastMonth.text()).contains("Sowmya Grandhi").doesNotContain("Sam Coder");
        assertThat(lastMonth.tools()).anyMatch(tool -> tool.startsWith("find_people"));
    }

    @Test
    void scenariosFtoH_followUpsKeepTheirContextAndAPolicyQuestionLeavesIt() {
        // F: "which one ... most recently" continues the pending list: the newest waiting submission.
        Conversation f = contextChat(WaviEvaluationWorld.ADMIN);
        f.ask("Show all pending requests.");
        assertThat(askTurn(f, "Which one was submitted most recently?").text())
                .startsWith("The most recently submitted timesheet awaiting review in your organization is Sowmya Grandhi's");
        // G: "what about approved ones?" keeps the team timesheets and replaces the status.
        Conversation g = contextChat(WaviEvaluationWorld.ADMIN);
        g.ask("Show my team's pending timesheets.");
        assertThat(askTurn(g, "What about approved ones?").text()).startsWith("1 approved timesheet for your organization")
                .doesNotContain("awaiting review");
        // H: a policy question after a timesheet list is a policy question - authorized policy retrieval, no records.
        Conversation h = contextChat(WaviEvaluationWorld.ADMIN);
        h.ask("Show pending timesheets.");
        Turned policy = askTurn(h, "What is our leave policy?");
        assertThat(policy.retrieved()).isTrue();
        assertThat(policy.text()).contains("1.5 days of annual leave").doesNotContain("Sam Coder", "Sowmya Grandhi");
        // Employee: their own context only; the same independent question is never another person's list.
        Conversation employee = contextChat(WaviEvaluationWorld.EMPLOYEE);
        employee.ask("Show my timesheets.");
        assertThat(askTurn(employee, "Show all rejected requests this month.").text()).doesNotContain("Sam Coder", "Sowmya Grandhi -");
    }

    // === RC-C fixture: people with account statuses, roles, titles and start dates; timesheets whose submission,
    // review and coverage dates differ. Today is 2026-11-05.

    private static com.waypoint.dto.myhr.EmployeeSummaryResponse member(String id, String name, String type, String title,
            java.time.LocalDate start, String manager, com.waypoint.enums.AccountStatus status) {
        return new com.waypoint.dto.myhr.EmployeeSummaryResponse(id, id.toUpperCase(), name, type, null, null, title, null,
                start, manager, status);
    }

    private static final List<com.waypoint.dto.myhr.EmployeeSummaryResponse> RCC_PEOPLE = List.of(
            member("c1", "Nina Park", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2026, 11, 2), "Hari Kumar",
                    com.waypoint.enums.AccountStatus.ACTIVE),
            member("c2", "Omar Haddad", "EMPLOYEE", "Software Engineer", java.time.LocalDate.of(2019, 3, 4), "Hari Kumar",
                    com.waypoint.enums.AccountStatus.ACTIVE),
            member("c3", "Lena Fox", "EMPLOYEE", "QA Engineer", java.time.LocalDate.of(2024, 6, 10), "Hari Kumar",
                    com.waypoint.enums.AccountStatus.INACTIVE),
            member("c4", "Raj Malik", "EMPLOYEE", "Developer", java.time.LocalDate.of(2025, 1, 6), null,
                    com.waypoint.enums.AccountStatus.BLOCKED),
            member("c5", "Meera Iyer", "HR", "HR Manager", java.time.LocalDate.of(2016, 8, 1), null,
                    com.waypoint.enums.AccountStatus.ACTIVE),
            member("c6", "Tomas Berg", "HR", "HR Manager", java.time.LocalDate.of(2021, 2, 1), null,
                    com.waypoint.enums.AccountStatus.ACTIVE));

    private static com.waypoint.dto.myhr.TimesheetResponse rccSheet(String id, String userId, String name, String manager,
            java.time.LocalDate start, com.waypoint.enums.TimesheetStatus status, java.time.LocalDateTime submitted,
            java.time.LocalDateTime reviewed) {
        return new com.waypoint.dto.myhr.TimesheetResponse(id, userId, userId, name, UserRole.EMPLOYEE, manager, null,
                "Hari Kumar", start, start.plusDays(6), List.of(), java.math.BigDecimal.valueOf(40), List.of(), status,
                submitted, submitted, submitted, reviewed == null ? null : manager, reviewed, null, null);
    }

    /**
     * Coverage vs submission: T1 covers the NEWEST period (Nov 2-8) but was submitted EARLIEST this month (Nov 1 08:00);
     * T2 covers Oct 26 - Nov 1 and was submitted LAST (Nov 4 16:00); T3 covers Oct 19-25, submitted Nov 3 09:00 and
     * approved Nov 4; T4 submitted Oct 28 (last month), still pending - the OLDEST pending submission.
     */
    private static void stubRcc(Conversation chat) {
        String hr = WaviEvaluationWorld.HR.userId();
        var submitted = com.waypoint.enums.TimesheetStatus.SUBMITTED;
        var records = List.of(
                rccSheet("T1", "c1", "Nina Park", hr, java.time.LocalDate.of(2026, 11, 2), submitted,
                        java.time.LocalDateTime.of(2026, 11, 1, 8, 0), null),
                rccSheet("T2", "c2", "Omar Haddad", hr, java.time.LocalDate.of(2026, 10, 26), submitted,
                        java.time.LocalDateTime.of(2026, 11, 4, 16, 0), null),
                rccSheet("T3", "c3", "Lena Fox", hr, java.time.LocalDate.of(2026, 10, 19), com.waypoint.enums.TimesheetStatus.APPROVED,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), java.time.LocalDateTime.of(2026, 11, 4, 10, 0)),
                rccSheet("T4", "c4", "Raj Malik", "mgr-other", java.time.LocalDate.of(2026, 10, 12), submitted,
                        java.time.LocalDateTime.of(2026, 10, 28, 9, 0), null));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(records);
        Mockito.when(chat.world.employees.list(WaviEvaluationWorld.ADMIN.userId())).thenReturn(RCC_PEOPLE);
        // HR's scope: their active direct reports (Nina Park, Omar Haddad).
        Mockito.when(chat.world.employees.list(hr)).thenReturn(List.of(RCC_PEOPLE.get(0), RCC_PEOPLE.get(1)));
    }

    private static final Map<String, String> RCC_ROUTES = Map.of(
            "most recent timesheet", "get_team_timesheets|{}",
            "submitted first this month", "get_team_timesheets|{\"period\":\"MONTH\",\"relative\":\"THIS\"}",
            "joined", "find_people|{\"filter\":\"JOINED\"}", "longest", "find_people|{\"filter\":\"JOINED\"}",
            "active employees", "get_people_summary|{}", "hr users", "get_people_summary|{}",
            "designation", "find_people|{\"filter\":\"JOB_TITLE\"}", "department", "find_people|{\"filter\":\"DEPARTMENT\"}",
            "oldest", "get_my_pending_work|{}");

    private static Turned askRcc(WaviEvaluationWorld.Person person, String mode, String question) {
        Conversation chat = mode.equals("LOW") ? abstaining(person) : routedChat(person, "HIGH", RCC_ROUTES);
        stubRcc(chat);
        return askTurn(chat, question);
    }

    @Test
    void theLatestOrEarliestSubmissionIsOneRecordChosenBySubmissionTimeNeverByPeriod() {
        for (String mode : List.of("LOW", "HIGH")) {
            // T2 (Omar Haddad) was submitted LAST (Nov 4 16:00) though T1 (Nina Park) covers the newer period.
            Turned latest = askRcc(WaviEvaluationWorld.ADMIN, mode, "Who submitted the most recent timesheet?");
            assertThat(latest.text()).as(mode).startsWith("The most recently submitted timesheet in your organization is Omar Haddad's")
                    .contains("submitted Wed Nov 4, 2026 at 16:00").doesNotContain("Nina Park -", "4 timesheets for");
            // This month by SUBMISSION date: T1 (Nov 1 08:00) first; T4 (Oct 28) is last month and never counted.
            Turned first = askRcc(WaviEvaluationWorld.ADMIN, mode, "Which timesheet was submitted first this month?");
            assertThat(first.text()).as(mode).startsWith("The earliest submitted timesheet this month")
                    .contains("Nina Park's", "submitted Sun Nov 1, 2026 at 08:00", "It is one of 3 matching submissions")
                    .doesNotContain("Raj Malik", "Which employee's timesheet");
            // HR: only their direct reports' (Raj Malik's, another manager's, is never chosen).
            Turned hr = askRcc(WaviEvaluationWorld.HR, mode, "Who submitted the most recent timesheet?");
            assertThat(hr.text()).as(mode).startsWith("The most recently submitted timesheet in your review scope is Omar Haddad's")
                    .doesNotContain("Raj Malik", "Lena Fox");
            // Employee: not another person's submission.
            assertThat(askRcc(WaviEvaluationWorld.EMPLOYEE, mode, "Who submitted the most recent timesheet?").text()).as(mode)
                    .doesNotContain("Omar Haddad", "Nina Park");
        }
    }

    @Test
    void peopleCountsApplyTheStoredAccountStatusAndRoleTheQuestionNames() {
        for (String mode : List.of("LOW", "HIGH")) {
            // Active Employee accounts: Nina Park and Omar Haddad - not Lena Fox (inactive), Raj Malik (blocked) or HR.
            assertThat(askRcc(WaviEvaluationWorld.ADMIN, mode, "How many active employees do we have?").text()).as(mode)
                    .isEqualTo("There are 4 active HR and Employee accounts in your organization.");
            assertThat(askRcc(WaviEvaluationWorld.ADMIN, mode, "How many HR users do we have?").text()).as(mode)
                    .isEqualTo("There are 2 HR users in your organization.");
            // HR: their scope is active direct reports - counted there, and inactive ones are not claimed.
            assertThat(askRcc(WaviEvaluationWorld.HR, mode, "How many active employees do we have?").text()).as(mode)
                    .isEqualTo("There are 2 active HR and Employee accounts among your active direct reports.");
            // Employee: no people aggregate.
            assertThat(askRcc(WaviEvaluationWorld.EMPLOYEE, mode, "How many active employees do we have?").text()).as(mode)
                    .doesNotContain("There are 2", "Nina Park");
        }
        // Answered by the deterministic people-count route (the shared account-status filter) before semantic routing:
        // the exact organization-scoped count, with no router call and no tool needed.
        Conversation inactiveChat = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", RCC_ROUTES);
        stubRcc(inactiveChat);
        Turned inactive = askTurn(inactiveChat, "How many inactive employees do we have?");
        assertThat(inactive.text()).isEqualTo("There is 1 inactive HR and Employee account in your organization.");
        assertThat(routerCalls(inactiveChat)).isZero();
        assertThat(askRcc(WaviEvaluationWorld.HR, "HIGH", "How many inactive employees do we have?").text())
                .startsWith("Your scope is your active direct reports, so I can't count inactive accounts.");
        // A count with no status or role named keeps the full summary.
        assertThat(askRcc(WaviEvaluationWorld.ADMIN, "LOW", "How many employees do we have?").text())
                .startsWith("There are 6 people in your organization");
    }

    @Test
    void joinOrderGroupingDepartmentsAndOldestPendingAnswerTheQuestionOrSayWhyNot() {
        // Joined most recently / longest serving: one person each, by start date, in the role's scope.
        assertThat(askRcc(WaviEvaluationWorld.ADMIN, "HIGH", "Who joined the company most recently?").text())
                .isEqualTo("The most recent joiner in your organization is Nina Park (Software Engineer), joined 2026-11-02.");
        assertThat(askRcc(WaviEvaluationWorld.ADMIN, "HIGH", "Who has worked here the longest?").text())
                .isEqualTo("The earliest joiner in your organization is Meera Iyer (HR Manager), joined 2016-08-01.");
        assertThat(askRcc(WaviEvaluationWorld.HR, "HIGH", "Who has worked here the longest?").text())
                .contains("Omar Haddad").doesNotContain("Meera Iyer");
        // Grouped by designation: the existing by-title breakdown of everyone in scope - never "couldn't match".
        String grouped = askRcc(WaviEvaluationWorld.ADMIN, "HIGH", "Show employees grouped by designation.").text();
        assertThat(grouped).startsWith("People in your organization (6 in total):").contains("By job title",
                "Software Engineer", "HR Manager", "QA Engineer", "Developer").doesNotContain("couldn't match");
        // Departments are not recorded: said, not answered with something else.
        assertThat(askRcc(WaviEvaluationWorld.ADMIN, "HIGH", "How many employees are in each department?").text())
                .startsWith("Waypoint doesn't record departments");
        // The oldest pending request: the overview can't order items - a limitation, never the counts as an answer.
        for (String mode : List.of("LOW", "HIGH")) {
            for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
                Turned oldest = askRcc(reviewer, mode, "Which pending request is the oldest?");
                assertThat(oldest.text()).as(mode + " " + reviewer.role()).startsWith("I can show what is waiting, but not pick the oldest item")
                        .doesNotContain("Waiting for you");
            }
        }
    }

    // === RC-D: semantic-router limit or outage - the fallback keeps the question, never answers something else ======

    /** A test clock that can be moved forward (router windows and circuit breakers). */
    private static final class MovingClock extends java.time.Clock {
        java.time.Instant now = WaviEvaluationWorld.NOW;
        @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public java.time.Instant instant() { return now; }
    }

    private static WaviSemanticRouting.Settings rcdSettings(int userLimit, int circuitFailures) {
        WaviSemanticRouting.Settings d = WaviSemanticRouting.Settings.defaults();
        return new WaviSemanticRouting.Settings(d.maxQuestionChars(), d.maxOutputTokens(), d.maxAttempts(), d.totalBudget(),
                d.effort(), userLimit, d.userWindow(), d.dailyLimit(), d.cacheTtl(), d.cacheSize(), circuitFailures,
                d.circuitOpen());
    }

    /** A router that answers RC-C's simulated decisions while {@code up}, and throws "unavailable" otherwise. */
    private static Conversation switchable(WaviEvaluationWorld.Person person, java.util.concurrent.atomic.AtomicBoolean up,
                                           WaviSemanticRouting.Settings settings, java.time.Clock clock) {
        Conversation chat = routedChat(person, "HIGH", RCC_ROUTES);
        Mockito.doAnswer(call -> {
            if (!up.get()) throw new ClaudeChatClient.ClaudeUnavailableException();
            String text = call.<String>getArgument(1).toLowerCase(java.util.Locale.ROOT);
            String question = text.contains("current message") ? text.substring(text.lastIndexOf("current message")) : text;
            String key = RCC_ROUTES.keySet().stream().filter(question::contains)
                    .max(java.util.Comparator.comparingInt(String::length)).orElse(null);
            if (key == null) return WaviEvaluationWorld.routed(decision("clarify", "{}", "LOW"));
            String[] tool = RCC_ROUTES.get(key).split("\\|", 2);
            return WaviEvaluationWorld.routed(decision(tool[0], tool[1], "HIGH"));
        }).when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
        chat.world.service.useSemanticRouting(new WaviSemanticRouting(true,
                List.of(new WaviSemanticRouting.ClaudeProvider(chat.world.claude)), settings, clock));
        chat.world.service.usePayrollReadinessService(readinessFixture());
        stubTeamHours(chat);
        stubRcc(chat);
        return chat;
    }

    private static Conversation routerDown(WaviEvaluationWorld.Person person) {
        return switchable(person, new java.util.concurrent.atomic.AtomicBoolean(false), WaviSemanticRouting.Settings.defaults(),
                new MovingClock());
    }

    private static int routerCalls(Conversation chat) {
        return (int) Mockito.mockingDetails(chat.world.claude).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("routeJsonWithUsage")).count();
    }

    private static final String OUTAGE = "language understanding is temporarily unavailable";

    @Test
    void scenariosBEFIJ_withTheRouterDownFromTheStartEachQuestionKeepsItsSubjectScopeAndSelection() {
        // E: the filtered count, exactly - never the full people summary.
        assertThat(askTurn(routerDown(WaviEvaluationWorld.ADMIN), "How many active employees do we have?").text())
                .isEqualTo("There are 4 active HR and Employee accounts in your organization.");
        // F: one record chosen by submission time, in the organization - never the user's own records.
        assertThat(askTurn(routerDown(WaviEvaluationWorld.ADMIN), "Who submitted the most recent timesheet?").text())
                .startsWith("The most recently submitted timesheet in your organization is Omar Haddad's")
                .doesNotContain("Company Admin accounts don't submit");
        // I: an Employee never gets another person's records.
        Turned employee = askTurn(routerDown(WaviEvaluationWorld.EMPLOYEE), "Show Nina Park's timesheets");
        assertThat(employee.text()).isEqualTo("I can only look up your own Waypoint records, not another person's.");
        assertThat(employee.tools()).isEmpty();
        // J: HR never reaches outside their reporting scope (Raj Malik reports to another manager).
        Turned hr = askTurn(routerDown(WaviEvaluationWorld.HR), "Show Raj Malik's timesheets");
        assertThat(hr.text()).startsWith("I can't find that person among your active direct reports").doesNotContain("Oct 12");
        // B: an unrecognised first question says the router is unavailable - nothing looked up, nothing guessed.
        Turned unknown = askTurn(routerDown(WaviEvaluationWorld.ADMIN), "Who joined the company most recently?");
        assertThat(unknown.text()).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        assertThat(unknown.tools()).isEmpty();
        assertThat(unknown.retrieved()).isFalse();
    }

    @Test
    void scenarioG_rejectedRequestsAfterPendingApprovalsGetTheFocusedClarificationNotAnOutageOrThePendingList() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            Conversation chat = routerDown(reviewer);
            chat.ask("What needs my approval?");
            Turned rejected = askTurn(chat, "Show all rejected requests this month");
            // Identical to the abstaining router (RC-B scenario A): the capability limitation, status and period kept,
            // never re-asked, nothing pending repeated, no outage claimed.
            assertThat(rejected.text()).as(reviewer.role().name()).startsWith("I can't list rejected requests of every kind in chat")
                    .contains("rejected this month", "that doesn't mean none were")
                    .doesNotContain(OUTAGE, "Waiting for you", "waiting for", "status or period", "the status");
            assertThat(rejected.tools()).isEmpty();
            assertThat(rejected.retrieved()).isFalse();
        }
    }

    @Test
    void scenarioH_anHoursComparisonWithoutTheRouterIsALimitationNeverAnotherAnswer() {
        Turned compared = askTurn(routerDown(WaviEvaluationWorld.ADMIN), "Compare this week's submitted hours with last week's");
        assertThat(compared.text()).startsWith("I couldn't work out that hours question reliably, so I haven't looked anything up.")
                .doesNotContain("Waiting for you", "Company Admin accounts don't submit");
        assertThat(compared.tools()).isEmpty();
    }

    @Test
    void scenariosCD_theRouterFailingBetweenAQuestionAndItsFollowUpAndRecovering() {
        java.util.concurrent.atomic.AtomicBoolean up = new java.util.concurrent.atomic.AtomicBoolean(true);
        MovingClock clock = new MovingClock();
        Conversation admin = switchable(WaviEvaluationWorld.ADMIN, up, rcdSettings(30, 5), clock);
        Turned joined = askTurn(admin, "Who joined the company most recently?");
        assertThat(joined.stage()).isEqualTo(MyHrChatService.RouteStage.ROUTER);
        assertThat(joined.text()).startsWith("The most recent joiner in your organization is Nina Park");
        // C: down between the question and its follow-up - the follow-up keeps the established person and period.
        up.set(false);
        admin.ask("Show Omar Haddad's timesheets");
        String lastMonth = admin.ask("and last month?").text();
        assertThat(lastMonth).contains("Omar Haddad").doesNotContain(OUTAGE, "Nina Park", "Waiting for you");
        // An unrecognised question while down: the outage, said as such.
        assertThat(admin.ask("Who has worked here the longest?").text()).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        // D: recovered - the router answers again, with no stale failure carried over.
        up.set(true);
        assertThat(admin.ask("Who has worked here the longest?").text())
                .isEqualTo("The earliest joiner in your organization is Meera Iyer (HR Manager), joined 2016-08-01.");
    }

    @Test
    void scenariosAK_moreThanTheUserLimitInOneWindowNamesTheLimitKeepsDirectRoutesAndRecovers() {
        java.util.concurrent.atomic.AtomicBoolean up = new java.util.concurrent.atomic.AtomicBoolean(true);
        MovingClock clock = new MovingClock();
        // The production default limit (30 per 10 minutes), unchanged.
        Conversation admin = switchable(WaviEvaluationWorld.ADMIN, up, WaviSemanticRouting.Settings.defaults(), clock);
        for (int i = 1; i <= 30; i++) admin.ask("Could you look into item number " + i + " for me?");
        assertThat(routerCalls(admin)).isEqualTo(30);
        // K: the 31st distinct question in the window is not sent to the provider.
        Turned limited = askTurn(admin, "Who joined the company most recently?");
        assertThat(routerCalls(admin)).isEqualTo(30);
        assertThat(limited.text()).startsWith("You've asked a lot of new questions in the last few minutes")
                .contains("resets within 10 minutes", "I haven't looked anything up").doesNotContain(OUTAGE);
        assertThat(limited.tools()).isEmpty();
        // A: the long conversation keeps going - direct questions, counts and scoped selections still answer exactly.
        assertThat(admin.ask("How many active employees do we have?").text())
                .isEqualTo("There are 4 active HR and Employee accounts in your organization.");
        assertThat(admin.ask("Who submitted the most recent timesheet?").text())
                .startsWith("The most recently submitted timesheet in your organization is Omar Haddad's");
        admin.ask("What needs my approval?");
        Turned rejected = askTurn(admin, "Show all rejected requests this month");
        assertThat(rejected.text()).startsWith("I can't list rejected requests of every kind in chat")
                .contains("rejected this month").doesNotContain("Waiting for you", "status or period", "the status");
        assertThat(rejected.tools()).isEmpty();
        // Recovery: once the window has passed the router is asked again.
        clock.now = clock.now.plus(java.time.Duration.ofMinutes(11));
        assertThat(admin.ask("Who joined the company most recently?").text())
                .startsWith("The most recent joiner in your organization is Nina Park");
        assertThat(routerCalls(admin)).isEqualTo(31);
    }

    @Test
    void aRoutingCallThatNeverReachesAProviderDoesNotUseTheUsersQuota() {
        java.util.concurrent.atomic.AtomicBoolean up = new java.util.concurrent.atomic.AtomicBoolean(false);
        MovingClock clock = new MovingClock();
        // Limit 2; one failure opens the circuit for 60 seconds.
        Conversation admin = switchable(WaviEvaluationWorld.ADMIN, up, rcdSettings(2, 1), clock);
        assertThat(admin.ask("Who joined the company most recently?").text()).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        // While the circuit is open no provider is called, and those questions are not counted against the limit.
        for (int i = 0; i < 5; i++) admin.ask("Who has worked here the longest?");
        assertThat(routerCalls(admin)).isEqualTo(1);
        up.set(true);
        clock.now = clock.now.plus(java.time.Duration.ofSeconds(61));
        // The one failed call counted; the open-circuit ones did not, so the router is still available.
        assertThat(admin.ask("Who has worked here the longest?").text())
                .isEqualTo("The earliest joiner in your organization is Meera Iyer (HR Manager), joined 2016-08-01.");
        assertThat(routerCalls(admin)).isEqualTo(2);
    }

    @Test
    void eachRoutingFailureNamesItsOwnCause() {
        MyHrChatService service = routerDown(WaviEvaluationWorld.ADMIN).world.service;
        assertThat(service.routerFailureReply("user-limit")).startsWith("You've asked a lot of new questions");
        assertThat(service.routerFailureReply("daily-limit")).startsWith("Wavy has reached today's limit");
        assertThat(service.routerFailureReply("timeout")).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        assertThat(service.routerFailureReply("unavailable")).isEqualTo(MyHrChatService.ROUTER_UNAVAILABLE_REPLY);
        for (String limit : List.of("user-limit", "daily-limit")) {
            assertThat(service.routerFailureReply(limit)).doesNotContain(OUTAGE, "knowledge base");
        }
    }

    @Test
    void scenarioL_anEmbeddingRateLimitIsAKnowledgeFailureNeverARouterOne() {
        for (boolean routerUp : List.of(true, false)) {
            Conversation chat = switchable(WaviEvaluationWorld.ADMIN, new java.util.concurrent.atomic.AtomicBoolean(routerUp),
                    WaviSemanticRouting.Settings.defaults(), new MovingClock());
            // What KnowledgeRetrievalService returns after a Voyage HTTP 429 on the query embedding.
            Mockito.doReturn(new KnowledgeRetrievalService.RetrievalResult(KnowledgeRetrievalService.RetrievalStatus.UNAVAILABLE,
                    List.of(), 0)).when(chat.world.retrieval).retrieve(Mockito.any(), anyString());
            String reply = chat.ask("What is the leave policy?").text();
            assertThat(reply).as("router up: " + routerUp).startsWith("I can't check the approved company policies right now")
                    .doesNotContain(OUTAGE, "You've asked a lot", "took too long",
                    "1.5 days");
        }
    }

    // === Answer completeness: the exact question is answered, or its limitation is said - never a narrower answer ====

    private static final Map<String, String> ACV_ROUTES = Map.of(
            "all rejected requests", "get_my_pending_work|{}",
            "requests rejected", "get_team_timesheets|{\"status\":\"REJECTED\",\"period\":\"MONTH\",\"relative\":\"THIS\"}",
            "rejected timesheets covering", "get_team_timesheets|{\"status\":\"REJECTED\",\"period\":\"MONTH\",\"relative\":\"THIS\"}",
            "submitted after", "get_team_timesheets|{}",
            "most recent timesheet", "get_team_timesheets|{}",
            "active employees", "get_people_summary|{}",
            "needs my approval", "get_my_pending_work|{}");

    private static final List<String> ACV_MODES = List.of("LOW", "MEDIUM", "HIGH", "DOWN");
    private static final List<WaviEvaluationWorld.Person> ACV_ROLES = List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR,
            WaviEvaluationWorld.EMPLOYEE);

    private static Conversation acvChat(WaviEvaluationWorld.Person person, String mode) {
        Conversation chat = switch (mode) {
            case "LOW" -> abstaining(person);
            case "DOWN" -> routerDown(person);
            default -> routedChat(person, mode, ACV_ROUTES);
        };
        stubRcc(chat);
        return chat;
    }

    @Test
    void rejectedRequestsOfEveryKindKeepStatusAndPeriodAndSayTheLimitationNeverAPartialOrPendingAnswer() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : ACV_MODES) {
                for (boolean afterPending : List.of(false, true)) {
                    for (String question : List.of("Show all rejected requests this month.", "Show requests rejected this month.")) {
                        Conversation chat = acvChat(person, mode);
                        if (afterPending) chat.ask("What needs my approval?");
                        Turned turned = askTurn(chat, question);
                        String as = person.role() + " " + mode + " " + afterPending + " " + question;
                        // No tool ran: nothing partial (timesheets only) or substituted (pending) is shown as the answer.
                        assertThat(turned.tools()).as(as).isEmpty();
                        assertThat(turned.retrieved()).as(as).isFalse();
                        assertThat(turned.text()).as(as).contains("rejected this month")
                                .doesNotContain("Waiting for you", "waiting for review", "I don't see any rejected",
                                        "status or period", "the status", "In other statuses", "language understanding");
                        if (person == WaviEvaluationWorld.EMPLOYEE) {
                            assertThat(turned.text()).as(as).startsWith("I can't filter your requests by the date they were rejected");
                        } else {
                            assertThat(turned.text()).as(as).startsWith("I can't list rejected requests of every kind in chat, "
                                    + "or find them by the date they were rejected").contains("that doesn't mean none were",
                                    "Show rejected timesheets covering this month");
                        }
                    }
                }
            }
        }
    }

    @Test
    void aTimesheetCoverageQuestionKeepsItsExistingWorkPeriodAnswer() {
        for (String mode : ACV_MODES) {
            assertThat(askTurn(acvChat(WaviEvaluationWorld.ADMIN, mode), "Show rejected timesheets covering this month.").text())
                    .as(mode).startsWith("I don't see any rejected").contains("timesheets for your organization covering this month");
            assertThat(askTurn(acvChat(WaviEvaluationWorld.EMPLOYEE, mode), "Show rejected timesheets covering this month.").text())
                    .as(mode).isEqualTo("I don't see any rejected timesheets of yours covering this month.");
        }
    }

    @Test
    void aTimeOfDayComparisonIsALimitationThatKeepsTheDateAndTimeNeverAListADayOrAGuess() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : ACV_MODES) {
                String as = person.role() + " " + mode;
                Turned dated = askTurn(acvChat(person, mode), "Was any timesheet submitted after November 17, 2026, at 4:03 PM?");
                assertThat(dated.text()).as(as).startsWith("I can't compare timesheet submission times to a time of day in chat")
                        .contains("4:03 PM on Tue Nov 17, 2026", "won't round your time to a whole day or guess a yes or no")
                        .doesNotContain("find that person", "timesheets for your", "Yes", "No,", "didn't say which day");
                assertThat(dated.tools()).as(as).isEmpty();
                // 24-hour times without a date: the cutoffs are kept to the second, and no date is invented.
                for (String time : List.of("16:03:00", "16:03:40")) {
                    Turned undated = askTurn(acvChat(person, mode), "Were any timesheets submitted after " + time + "?");
                    assertThat(undated.text()).as(as + " " + time).contains("for " + time + ".",
                            "You also didn't say which day, so I haven't assumed one.").doesNotContain("Nov 17", "find that person");
                    assertThat(undated.tools()).as(as + " " + time).isEmpty();
                }
                if (person != WaviEvaluationWorld.EMPLOYEE) {
                    // A genuine follow-up to a timesheet answer: the previous answer's records, the same limitation.
                    Conversation chat = acvChat(person, mode);
                    chat.ask("Who submitted the most recent timesheet?");
                    Turned followUp = askTurn(chat, "Was any submitted after 4:03 PM?");
                    assertThat(followUp.text()).as(as).startsWith("I can't compare timesheet submission times to a time of day")
                            .doesNotContain("timesheets for your", "General guidance");
                    assertThat(followUp.tools()).as(as).isEmpty();
                }
            }
        }
        // The Employee's earlier question was refused, so no records were established: which records is asked for.
        Conversation employee = acvChat(WaviEvaluationWorld.EMPLOYEE, "LOW");
        employee.ask("Who submitted the most recent timesheet?");
        assertThat(employee.ask("Was any submitted after 4:03 PM?").text()).startsWith("Which records do you mean for 4:03 PM?");
    }

    @Test
    void clockTimesAreNeverNamesWhileRealNamesStillAre() {
        for (String time : List.of("after 4:03 PM", "after 4:03 pm", "after 4:03pm", "after 4 PM", "after 4:03 P.M.",
                "after 16:03", "after 16:03:00", "at 9:30 AM")) {
            String question = "Was any timesheet submitted " + time + "?";
            assertThat(WaviClockTime.find(question)).as(time).isNotNull();
            assertThat(WaviContinuation.namesPerson(question)).as(time).isFalse();
            assertThat(WaviContinuation.namesUnlistedPerson(question)).as(time).isFalse();
        }
        assertThat(WaviClockTime.find("Show timesheets for November 17, 2026")).isNull();
        assertThat(WaviClockTime.find("Who worked more than 40 hours last week?")).isNull();
        assertThat(WaviClockTime.isClock("25:00")).isFalse();
        assertThat(WaviClockTime.isClock("4:60")).isFalse();
        // A real name next to a time is still a name; a capitalised "Pm"/"Am" with no clock before it is not excused.
        assertThat(WaviContinuation.namesPerson("Did Ravi Teja submit after 4:03 PM?")).isTrue();
        assertThat(WaviContinuation.namesPerson("Show Ravi's submitted timesheets.")).isTrue();
    }

    @Test
    void answersThatSatisfyTheQuestionAreStillAcceptedForEveryRole() {
        for (String mode : ACV_MODES) {
            assertThat(askTurn(acvChat(WaviEvaluationWorld.ADMIN, mode), "Who submitted the most recent timesheet?").text())
                    .as(mode).startsWith("The most recently submitted timesheet in your organization is Omar Haddad's");
            assertThat(askTurn(acvChat(WaviEvaluationWorld.ADMIN, mode), "How many active employees do we have?").text())
                    .as(mode).isEqualTo("There are 4 active HR and Employee accounts in your organization.");
            assertThat(askTurn(acvChat(WaviEvaluationWorld.ADMIN, mode), "What needs my approval?").text())
                    .as(mode).startsWith("Waiting for you (in your organization):");
            assertThat(askTurn(acvChat(WaviEvaluationWorld.HR, mode), "How many active employees do we have?").text())
                    .as(mode).isEqualTo("There are 2 active HR and Employee accounts among your active direct reports.");
            // Ravi: a named person resolves as before - HR sees their direct report, Employee is refused.
            Conversation hr = mode.equals("LOW") ? abstaining(WaviEvaluationWorld.HR) : mode.equals("DOWN")
                    ? routerDown(WaviEvaluationWorld.HR) : routedChat(WaviEvaluationWorld.HR, mode, ACV_ROUTES);
            stubScopes(hr);
            assertThat(askTurn(hr, "Show Ravi's submitted timesheets.").text()).as(mode).contains("Ravi Teja");
            Conversation employee = mode.equals("LOW") ? abstaining(WaviEvaluationWorld.EMPLOYEE)
                    : routedChat(WaviEvaluationWorld.EMPLOYEE, mode.equals("DOWN") ? "HIGH" : mode, ACV_ROUTES);
            assertThat(askTurn(employee, "Show Ravi's submitted timesheets.").text()).as(mode)
                    .isEqualTo("I can only look up your own Waypoint records, not another person's.");
        }
    }

    @Test
    void postSelection_aRouterChoosingPendingWorkForADecidedStatusIsCaughtAfterSelectionAndNeverReportedAsAnswered() {
        // Questions that pass the pre-routing check (no cross-kind period, no time of day), so the router's choice of
        // get_my_pending_work reaches the post-selection completeness check itself.
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String question : List.of("Anything rejected?", "Which ones were rejected?", "Were any approved?")) {
                Map<String, String> routes = Map.of(question.toLowerCase(java.util.Locale.ROOT).replace("?", ""),
                        "get_my_pending_work|{}");
                Conversation chat = routedChat(person, "HIGH", routes);
                stubRcc(chat);
                Turned turned = askTurn(chat, question);
                String as = person.role() + " " + question;
                String status = question.contains("approved") ? "approved" : "rejected";
                // The router's decision reached the post-selection check (ROUTER stage, the pending tool chosen) ...
                assertThat(turned.stage()).as(as).isEqualTo(MyHrChatService.RouteStage.ROUTER);
                assertThat(turned.tools()).as(as).anyMatch(tool -> tool.startsWith("get_my_pending_work"));
                // ... and its pending result is not the answer: the status mismatch is said.
                assertThat(turned.text()).as(as).isEqualTo("You asked about " + status + " items, but that would only show "
                        + "what is still waiting for review, so I haven't shown it. Ask about one kind, for example \"Show "
                        + status + " timesheets covering this month\".");
                assertThat(turned.text()).as(as).doesNotContain("Waiting for you", "Needs your action", "to review;");
                // Not ANSWERED: the stored dialogue state for this turn is not the pending tool, so no follow-up can
                // continue the pending overview as if it had answered the question.
                assertThat(storedTool(chat)).as(as).isNotEqualTo(WaviTools.GET_MY_PENDING_WORK);
            }
        }
        // A question the pending tool DOES answer is still accepted through the same check.
        Conversation admin = routedChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of("anything waiting", "get_my_pending_work|{}"));
        stubRcc(admin);
        assertThat(askTurn(admin, "Is anything waiting?").text()).startsWith("Waiting for you (in your organization):");
        // Control for the "not ANSWERED" check above: an answer that WAS accepted is stored as this turn's tool.
        assertThat(storedTool(admin)).isEqualTo(WaviTools.GET_MY_PENDING_WORK);
    }

    /** The tool stored as the last answer's dialogue state (null when none was stored). */
    private static String storedTool(Conversation chat) {
        String provenance = chat.history.get(chat.history.size() - 1).provenance();
        if (provenance == null) return null;
        return chat.world.service.dialogueStore().find(chat.actor, chat.session, provenance.split("\\.")[2],
                WaviEvaluationWorld.NOW).map(WaviDialogueStore.State::tool).orElse(null);
    }

    @Test
    void clarification_asksOnlyForWhatTheQuestionDidNotSayAndKeepsWhatItDid() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            String role = person.role().name();
            // Reached through the existing unresolvedFallback (router abstaining, no route answers): PROVIDER_PATH stage,
            // no tool, nothing retrieved.
            Turned statusOnly = askTurn(abstaining(person), "Which rejected requests are there?");
            Turned statusAndPeriod = askTurn(abstaining(person), "Which requests were approved last week?");
            Turned periodOnly = askTurn(abstaining(person), "Which requests are there for last week?");
            Turned neither = askTurn(abstaining(person), "Which requests are there?");
            for (Turned turned : List.of(statusOnly, statusAndPeriod, periodOnly, neither)) {
                assertThat(turned.stage()).as(role).isEqualTo(MyHrChatService.RouteStage.PROVIDER_PATH);
                assertThat(turned.text()).as(role).startsWith("I couldn't work out exactly which")
                        .contains("I haven't looked anything up");
                assertThat(turned.tools()).as(role).isEmpty();
                assertThat(turned.retrieved()).as(role).isFalse();
            }
            // Status stated: kept, and only whose is asked - never the status or the period again.
            assertThat(statusOnly.text()).as(role).contains("which rejected requests you mean", "ask again with whose requests,")
                    .doesNotContain("the status", "status or period");
            // Status and period stated: both kept, neither asked.
            assertThat(statusAndPeriod.text()).as(role).contains("which approved requests for last week you mean",
                    "ask again with whose requests,").doesNotContain("the status", "period,", "status or period");
            // Period stated: kept; only whose and the status are missing.
            assertThat(periodOnly.text()).as(role).contains("which requests for last week you mean",
                    "with whose requests and the status,").doesNotContain("status or period");
            // Nothing stated: whose, and the status or period.
            assertThat(neither.text()).as(role).contains("with whose requests and the status or period");
            // The example keeps the stated status, by role.
            assertThat(statusOnly.text()).as(role).contains(person == WaviEvaluationWorld.EMPLOYEE
                    ? "\"Which of my requests are rejected?\"" : person == WaviEvaluationWorld.HR
                    ? "\"Which of my direct reports have rejected requests?\""
                    : "\"Which employees in my organization have rejected requests?\"");
        }
        // An unsupported capability is a limitation, not a clarification: a period on rejected requests of every kind.
        assertThat(askTurn(abstaining(WaviEvaluationWorld.ADMIN), "Show all rejected requests this month.").text())
                .startsWith("I can't list rejected requests of every kind in chat").doesNotContain("Please ask again");
    }

    // === One status reader, one pre-execution status rule ==========================================================

    /** Asks with this router confidence ("LOW" abstains, "DOWN" fails), recording each tool outcome and whether it ran. */
    private static Conversation statusChat(WaviEvaluationWorld.Person person, String mode, Map<String, String> routes) {
        Conversation chat = mode.equals("LOW") ? abstaining(person) : mode.equals("DOWN") ? routerDown(person)
                : routedChat(person, mode, routes);
        stubRcc(chat);
        return chat;
    }

    private record Ran(Answer answer, List<String> outcomes) { }

    private static Ran askRecording(Conversation chat, String question) {
        List<String> outcomes = new ArrayList<>();
        chat.world.service.toolLayer().observe(outcome -> outcomes.add(outcome.tool() + ":" + outcome.executed()));
        Mockito.clearInvocations(chat.world.timesheets, chat.world.profileChanges, chat.world.documents);
        return new Ran(chat.ask(question), outcomes);
    }

    private static void noRecordsRead(Conversation chat, String as) {
        assertThat(Mockito.mockingDetails(chat.world.timesheets).getInvocations()).as(as + " timesheets").isEmpty();
        assertThat(Mockito.mockingDetails(chat.world.profileChanges).getInvocations()).as(as + " profile changes").isEmpty();
        assertThat(Mockito.mockingDetails(chat.world.documents).getInvocations()).as(as + " documents").isEmpty();
    }

    @Test
    void theSharedStatusReaderKeepsEveryWordingAndTellsAStatusFromACommand() {
        for (String rejected : List.of("show rejected timesheets", "which were returned", "anything sent back this month",
                "kicked back timesheets", "timesheets that need corrections", "which ones need a redo",
                "which requests did they reject last month")) {
            assertThat(WaviContinuation.timesheetStatusFilter(rejected)).as(rejected).isEqualTo("REJECTED");
            assertThat(WaviQuestionFrame.of(rejected).selection()).as(rejected).isEqualTo(WaviQuestionFrame.Selection.REJECTED);
        }
        // Commands to act, not a status: never read as REJECTED.
        for (String command : List.of("reject Sam's timesheet", "please reject this request", "how do I reject a timesheet")) {
            assertThat(WaviContinuation.timesheetStatusFilter(command)).as(command).isNotEqualTo("REJECTED");
            assertThat(WaviQuestionFrame.of(command).selection()).as(command).isNotEqualTo(WaviQuestionFrame.Selection.REJECTED);
        }
        assertThat(WaviQuestionFrame.of("show approved timesheets").selection()).isEqualTo(WaviQuestionFrame.Selection.APPROVED);
        // An approval WORKFLOW question is not a request for approved records.
        assertThat(WaviQuestionFrame.of("what needs my approval").selection()).isNotEqualTo(WaviQuestionFrame.Selection.APPROVED);
        assertThat(WaviRouterPolicyGate.statusNotApplied(WaviTools.GET_MY_PENDING_WORK, "What needs my approval?")).isNull();
        assertThat(WaviRouterPolicyGate.statusNotApplied(WaviTools.GET_MY_PENDING_WORK, "Anything sent back?")).isNotNull();
        assertThat(WaviRouterPolicyGate.statusNotApplied(WaviTools.GET_TEAM_TIMESHEETS, "Anything sent back?")).isNull();
    }

    @Test
    void anIncompatiblePendingOnlyDecisionIsRefusedBeforeTheToolRunsAtEveryConfidence() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : List.of("HIGH", "MEDIUM")) {
                for (String question : List.of("Anything rejected?", "Were any approved?", "Anything sent back?")) {
                    String status = question.contains("approved") ? "approved" : "rejected";
                    Conversation chat = statusChat(person, mode, Map.of(question.toLowerCase(java.util.Locale.ROOT)
                            .replace("?", ""), "get_my_pending_work|{}"));
                    Ran ran = askRecording(chat, question);
                    String as = person.role() + " " + mode + " " + question;
                    // The router's choice reached the gate and was refused there: the tool never executed ...
                    assertThat(ran.answer().stage()).as(as).isEqualTo(MyHrChatService.RouteStage.ROUTER);
                    assertThat(ran.outcomes()).as(as).containsExactly("get_my_pending_work:false");
                    // ... no record was read ...
                    noRecordsRead(chat, as);
                    // ... the limitation names the status, and nothing pending is shown or remembered as the answer.
                    assertThat(ran.answer().text()).as(as).startsWith("You asked about " + status + " items")
                            .doesNotContain("Waiting for you", "Needs your action");
                    assertThat(storedTool(chat)).as(as).isNotEqualTo(WaviTools.GET_MY_PENDING_WORK);
                }
            }
            // LOW confidence: the decision is never acted on, so the pending tool never runs either.
            Conversation low = statusChat(person, "LOW", Map.of());
            Ran ran = askRecording(low, "Anything rejected?");
            assertThat(ran.outcomes()).as(person.role() + " LOW").noneMatch(outcome -> outcome.equals("get_my_pending_work:true"));
            assertThat(ran.answer().text()).as(person.role() + " LOW").doesNotContain("Waiting for you");
        }
    }

    @Test
    void aGenuinePendingQuestionStillRunsThePendingTool() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : List.of("HIGH", "MEDIUM")) {
                Conversation chat = statusChat(person, mode, Map.of("anything waiting", "get_my_pending_work|{}",
                        "needs my approval", "get_my_pending_work|{}"));
                Ran waiting = askRecording(chat, "Is anything waiting?");
                assertThat(waiting.outcomes()).as(person.role() + " " + mode).contains("get_my_pending_work:true");
                assertThat(waiting.answer().text()).as(person.role() + " " + mode).doesNotContain("You asked about");
                Ran approval = askRecording(statusChat(person, mode, Map.of("needs my approval", "get_my_pending_work|{}")),
                        "What needs my approval?");
                assertThat(approval.answer().text()).as(person.role() + " " + mode).doesNotContain("You asked about");
            }
        }
        assertThat(askRecording(statusChat(WaviEvaluationWorld.ADMIN, "HIGH", Map.of()), "What needs my approval?")
                .answer().text()).startsWith("Waiting for you (in your organization):");
    }

    @Test
    void sentBackAndDidTheyRejectWithAPeriodKeepTheStatusForEveryRoleAndRouterState() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : ACV_MODES) {
                for (String[] asked : List.of(new String[]{"Show requests sent back this month.", "rejected this month"},
                        new String[]{"Which requests did they reject last month?", "rejected last month"})) {
                    Conversation chat = statusChat(person, mode, ACV_ROUTES);
                    Ran ran = askRecording(chat, asked[0]);
                    String as = person.role() + " " + mode + " " + asked[0];
                    assertThat(ran.answer().text()).as(as).contains(asked[1])
                            .doesNotContain("status or period", "the status", "Waiting for you", "I don't see any");
                    assertThat(ran.outcomes()).as(as).isEmpty();
                    noRecordsRead(chat, as);
                    assertThat(ran.answer().text()).as(as).startsWith(person == WaviEvaluationWorld.EMPLOYEE
                            ? "I can't filter your requests by the date they were rejected"
                            : "I can't list rejected requests of every kind in chat");
                }
            }
        }
    }

    @Test
    void aFollowUpChangingPendingToRejectedIsRefusedBeforeExecutionAndAStatedStatusAndPeriodSurviveRouterFailure() {
        for (WaviEvaluationWorld.Person person : ACV_ROLES) {
            for (String mode : List.of("HIGH", "MEDIUM")) {
                Conversation chat = statusChat(person, mode, Map.of("needs my approval", "get_my_pending_work|{}",
                        "were any rejected", "get_my_pending_work|{}"));
                chat.ask("What needs my approval?");
                Ran ran = askRecording(chat, "Were any rejected?");
                String as = person.role() + " " + mode;
                assertThat(ran.outcomes()).as(as).containsExactly("get_my_pending_work:false");
                noRecordsRead(chat, as);
                assertThat(ran.answer().text()).as(as).startsWith("You asked about rejected items");
            }
        }
        // Router down, explicit status and period: the organization's APPROVED timesheets covering last week (RC-B),
        // never the pending queue; an Employee's own approved timesheets.
        assertThat(askRecording(statusChat(WaviEvaluationWorld.ADMIN, "DOWN", Map.of()), "Show approved timesheets last week.")
                .answer().text()).startsWith("I don't see any approved timesheets for your organization covering last week")
                .doesNotContain("Waiting for you");
        assertThat(askRecording(statusChat(WaviEvaluationWorld.EMPLOYEE, "DOWN", Map.of()), "Show approved timesheets last week.")
                .answer().text()).startsWith("Your approved timesheets covering last week (1):");
    }

    // === HR status-filtered timesheets: the status, the period and HR's review scope are all kept ===================

    /**
     * Today is 2026-11-05. HR's active direct reports: Nina Park (c1) and Omar Haddad (c2). Raj Malik (c4) reports to
     * another manager. "Hilda Reviewer" is the HR user's OWN timesheet. Nothing is rejected in October.
     */
    private static Conversation hrStatusChat(WaviEvaluationWorld.Person person, String mode) {
        Conversation chat = mode.equals("LOW") ? abstaining(person) : mode.equals("DOWN") ? routerDown(person)
                : routedChat(person, mode, ACV_ROUTES);
        stubRcc(chat);
        String hr = WaviEvaluationWorld.HR.userId();
        var rejected = com.waypoint.enums.TimesheetStatus.REJECTED;
        var records = List.of(
                rccSheet("H1", "c1", "Nina Park", hr, java.time.LocalDate.of(2026, 11, 2), rejected,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), java.time.LocalDateTime.of(2026, 11, 4, 9, 0)),
                rccSheet("H2", "c4", "Raj Malik", "mgr-other", java.time.LocalDate.of(2026, 11, 2), rejected,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), java.time.LocalDateTime.of(2026, 11, 4, 9, 0)),
                rccSheet("H3", hr, "Hilda Reviewer", "mgr-other", java.time.LocalDate.of(2026, 11, 2), rejected,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), java.time.LocalDateTime.of(2026, 11, 4, 9, 0)),
                rccSheet("H4", "c2", "Omar Haddad", hr, java.time.LocalDate.of(2026, 11, 2),
                        com.waypoint.enums.TimesheetStatus.APPROVED, java.time.LocalDateTime.of(2026, 11, 3, 10, 0),
                        java.time.LocalDateTime.of(2026, 11, 4, 10, 0)),
                rccSheet("H5", "c2", "Omar Haddad", hr, java.time.LocalDate.of(2026, 10, 26),
                        com.waypoint.enums.TimesheetStatus.SUBMITTED, java.time.LocalDateTime.of(2026, 11, 1, 10, 0), null));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(records);
        Mockito.when(chat.world.employees.listDirectReports(hr)).thenReturn(List.of(RCC_PEOPLE.get(0), RCC_PEOPLE.get(1)));
        return chat;
    }

    private static final List<String> HR_MODES = List.of("LOW", "HIGH", "DOWN");

    @Test
    void hrRejectedTimesheetsCoveringThisMonthAreTheirDirectReportsNeverTheirOwnOrEntryGuidance() {
        for (String mode : HR_MODES) {
            Turned turned = askTurn(hrStatusChat(WaviEvaluationWorld.HR, mode), "Show rejected timesheets covering this month.");
            assertThat(turned.text()).as(mode).contains("rejected", "Nina Park", "covering this month")
                    // Only HR's review scope: never another manager's report, never HR's own record, never guidance.
                    .doesNotContain("Raj Malik", "Hilda Reviewer", "Omar Haddad", "of yours", "Enter Timesheet",
                            "I don't see a timesheet");
        }
    }

    @Test
    void hrApprovedAndNoResultQuestionsKeepTheStatusPeriodAndScope() {
        for (String mode : HR_MODES) {
            String approved = askTurn(hrStatusChat(WaviEvaluationWorld.HR, mode), "Show approved timesheets covering this month.").text();
            assertThat(approved).as(mode).contains("approved", "Omar Haddad").doesNotContain("Nina Park", "Raj Malik",
                    "Hilda Reviewer", "Enter Timesheet");
            // Nothing rejected in October: an accurate empty result for HR's scope - not "none of yours", not guidance.
            String none = askTurn(hrStatusChat(WaviEvaluationWorld.HR, mode), "Show rejected timesheets covering last month.").text();
            assertThat(none).as(mode).startsWith("I don't see any rejected").contains("last month")
                    .doesNotContain("of yours", "Enter Timesheet", "Nina Park", "Raj Malik");
        }
    }

    @Test
    void hrFollowUpsAndHrsOwnStatusQuestionsStayInTheirScope() {
        for (String mode : HR_MODES) {
            Conversation chat = hrStatusChat(WaviEvaluationWorld.HR, mode);
            chat.ask("Show rejected timesheets covering this month.");
            // A follow-up changes the status, keeping HR's review scope and the period.
            String approved = chat.ask("What about approved ones?").text();
            assertThat(approved).as(mode).contains("Omar Haddad").doesNotContain("Raj Malik", "Hilda Reviewer", "Enter Timesheet");
            // HR's OWN rejected timesheets, asked in the first person: only HR's own record, the status kept.
            String own = askTurn(hrStatusChat(WaviEvaluationWorld.HR, mode), "Show my rejected timesheets covering this month.").text();
            assertThat(own).as(mode).contains("rejected").doesNotContain("Nina Park", "Raj Malik", "Omar Haddad",
                    "Enter Timesheet");
            // Pending (not a review outcome) keeps its existing route; never the own entry guidance.
            String pending = askTurn(hrStatusChat(WaviEvaluationWorld.HR, mode), "Show pending timesheets covering this month.").text();
            assertThat(pending).as(mode).doesNotContain("Raj Malik", "Enter Timesheet");
        }
    }

    @Test
    void companyAdminAndEmployeeRejectedTimesheetsKeepTheirOwnScopes() {
        for (String mode : HR_MODES) {
            // Company Admin: the organization's rejected timesheets covering this month.
            String admin = askTurn(hrStatusChat(WaviEvaluationWorld.ADMIN, mode), "Show rejected timesheets covering this month.").text();
            assertThat(admin).as(mode).contains("for your organization covering this month", "Nina Park", "Raj Malik")
                    .doesNotContain("Omar Haddad", "Enter Timesheet");
            // Employee: their own only - never another employee's record.
            Turned employee = askTurn(hrStatusChat(WaviEvaluationWorld.EMPLOYEE, mode), "Show rejected timesheets covering this month.");
            assertThat(employee.text()).as(mode).isEqualTo("I don't see any rejected timesheets of yours covering this month.");
            assertThat(askTurn(hrStatusChat(WaviEvaluationWorld.EMPLOYEE, mode), "Show Nina Park's rejected timesheets.").text())
                    .as(mode).isEqualTo("I can only look up your own Waypoint records, not another person's.");
        }
    }

    // === People versus timesheet records, follow-up filters, identity =============================================

    /**
     * Today is 2026-11-05. HR's active direct reports: Nina Park (c1), Omar Haddad (c2). Raj Malik (c4) and the HR users
     * Meera Iyer (c5) and Tomas Berg (c6) report elsewhere. Submitted in November: Nina twice, Meera, Raj. Omar submitted
     * on Oct 28 (an October work period). Tomas only has a draft.
     */
    private static Conversation peopleChat(WaviEvaluationWorld.Person person, String mode) {
        Map<String, String> routes = Map.of("employees who submitted", "get_team_timesheets|{\"status\":\"EVER_SUBMITTED\"}",
                "exclude", "clarify|{\"topic\":\"TIMESHEETS\"}");
        Conversation chat = mode.equals("LOW") ? abstaining(person) : mode.equals("DOWN") ? routerDown(person)
                : routedChat(person, mode, routes);
        stubRcc(chat);
        String hr = WaviEvaluationWorld.HR.userId();
        var submitted = com.waypoint.enums.TimesheetStatus.SUBMITTED;
        var records = List.of(
                rccSheet("N1", "c1", "Nina Park", hr, java.time.LocalDate.of(2026, 10, 26), submitted,
                        java.time.LocalDateTime.of(2026, 11, 2, 9, 0), null),
                rccSheet("N2", "c1", "Nina Park", hr, java.time.LocalDate.of(2026, 11, 2), submitted,
                        java.time.LocalDateTime.of(2026, 11, 4, 9, 0), null),
                rccSheet("O1", "c2", "Omar Haddad", hr, java.time.LocalDate.of(2026, 10, 19), submitted,
                        java.time.LocalDateTime.of(2026, 10, 28, 9, 0), null),
                rccSheet("M1", "c5", "Meera Iyer", "mgr-other", java.time.LocalDate.of(2026, 10, 26), submitted,
                        java.time.LocalDateTime.of(2026, 11, 3, 9, 0), null),
                rccSheet("R1", "c4", "Raj Malik", "mgr-other", java.time.LocalDate.of(2026, 11, 2), submitted,
                        java.time.LocalDateTime.of(2026, 11, 3, 10, 0), null),
                rccSheet("T1", "c6", "Tomas Berg", "mgr-other", java.time.LocalDate.of(2026, 11, 2),
                        com.waypoint.enums.TimesheetStatus.DRAFT, null, null));
        Mockito.when(chat.world.timesheets.listForUser(WaviEvaluationWorld.ADMIN.userId())).thenReturn(records);
        Mockito.when(chat.world.timesheets.listForUser(hr)).thenReturn(records);
        Mockito.when(chat.world.employees.listDirectReports(hr)).thenReturn(List.of(RCC_PEOPLE.get(0), RCC_PEOPLE.get(1)));
        return chat;
    }

    private static final List<String> PEOPLE_MODES = List.of("LOW", "HIGH", "DOWN");
    private static final String PEOPLE_Q = "Show me all employees who submitted timesheets in November 2026.";

    private static long lines(String text, String name) {
        return text.lines().filter(line -> line.contains(name)).count();
    }

    @Test
    void peopleQuestionsGetDistinctPeopleInTheRolesScopeNeverTimesheetRecords() {
        for (String mode : PEOPLE_MODES) {
            for (String asked : List.of(PEOPLE_Q, "1. " + PEOPLE_Q, "Which employees submitted timesheets in November 2026?",
                    "2. Which employees submitted timesheets in November 2026?", "- Which employees submitted timesheets in November 2026?")) {
                String admin = askTurn(peopleChat(WaviEvaluationWorld.ADMIN, mode), asked).text();
                String as = mode + " " + asked;
                // Distinct people who submitted in November (by submission date): Nina once, though she submitted twice.
                assertThat(admin).as(as).startsWith("3 people among the HR and Employee accounts in your organization "
                        + "submitted a timesheet in November 2026:");
                assertThat(lines(admin, "Nina Park")).as(as).isEqualTo(1);
                assertThat(admin).as(as).contains("Meera Iyer", "Raj Malik").doesNotContain("Omar Haddad", "Tomas Berg",
                        "submitted, awaiting review");
                // HR: only their direct reports - never another manager's report or an HR user they don't review.
                String hr = askTurn(peopleChat(WaviEvaluationWorld.HR, mode), asked).text();
                assertThat(hr).as(as).startsWith("1 person among your active direct reports submitted a timesheet in November 2026:")
                        .contains("Nina Park").doesNotContain("Raj Malik", "Meera Iyer", "Omar Haddad");
                // Employee: no list of other people.
                assertThat(askTurn(peopleChat(WaviEvaluationWorld.EMPLOYEE, mode), asked).text()).as(as)
                        .doesNotContain("Nina Park", "Raj Malik", "Meera Iyer", "people among");
            }
        }
    }

    @Test
    void peopleCountsAreDistinctPeopleAndTimesheetCountsAndRecordListsStayRecords() {
        for (String mode : PEOPLE_MODES) {
            assertThat(askTurn(peopleChat(WaviEvaluationWorld.ADMIN, mode), "How many employees submitted timesheets in November 2026?")
                    .text()).as(mode).isEqualTo("3 of 6 people among the HR and Employee accounts in your organization "
                    + "submitted a timesheet in November 2026.");
            // Timesheets, not people: the existing record answers (no people wording).
            assertThat(askTurn(peopleChat(WaviEvaluationWorld.ADMIN, mode), "How many timesheets were submitted in November 2026?")
                    .text()).as(mode).doesNotContain("people among");
            String records = askTurn(peopleChat(WaviEvaluationWorld.ADMIN, mode), "Show timesheets submitted in November 2026.").text();
            assertThat(records).as(mode).doesNotContain("people among");
            assertThat(lines(records, "Nina Park")).as(mode).isEqualTo(2);
            // The work period, when the question says "covering": Nina (Oct 26 - Nov 1), Omar (Oct 19), Meera (Oct 26).
            assertThat(askTurn(peopleChat(WaviEvaluationWorld.ADMIN, mode),
                    "Which employees have a submitted timesheet covering October 2026?").text()).as(mode)
                    .startsWith("3 people among the HR and Employee accounts in your organization have a submitted timesheet "
                            + "covering October 2026:").contains("Nina Park", "Omar Haddad", "Meera Iyer").doesNotContain("Raj Malik");
        }
    }

    @Test
    void followUpsNarrowCountAndMoveTheSameListOfPeople() {
        for (String mode : PEOPLE_MODES) {
            Conversation chat = peopleChat(WaviEvaluationWorld.ADMIN, mode);
            chat.ask(PEOPLE_Q);
            // Exclude a role: the same scope, month and date event, without HR users.
            String withoutHr = chat.ask("Exclude HR employees from that list.").text();
            assertThat(withoutHr).as(mode).startsWith("2 people among the HR and Employee accounts in your organization, "
                    + "excluding HR users submitted a timesheet in November 2026:").contains("Nina Park", "Raj Malik")
                    .doesNotContain("Meera Iyer", "Do you mean", "own timesheets", "General guidance");
            // Count the narrowed list, then list it again.
            assertThat(chat.ask("How many is that?").text()).as(mode).isEqualTo("2 of 4 people among the HR and Employee "
                    + "accounts in your organization, excluding HR users submitted a timesheet in November 2026.");
            assertThat(chat.ask("List them.").text()).as(mode).contains("Nina Park", "Raj Malik").doesNotContain("Meera Iyer");
            // Change the month: October submissions, the HR exclusion kept.
            assertThat(chat.ask("And October?").text()).as(mode).contains("October 2026", "Omar Haddad", "excluding HR users")
                    .doesNotContain("Nina Park", "Raj Malik");
            // Only HR users (a new conversation: the verified history only reaches back a limited number of turns).
            Conversation onlyHr = peopleChat(WaviEvaluationWorld.ADMIN, mode);
            onlyHr.ask(PEOPLE_Q);
            assertThat(onlyHr.ask("Only HR users in November.").text()).as(mode).contains("Meera Iyer")
                    .doesNotContain("Nina Park", "Raj Malik");
            // A filter the list cannot take: said, and the list is kept for the next follow-up.
            assertThat(onlyHr.ask("Exclude people in Chicago from that list.").text()).as(mode)
                    .isEqualTo(MyHrChatService.PEOPLE_LIST_FILTERS);
            assertThat(onlyHr.ask("How many is that?").text()).as(mode).startsWith("1 of 2 people among HR users");
            // HR named without "only" or "exclude": the missing direction is asked, the list is kept, nothing is ignored.
            Conversation ambiguous = peopleChat(WaviEvaluationWorld.ADMIN, mode);
            ambiguous.ask(PEOPLE_Q);
            for (String followUp : List.of("The HR ones", "HR folks too")) {
                assertThat(ambiguous.ask(followUp).text()).as(mode + " " + followUp).isEqualTo(MyHrChatService.PEOPLE_LIST_ROLE_QUESTION);
            }
            assertThat(ambiguous.ask("Only the HR users.").text()).as(mode).contains("Meera Iyer").doesNotContain("Nina Park");
            // HR's follow-up stays within their direct reports.
            Conversation hr = peopleChat(WaviEvaluationWorld.HR, mode);
            hr.ask(PEOPLE_Q);
            assertThat(hr.ask("Exclude HR employees from that list.").text()).as(mode).contains("Nina Park")
                    .doesNotContain("Raj Malik", "Meera Iyer", "own timesheets");
        }
    }

    @Test
    void aRouterClarificationAfterAPeopleListUsesTheSavedListAndRunsNoTool() {
        for (WaviEvaluationWorld.Person reviewer : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR)) {
            Conversation chat = peopleChat(reviewer, "HIGH");
            Mockito.doAnswer(call -> {
                String text = call.<String>getArgument(1).toLowerCase(java.util.Locale.ROOT);
                String question = text.contains("current message") ? text.substring(text.lastIndexOf("current message")) : text;
                return WaviEvaluationWorld.routed(question.contains("payroll staff") ? decision("clarify", "{\"topic\":\"TIMESHEETS\"}", "HIGH")
                        : decision("clarify", "{}", "LOW"));
            }).when(chat.world.claude).routeJsonWithUsage(anyString(), anyString(), Mockito.anyMap(), Mockito.anyInt(), anyString());
            chat.ask(PEOPLE_Q);
            List<String> ran = new ArrayList<>();
            chat.world.service.toolLayer().observe(outcome -> ran.add(outcome.tool() + ":" + outcome.executed()));
            Answer reply = chat.ask("What about payroll staff");
            assertThat(reply.stage()).as(reviewer.role().name()).isEqualTo(MyHrChatService.RouteStage.ROUTER_CONTEXT);
            assertThat(reply.text()).as(reviewer.role().name()).isEqualTo(MyHrChatService.PEOPLE_LIST_FILTERS)
                    .doesNotContain("own timesheets", "assigned for your review");
            assertThat(ran).as(reviewer.role().name()).isEmpty();
        }
    }

    @Test
    void anIndependentQuestionAfterAPeopleListDoesNotInheritIt() {
        for (String mode : PEOPLE_MODES) {
            Conversation chat = peopleChat(WaviEvaluationWorld.ADMIN, mode);
            chat.ask(PEOPLE_Q);
            // A new question with its own subject: never the people list again (its wording or its November filter).
            String pending = chat.ask("What needs my approval?").text();
            assertThat(pending).as(mode).doesNotContain("people among", "November 2026", "Nina Park:");
            if (!mode.equals("HIGH")) assertThat(pending).as(mode).startsWith("Waiting for you (in your organization):");
            // An Employee's follow-up never becomes an organization-wide list.
            Conversation employee = peopleChat(WaviEvaluationWorld.EMPLOYEE, mode);
            employee.ask(PEOPLE_Q);
            assertThat(employee.ask("Exclude HR employees from that list.").text()).as(mode)
                    .doesNotContain("Nina Park", "Raj Malik", "Meera Iyer", "people among");
        }
    }

    @Test
    void aListMarkerBeforeTheQuestionIsNotPartOfIt() {
        assertThat(WaviContinuation.withoutListMarker("1. Show me all employees")).isEqualTo("Show me all employees");
        assertThat(WaviContinuation.withoutListMarker("  2) Which employees?")).isEqualTo("Which employees?");
        assertThat(WaviContinuation.withoutListMarker("- Who submitted?")).isEqualTo("Who submitted?");
        // A number that belongs to the question is kept.
        assertThat(WaviContinuation.withoutListMarker("2 weeks ago, did I submit?")).isEqualTo("2 weeks ago, did I submit?");
        assertThat(WaviContinuation.withoutListMarker("1.5 hours on Monday")).isEqualTo("1.5 hours on Monday");
        assertThat(WaviContinuation.withoutListMarker("1.")).isEqualTo("1.");
    }

    @Test
    void showMeIsNotOwnershipButMyStillIs() {
        assertThat(WaviContinuation.hasFirstPerson("show me all employees who submitted timesheets")).isFalse();
        assertThat(WaviContinuation.hasFirstPerson("give me the rejected timesheets")).isFalse();
        assertThat(WaviContinuation.hasFirstPerson("show me my timesheets")).isTrue();
        assertThat(WaviContinuation.hasFirstPerson("did i submit last week")).isTrue();
        assertThat(WaviQuestionFrame.of("Show me all employees who submitted timesheets").scope())
                .isNotEqualTo(WaviQuestionFrame.Scope.SELF);
        assertThat(WaviQuestionFrame.of("Show me my timesheets").scope()).isEqualTo(WaviQuestionFrame.Scope.SELF);
        // HR's review-outcome question with "show me" keeps HR's review scope (not HR's own timesheets).
        String hr = askTurn(hrStatusChat(WaviEvaluationWorld.HR, "LOW"), "Show me rejected timesheets covering this month.").text();
        assertThat(hr).contains("Nina Park").doesNotContain("of yours", "Enter Timesheet");
    }

    @Test
    void theAssistantCallsItselfWavyEverywhereUsersSeeIt() {
        for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.ADMIN, WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE)) {
            for (String asked : List.of("Who are you?", "Hi Wavy, who are you?", "What can you do?")) {
                String reply = askTurn(abstaining(person), asked).text();
                assertThat(reply).as(person.role() + " " + asked).startsWith("I'm Wavy").doesNotContain("Wavi,", "I'm Wavi");
            }
        }
        assertThat(MyHrScopeGuard.OUT_OF_SCOPE_REPLY).startsWith("I'm Wavy,");
        assertThat(MyHrAssistantPrompt.CAPABILITIES).startsWith("You are Wavy,").doesNotContain("Wavi ");
    }

    // === Employee information: account status, account dates and account history ==================================

    /** Audit events in the Company Admin's organization (dates around "today", 2026-11-05). Nina has no recorded history. */
    private static final List<com.waypoint.dto.myhr.AuditLogEntryResponse> ACCOUNT_AUDIT = List.of(
            auditEvent("e1", "c3", "Lena Fox", com.waypoint.enums.AuditActionType.EMPLOYEE_ACCOUNT_CREATED,
                    java.time.LocalDateTime.of(2024, 6, 1, 9, 0), null, null),
            auditEvent("e2", "c3", "Lena Fox", com.waypoint.enums.AuditActionType.ACCOUNT_STATUS_CHANGED,
                    java.time.LocalDateTime.of(2026, 11, 3, 10, 0), "ACTIVE", "INACTIVE"),
            auditEvent("e3", "c2", "Omar Haddad", com.waypoint.enums.AuditActionType.ACCOUNT_STATUS_CHANGED,
                    java.time.LocalDateTime.of(2026, 10, 10, 10, 0), "ACTIVE", "INACTIVE"),
            auditEvent("e4", "c2", "Omar Haddad", com.waypoint.enums.AuditActionType.ACCOUNT_STATUS_CHANGED,
                    java.time.LocalDateTime.of(2026, 10, 20, 10, 0), "INACTIVE", "ACTIVE"),
            auditEvent("e5", "c4", "Raj Malik", com.waypoint.enums.AuditActionType.ACCOUNT_UPDATED,
                    java.time.LocalDateTime.of(2026, 11, 1, 10, 0), null, null));

    private static com.waypoint.dto.myhr.AuditLogEntryResponse auditEvent(String id, String userId, String name,
            com.waypoint.enums.AuditActionType type, java.time.LocalDateTime at, String from, String to) {
        return new com.waypoint.dto.myhr.AuditLogEntryResponse(id, at, type, type.name(), null, "secret payload " + id,
                "admin-a1", "ADMIN-LOGIN", "Ada Admin", "COMPANY_ADMIN", "USER", userId, name,
                from == null ? null : Map.of("accountStatus", from), to == null ? null : Map.of("accountStatus", to),
                "SUCCESS", "API");
    }

    /** A Company Admin's audit reads only - the service itself requires a Company Admin and filters by organization. */
    private static AuditQueryService auditFor(Conversation chat) {
        AuditQueryService audit = Mockito.mock(AuditQueryService.class);
        Mockito.when(audit.getHistory(Mockito.eq(WaviEvaluationWorld.ADMIN.userId()), Mockito.any())).thenAnswer(call -> {
            AuditQueryService.AuditHistoryQuery query = call.getArgument(1);
            List<com.waypoint.dto.myhr.AuditLogEntryResponse> items = ACCOUNT_AUDIT.stream()
                    .filter(event -> query.actionType() == null || event.actionType() == query.actionType())
                    .filter(event -> query.entityId() == null || query.entityId().equals(event.entityId()))
                    .filter(event -> query.from() == null || !event.performedAt().toLocalDate().isBefore(query.from()))
                    .filter(event -> query.to() == null || !event.performedAt().toLocalDate().isAfter(query.to())).toList();
            return new com.waypoint.dto.myhr.AuditHistoryResponse(items, 0, 100, items.size(), 1, List.of(), List.of());
        });
        chat.world.service.useAuditQueryService(audit);
        return audit;
    }

    private static Conversation accountChat(WaviEvaluationWorld.Person person, String mode) {
        Map<String, String> routes = Map.of("lena fox", "get_team_member|{\"field\":\"SUMMARY\"}",
                "nina park", "get_team_member|{\"field\":\"SUMMARY\"}",
                "omar haddad", "get_team_member|{\"field\":\"SUMMARY\"}");
        Conversation chat = mode.equals("LOW") ? abstaining(person) : mode.equals("DOWN") ? routerDown(person)
                : routedChat(person, mode, routes);
        stubRcc(chat);
        String hr = WaviEvaluationWorld.HR.userId();
        Mockito.when(chat.world.employees.listDirectReports(hr)).thenReturn(List.of(RCC_PEOPLE.get(0), RCC_PEOPLE.get(1)));
        Mockito.when(chat.world.employees.listDirectReports(WaviEvaluationWorld.ADMIN.userId()))
                .thenReturn(List.of(RCC_PEOPLE.get(2), RCC_PEOPLE.get(4)));
        for (String actor : List.of(WaviEvaluationWorld.ADMIN.userId(), hr)) {
            Mockito.when(chat.world.employees.accountCreatedAt(actor, "c1")).thenReturn(java.time.LocalDateTime.of(2026, 10, 30, 9, 0));
        }
        return chat;
    }

    private static final List<String> ACCOUNT_MODES = List.of("LOW", "HIGH", "DOWN");

    @Test
    void peopleListsAndCountsApplyTheSameAccountStatusesInTheRolesScope() {
        for (String mode : ACCOUNT_MODES) {
            String inactive = askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "Who are the inactive employees?").text();
            assertThat(inactive).as(mode).startsWith("1 inactive person in your organization:").contains("Lena Fox")
                    .doesNotContain("Nina Park", "Raj Malik");
            String active = askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "List active employees.").text();
            assertThat(active).as(mode).startsWith("4 active people in your organization:")
                    .contains("Nina Park", "Omar Haddad").doesNotContain("Lena Fox", "Raj Malik");
            String both = askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "Who are the active and inactive employees?").text();
            assertThat(both).as(mode).contains("Active (4): Nina Park, Omar Haddad, Meera Iyer, Tomas Berg", "Inactive (1): Lena Fox")
                    .doesNotContain("Raj Malik");
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "How many active and inactive employees do we have?")
                    .text()).as(mode).isEqualTo("There are 4 active and 1 inactive HR and Employee accounts in your organization.");
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "Who are the blocked employees?").text())
                    .as(mode).contains("Raj Malik").doesNotContain("Lena Fox", "Nina Park");
            // HR: active direct reports only - another status is said, never answered as "none".
            assertThat(askTurn(accountChat(WaviEvaluationWorld.HR, mode), "Who are the inactive employees?").text()).as(mode)
                    .isEqualTo("Your scope is your active direct reports, so I can't list inactive accounts. A Company Admin can "
                            + "see every account status.");
            assertThat(askTurn(accountChat(WaviEvaluationWorld.HR, mode), "How many active employees report to me?").text())
                    .as(mode).isEqualTo("2 of your 2 direct reports are active accounts.");
            // Employee: never a list or count of other people, never a general answer.
            for (String asked : List.of("Who are the inactive employees?", "List active employees.",
                    "Which employees were deactivated recently?")) {
                Turned employee = askTurn(accountChat(WaviEvaluationWorld.EMPLOYEE, mode), asked);
                assertThat(employee.text()).as(mode + " " + asked).isEqualTo(WaviTools.PEOPLE_AGGREGATE_REPLY);
            }
            // "...report to me": the established reply for a role without direct reports.
            assertThat(askTurn(accountChat(WaviEvaluationWorld.EMPLOYEE, mode), "How many active employees report to me?").text())
                    .as(mode).startsWith("Employee accounts don't have direct reports in Waypoint.");
        }
    }

    @Test
    void oneEmployeesAccountStatusAndDatesAreTheFieldsAskedNeverASummaryOrAnotherDate() {
        for (String mode : ACCOUNT_MODES) {
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "Is Lena Fox active?").text()).as(mode)
                    .isEqualTo("Lena Fox's Waypoint account is inactive.");
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "What is Raj Malik's account status?").text())
                    .as(mode).isEqualTo("Raj Malik's Waypoint account is blocked.");
            // Account creation versus joining: two different recorded dates.
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "When was Nina Park's account created?").text())
                    .as(mode).isEqualTo("Nina Park's Waypoint account was created on Fri Oct 30, 2026.");
            assertThat(askTurn(accountChat(WaviEvaluationWorld.ADMIN, mode), "When did Nina Park join?").text())
                    .as(mode).isEqualTo("Nina Park joined on 2026-11-02.");
            // HR: their direct report's account fields; anyone else is out of scope.
            assertThat(askTurn(accountChat(WaviEvaluationWorld.HR, mode), "When was Nina Park's account created?").text())
                    .as(mode).isEqualTo("Nina Park's Waypoint account was created on Fri Oct 30, 2026.");
            for (String asked : List.of("Is Lena Fox active?", "What is Raj Malik's account status?")) {
                assertThat(askTurn(accountChat(WaviEvaluationWorld.HR, mode), asked).text()).as(mode + " " + asked)
                        .isEqualTo(MyHrChatService.PERSON_NOT_IN_SCOPE_HR);
            }
            assertThat(askTurn(accountChat(WaviEvaluationWorld.EMPLOYEE, mode), "Is Lena Fox active?").text()).as(mode)
                    .isEqualTo("I can only look up your own Waypoint records, not another person's.");
        }
    }

    @Test
    void accountHistoryIsCompanyAdminOnlyFromRecordedEventsAndNeverInvented() {
        for (String mode : ACCOUNT_MODES) {
            Conversation admin = accountChat(WaviEvaluationWorld.ADMIN, mode);
            AuditQueryService audit = auditFor(admin);
            String lena = admin.ask("When was Lena Fox's account activated?").text();
            assertThat(lena).as(mode).startsWith("Account history for Lena Fox:")
                    .contains("Sat Jun 1, 2024: account created", "Tue Nov 3, 2026: account deactivated (was active)",
                            "Lena Fox's account is currently inactive.")
                    .doesNotContain("secret payload", "Ada Admin", "ADMIN-LOGIN");
            String omar = askTurn(admin, "What changed in Omar Haddad's account?").text();
            assertThat(omar).as(mode).contains("Sat Oct 10, 2026: account deactivated (was active)",
                    "Tue Oct 20, 2026: account activated (was inactive)").doesNotContain("Raj Malik", "account updated");
            // No recorded history: said, never a guessed date.
            assertThat(askTurn(admin, "When was Nina Park's account activated?").text()).as(mode)
                    .startsWith("Nina Park's Waypoint account was created on Fri Oct 30, 2026, and accounts are created active. "
                            + "No later deactivation or reactivation is recorded")
                    .doesNotContain("activated on");
            // Organization changes in a period, from the recorded status changes only.
            String recent = askTurn(admin, "Which employees were deactivated recently?").text();
            assertThat(recent).as(mode).startsWith("Account status changes in your organization in the last 30 days:")
                    .contains("Lena Fox - account deactivated", "Omar Haddad - account activated").doesNotContain("Raj Malik");
            // Every audit read ran as the verified Company Admin (the service scopes it to their organization).
            Mockito.verify(audit, Mockito.atLeastOnce()).getHistory(Mockito.eq(WaviEvaluationWorld.ADMIN.userId()), Mockito.any());
            Mockito.verify(audit, Mockito.never()).getHistory(Mockito.argThat(id -> !WaviEvaluationWorld.ADMIN.userId().equals(id)),
                    Mockito.any());
            // HR and Employee: never read the audit history.
            for (WaviEvaluationWorld.Person person : List.of(WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE)) {
                Conversation other = accountChat(person, mode);
                AuditQueryService untouched = auditFor(other);
                String history = other.ask("What changed in Nina Park's account?").text();
                String changes = other.ask("Which employees were deactivated recently?").text();
                assertThat(history + changes).as(mode + " " + person.role()).doesNotContain("Account history for", "account deactivated");
                if (person == WaviEvaluationWorld.HR) {
                    assertThat(history).as(mode).startsWith("Account history (when an account was activated or deactivated) "
                            + "is available to Company Admins only.");
                    assertThat(changes).as(mode).startsWith("Account history (who was activated or deactivated, and when) is "
                            + "available to Company Admins only.");
                }
                Mockito.verifyNoInteractions(untouched);
            }
            // History unavailable: said, not invented.
            Conversation down = accountChat(WaviEvaluationWorld.ADMIN, mode);
            assertThat(down.ask("When was Lena Fox's account activated?").text()).as(mode)
                    .startsWith("I can't read the account history right now");
        }
    }

    @Test
    void followUpsKeepThePersonAndAnswerTheNewAccountField() {
        for (String mode : ACCOUNT_MODES) {
            Conversation admin = accountChat(WaviEvaluationWorld.ADMIN, mode);
            auditFor(admin);
            assertThat(admin.ask("Is Lena Fox active?").text()).as(mode).isEqualTo("Lena Fox's Waypoint account is inactive.");
            assertThat(admin.ask("When was her account deactivated?").text()).as(mode).startsWith("Account history for Lena Fox:");
            // An independent question does not inherit the person.
            assertThat(admin.ask("What needs my approval?").text()).as(mode).doesNotContain("Lena Fox");
        }
    }

    // === Shared understanding: one people filter, routing precedence, follow-ups and answer checks ===============

    private static Conversation semChat(WaviEvaluationWorld.Person person, String mode) {
        if (mode.equals("OFF")) {
            Conversation chat = new Conversation(person);
            stubScopes(chat);
            stubRcc(chat);
            Mockito.when(chat.world.employees.listDirectReports(WaviEvaluationWorld.HR.userId()))
                    .thenReturn(List.of(RCC_PEOPLE.get(0), RCC_PEOPLE.get(1)));
            Mockito.when(chat.world.employees.accountCreatedAt(WaviEvaluationWorld.ADMIN.userId(), "c1"))
                    .thenReturn(java.time.LocalDateTime.of(2026, 10, 30, 9, 0));
            return chat;
        }
        return accountChat(person, mode);
    }

    private static final List<String> SEM_MODES = List.of("OFF", "LOW", "HIGH", "DOWN");

    @Test
    void peopleQuestionsInVariedWordingUseTheSameFilterAndTheEmployeeManagementMeaning() {
        for (String mode : SEM_MODES) {
            // "Employees" / "people" / no subject: the organization's HR and Employee accounts with that status.
            for (String asked : List.of("Who are active employees?", "Who is active?", "Who are the active people?",
                    "active staff")) {
                assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), asked).text()).as(mode + " " + asked)
                        .startsWith("4 active people in your organization:").contains("Nina Park", "Meera Iyer")
                        .doesNotContain("Lena Fox", "Raj Malik");
            }
            for (String asked : List.of("Who are inactive?", "Inactive employees", "Show inactive staff", "Who are inactive employees?",
                    "List all inactive users", "Show all the inactive accounts")) {
                assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), asked).text()).as(mode + " " + asked)
                        .isEqualTo("1 inactive person in your organization:\n- Lena Fox (QA Engineer)");
            }
            // The Employee ROLE only when named as such; HR when named.
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "How many active Employee accounts are there?").text())
                    .as(mode).isEqualTo("There are 2 active Employee accounts in your organization.");
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "Which HR users are active?").text()).as(mode)
                    .startsWith("2 active HR users in your organization:").doesNotContain("Nina Park");
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "active users count").text()).as(mode)
                    .isEqualTo("There are 4 active HR and Employee accounts in your organization.");
            // HR: active direct reports only; Employee: the established refusal - never a general answer.
            assertThat(askTurn(semChat(WaviEvaluationWorld.HR, mode), "Who is active?").text()).as(mode)
                    .startsWith("2 people among your active direct reports:");
            assertThat(askTurn(semChat(WaviEvaluationWorld.HR, mode), "Who are inactive?").text()).as(mode)
                    .startsWith("Your scope is your active direct reports, so I can't list inactive accounts.");
            // Employee: the established refusal (the router's own person-lookup refusal when it is confident) and no
            // other person's record is read - whatever the wording or status.
            for (String asked : List.of("Who is active?", "Who are inactive employees?", "List all inactive users",
                    "How many blocked accounts?")) {
                Conversation employee = semChat(WaviEvaluationWorld.EMPLOYEE, mode);
                assertThat(askTurn(employee, asked).text()).as(mode + " " + asked)
                        .isIn(WaviTools.PEOPLE_AGGREGATE_REPLY, MyHrChatService.OTHER_PERSON_REPLY);
                Mockito.verifyNoInteractions(employee.world.employees);
            }
        }
    }

    @Test
    void anUncertainStatusIsNeverAnsweredByAPartialMatch() {
        // No router: the missing detail is asked.
        for (String mode : List.of("OFF", "LOW", "DOWN")) {
            for (String asked : List.of("Who are in active employees?", "Which employees are not active?")) {
                Turned turned = askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), asked);
                assertThat(turned.text()).as(mode + " " + asked).isEqualTo(MyHrChatService.PEOPLE_STATUS_QUESTION);
            }
        }
        // Router enabled: the deterministic route steps aside and the router reads the question; a tool that cannot
        // apply an account status (anything but a people tool) is never run for it - which status is asked instead,
        // so Blocked is never silently dropped and no other subject answers.
        for (String asked : List.of("Who are in active employees?", "Which employees are not active?",
                "Who are non-active employees?", "Who is not inactive?")) {
            Conversation routed = semChat(WaviEvaluationWorld.ADMIN, "HIGH");
            Turned turned = askTurn(routed, asked);
            assertThat(routerCalls(routed)).as(asked).isEqualTo(1);
            assertThat(turned.text()).as(asked).isEqualTo(MyHrChatService.PEOPLE_STATUS_QUESTION);
        }
        // A follow-up negating the listed status is asked too.
        for (String mode : SEM_MODES) {
            Conversation listed = semChat(WaviEvaluationWorld.ADMIN, mode);
            listed.ask("Who are active employees?");
            assertThat(listed.ask("And the ones not active?").text()).as(mode).isEqualTo(MyHrChatService.PEOPLE_STATUS_QUESTION);
        }
        // Named statuses together keep each status apart, Blocked included.
        for (String mode : SEM_MODES) {
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "Who are the inactive and blocked employees?").text())
                    .as(mode).contains("Inactive (1): Lena Fox", "Blocked (1): Raj Malik");
        }
        // A status the application doesn't define is never mapped; the people it can describe are said.
        for (String mode : List.of("OFF", "LOW", "DOWN")) {
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "Which accounts are disabled?").text()).as(mode)
                    .isEqualTo(MyHrChatService.PEOPLE_QUESTION_UNCLEAR);
        }
    }

    @Test
    void statusListFollowUpsChangeTheFilterOrAnswerTypeAndKeepTheSubject() {
        for (String mode : List.of("OFF", "LOW", "DOWN")) {
            Conversation admin = semChat(WaviEvaluationWorld.ADMIN, mode);
            auditFor(admin);
            admin.ask("Who are inactive employees?");
            assertThat(admin.ask("How many?").text()).as(mode).isEqualTo("There is 1 inactive HR and Employee account in your organization.");
            assertThat(admin.ask("And active?").text()).as(mode).startsWith("4 active people in your organization:");
            assertThat(admin.ask("Only HR?").text()).as(mode).startsWith("2 active HR users in your organization:");
            Conversation history = semChat(WaviEvaluationWorld.ADMIN, mode);
            auditFor(history);
            history.ask("Who are inactive employees?");
            assertThat(history.ask("When were they deactivated?").text()).as(mode)
                    .startsWith("Account status changes in your organization in the last 30 days:").contains("Lena Fox - account deactivated");
            // An independent question keeps nothing from the list.
            Conversation independent = semChat(WaviEvaluationWorld.ADMIN, mode);
            independent.ask("Who are inactive employees?");
            assertThat(independent.ask("What needs my approval?").text()).as(mode).startsWith("Waiting for you (in your organization):");
        }
    }

    @Test
    void accountLifecycleKeepsCreationActivationAndJoiningApart() {
        for (String mode : List.of("OFF", "LOW", "DOWN")) {
            Conversation admin = semChat(WaviEvaluationWorld.ADMIN, mode);
            auditFor(admin);
            // No status change recorded: the creation date as evidence, and its limitation - never a later activation.
            assertThat(admin.ask("When was Nina Park activated?").text()).as(mode)
                    .startsWith("Nina Park's Waypoint account was created on Fri Oct 30, 2026, and accounts are created active.")
                    .contains("No later deactivation or reactivation is recorded").doesNotContain("reactivated on");
            // Recorded changes: the actual dates.
            assertThat(admin.ask("When was Omar Haddad's account reactivated?").text()).as(mode)
                    .contains("Tue Oct 20, 2026: account activated (was inactive)");
            // Joining is the employment start date, a different date.
            assertThat(admin.ask("When did Nina Park join?").text()).as(mode).isEqualTo("Nina Park joined on 2026-11-02.");
        }
    }

    @Test
    void otherWorkflowsKeepTheRecordSubjectTheQuestionNames() {
        for (String mode : List.of("OFF", "LOW", "DOWN")) {
            // A rewrite into the user's profile never answers a profile-change question.
            String employee = askTurn(semChat(WaviEvaluationWorld.EMPLOYEE, mode), "Any pending profile changes?").text();
            assertThat(employee).as(mode).doesNotStartWith("Your profile:").doesNotContain("Employee ID: WPT-1001");
            // A Company Admin's own timesheet records: the status reply, not the submission-date reply.
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "Show my rejected timesheets").text()).as(mode)
                    .isEqualTo(MyHrChatService.ADMIN_NO_OWN_TIMESHEET_STATUS);
            // Reviewer workflows keep working.
            assertThat(askTurn(semChat(WaviEvaluationWorld.ADMIN, mode), "Any pending profile changes?").text()).as(mode)
                    .contains("profile change requests").contains("waiting for review");
        }
    }
}
