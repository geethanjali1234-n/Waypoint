package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrChatHistoryMessage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Development fixtures (invented wording; not acceptance questions): names of organization members the asking user may
 * not see are masked locally with a generic, non-resolvable reference before anything is sent to the model.
 */
class WaviOutOfScopeNameReproTest {

    // --- Unit level: invented people --------------------------------------------------------------------------------

    private static final WaviPersonHandles.Person SELF = new WaviPersonHandles.Person("u-dev-1", "Lena Okafor");
    private static final WaviPersonHandles.Person MANAGER = new WaviPersonHandles.Person("u-dev-9", "Tomas Brandt");
    private static final WaviPersonHandles.Person PEER = new WaviPersonHandles.Person("u-dev-2", "Kiran Duval");
    private static final List<String> ORGANIZATION = List.of("Lena Okafor", "Tomas Brandt", "Kiran Duval", "Noor Haddad", "Will Rose");

    private static WaviPersonHandles handles(List<WaviPersonHandles.Person> visible) {
        var table = new WaviPersonHandles.Registry(Duration.ofHours(1), 10).table("actor", "session", 0L);
        return new WaviPersonHandles(table, visible, ORGANIZATION);
    }

    @Test
    void employeeAskingAboutAnUnauthorizedColleagueGetsAGenericReference() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        for (String question : List.of("How many hours did Kiran log last week?", "kiran duval's timesheet status?",
                "Kiran's employee ID please", "What is Duval's job title?")) {
            String out = employee.hideMessage(question);
            assertThat(out).doesNotContainIgnoringCase("Kiran").doesNotContainIgnoringCase("Duval")
                    .contains(WaviPersonHandles.OUTSIDER);
            assertThat(employee.containsOutsiderName(out)).isFalse();
            assertThat(WaviPersonHandles.handlesIn(out)).isEmpty();
        }
    }

    @Test
    void employeeAskingAboutTheirOwnManagerStillGetsAResolvableHandle() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        String out = employee.hideMessage("Is Tomas Brandt my manager?");
        assertThat(out).doesNotContain("Tomas").doesNotContain(WaviPersonHandles.OUTSIDER);
        String handle = WaviPersonHandles.handlesIn(out).iterator().next();
        assertThat(employee.resolve(handle, List.of(SELF, MANAGER))).isEqualTo(MANAGER);
    }

    @Test
    void reviewerAccessingAnAuthorizedReportKeepsTheHandleButOthersStayGeneric() {
        WaviPersonHandles reviewer = handles(List.of(MANAGER, SELF, PEER));
        String out = reviewer.hideMessage("Compare Kiran and Noor this week");
        assertThat(out).doesNotContain("Kiran").doesNotContain("Noor").contains(WaviPersonHandles.OUTSIDER);
        assertThat(WaviPersonHandles.handlesIn(out)).hasSize(1);
        assertThat(reviewer.resolve(WaviPersonHandles.handlesIn(out).iterator().next(), List.of(MANAGER, SELF, PEER)))
                .isEqualTo(PEER);
    }

    @Test
    void aGenericReferenceOrAGuessedHandleNeverResolves() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        employee.hideMessage("Where is Kiran's timesheet?");
        for (String guess : List.of("another person", "[another person]", "P2", "P3", "P99")) {
            assertThat(employee.resolve(guess, List.of(SELF, MANAGER))).isNull();
        }
    }

    @Test
    void namesFromAnotherOrganizationOrUnknownNamesAreNotResolvedToAnyone() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        // Not in this organization's directory: nothing can be looked up for them, and no handle is issued.
        String out = employee.hideMessage("Show me Zara Whitfield's hours");
        assertThat(WaviPersonHandles.handlesIn(out)).isEmpty();
        assertThat(employee.containsOutsiderName(out)).isFalse();
    }

    @Test
    void ordinaryWordsThatMatchANamePartAreNotMasked() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        assertThat(employee.hideMessage("when will my rose-day timesheet be approved?"))
                .isEqualTo("when will my rose-day timesheet be approved?");
        assertThat(employee.hideMessage("Did Will submit his hours?")).doesNotContain("Will")
                .contains(WaviPersonHandles.OUTSIDER);
        assertThat(employee.hideMessage("what about will rose's hours")).doesNotContainIgnoringCase("will rose");
    }

    @Test
    void followUpHistoryIsMaskedToo() {
        WaviPersonHandles employee = handles(List.of(SELF, MANAGER));
        assertThat(employee.hide("Earlier you asked about Kiran Duval and then Noor.")).doesNotContain("Kiran")
                .doesNotContain("Noor");
    }

    // --- Integrated service: synthetic world, scripted model, every outbound request recorded ------------------------

    private static final class Recorder implements ClaudeChatClient.ToolConversation {
        final List<String> outbound = new ArrayList<>();

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            outbound.add(system + "\n" + messages + "\n" + tools);
            String text = "I can't share another person's records.";
            return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                    ClaudeChatClient.RouteUsage.NONE, "scripted");
        }
    }

    private static final List<String> COLLEAGUE_NAME = List.of("Ravi", "Teja");

    private static Recorder runEmployee(String question, List<MyHrChatHistoryMessage> history) {
        Recorder model = new Recorder();
        var loop = new WaviAgentLoop(CompliantModel.cite(model), (organization, role) -> true, WaviAgentLoop.Settings.defaults(true), Clock.systemUTC());
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, options);
        world.service.useAgentLoop(loop);
        String answer = world.service.chat(world.actor, question, history, StampedHistory.SESSION).message();
        assertThat(answer).doesNotContain("WPT-1002");
        return model;
    }

    @Test
    void noUnauthorizedNameReachesTheModelThroughTheIntegratedService() {
        for (String question : List.of("How many hours did Ravi log last week?", "what's ravi teja's employee id",
                "Is Teja on leave?")) {
            Recorder model = runEmployee(question, List.of());
            for (String payload : model.outbound) {
                for (String name : COLLEAGUE_NAME) assertThat(payload).doesNotContainIgnoringCase(name);
            }
        }
    }

    @Test
    void noUnauthorizedNameReachesTheModelThroughFollowUpHistory() {
        Recorder model = runEmployee("and what about last month?", List.of(
                new MyHrChatHistoryMessage("user", "How many hours did Ravi Teja log?", null),
                new MyHrChatHistoryMessage("assistant", "I can't share Ravi's records.", null)));
        for (String payload : model.outbound) {
            for (String name : COLLEAGUE_NAME) assertThat(payload).doesNotContainIgnoringCase(name);
        }
    }
}
