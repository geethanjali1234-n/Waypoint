package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE (scripted model): the people the user may see are read once for all the tool calls Claude asks for in one
 * step, not once per call - each read is five service reads (own record, team, requestable employees and two
 * delegated-access reads). Each step reads the scope again, so a grant revoked during the turn takes effect at the
 * next step, and a person outside the scope still resolves to no one.
 */
class WaviStepPeopleReadsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);
    private static final ExternalRecordProcessingAuthorization ALLOW = (organization, role) -> true;
    private static final WaviAgentLoop.Settings DEFAULTS = WaviAgentLoop.Settings.defaults(true);
    private static final String NOT_FOUND = "No one matching that among the people this user may see";

    private static final class Script implements ClaudeChatClient.ToolConversation {
        final List<List<Map<String, Object>>> requests = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        private final Function<Integer, ClaudeChatClient.ToolTurn> behaviour;

        Script(Function<Integer, ClaudeChatClient.ToolTurn> behaviour) {
            this.behaviour = behaviour;
        }

        @Override
        public ClaudeChatClient.ToolTurn next(String system, List<Map<String, Object>> messages,
                                              List<ClaudeChatClient.ToolDefinition> tools, boolean allowTools, int max) {
            requests.add(List.copyOf(messages));
            return behaviour.apply(calls.incrementAndGet());
        }
    }

    /** One step in which Claude asks for a timesheet lookup for each of these people at once. */
    private static ClaudeChatClient.ToolTurn lookUp(int step, String... people) {
        List<ClaudeChatClient.ToolCall> calls = new ArrayList<>();
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (int i = 0; i < people.length; i++) {
            String id = "toolu_" + step + "_" + i;
            Map<String, Object> input = Map.of("person", people[i]);
            calls.add(new ClaudeChatClient.ToolCall(id, WaviRecordTools.GET_TIMESHEETS, input));
            blocks.add(Map.of("type", "tool_use", "id", id, "name", WaviRecordTools.GET_TIMESHEETS, "input", input));
        }
        return new ClaudeChatClient.ToolTurn(null, calls, blocks, ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static ClaudeChatClient.ToolTurn say(String text) {
        return new ClaudeChatClient.ToolTurn(text, List.of(), List.of(Map.of("type", "text", "text", text)),
                ClaudeChatClient.RouteUsage.NONE, "scripted");
    }

    private static List<WaviPersonHandles.Person> people(WaviEvaluationWorld.Person... members) {
        List<WaviPersonHandles.Person> people = new ArrayList<>();
        for (WaviEvaluationWorld.Person member : members) {
            people.add(new WaviPersonHandles.Person(member.userId(), member.name()));
        }
        return people;
    }

    private static List<WaviPersonHandles.Person> everyone() {
        return people(WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE, WaviEvaluationWorld.COLLEAGUE);
    }

    private static void run(Script model, WaviAgentLoop.Scope scope) {
        var loop = WaviAgentLoop.withRecordTools(CompliantModel.cite(model), ALLOW, DEFAULTS, Clock.systemUTC());
        var options = new WaviEvaluationWorld.Options();
        options.semanticRouter = WaviEvaluationWorld.RouterBehaviour.UNAVAILABLE;
        var world = new WaviEvaluationWorld(WaviEvaluationWorld.HR, options);
        world.service.useAgentLoop(loop);
        loop.run(world.actor, "show their timesheets", List.of(), null, TODAY, world.service.toolLayer(), scope);
    }

    /** The tool results Claude was given after the given step (1 = the results of its first tool step). */
    private static List<String> resultsAfter(Script model, int step) {
        List<String> results = new ArrayList<>();
        Object content = model.requests.get(step).getLast().get("content");
        if (content instanceof List<?> blocks) {
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                    results.add(String.valueOf(map.get("content")));
                }
            }
        }
        return results;
    }

    /** Runs one HR turn with a single step that looks up these people together, and counts the scope reads. */
    private static int scopeReadsFor(String... people) {
        Script model = new Script(call -> call == 1 ? lookUp(1, people) : say("Done."));
        AtomicInteger reads = new AtomicInteger();
        run(model, new WaviAgentLoop.Scope("session-1", () -> {
            reads.incrementAndGet();
            return everyone();
        }));
        // Every lookup really ran, and found its person: one result each, none of them "no one matching".
        assertThat(resultsAfter(model, 1)).as("tool results").hasSize(people.length).noneMatch(r -> r.contains(NOT_FOUND));
        return reads.get();
    }

    @Test
    void peopleNamedTogetherInOneStepAreResolvedAgainstOneReadOfTheScope() {
        int one = scopeReadsFor("Asha Rao");
        int three = scopeReadsFor("Asha Rao", "Ravi Teja", "Asha");
        assertThat(three).as("scope reads with three person lookups in one step").isEqualTo(one);
    }

    @Test
    void aGrantRevokedBetweenStepsTakesEffectAtTheNextStep() {
        AtomicBoolean revoked = new AtomicBoolean();
        Script model = new Script(call -> switch (call) {
            case 1 -> lookUp(1, "Ravi Teja");
            case 2 -> {
                // Access to Ravi is removed after the first step's results and before the second step runs.
                revoked.set(true);
                yield lookUp(2, "Ravi Teja");
            }
            default -> say("Done.");
        });
        run(model, new WaviAgentLoop.Scope("session-1", () -> revoked.get()
                ? people(WaviEvaluationWorld.HR, WaviEvaluationWorld.EMPLOYEE) : everyone()));
        assertThat(resultsAfter(model, 1)).hasSize(1).noneMatch(r -> r.contains(NOT_FOUND));
        assertThat(resultsAfter(model, 2)).hasSize(1).allMatch(r -> r.contains(NOT_FOUND));
    }

    @Test
    void aPersonOutsideTheScopeStillResolvesToNoOne() {
        Script model = new Script(call -> call == 1 ? lookUp(1, "Someone Unknown") : say("Done."));
        run(model, new WaviAgentLoop.Scope("session-1", WaviStepPeopleReadsTest::everyone));
        assertThat(resultsAfter(model, 1)).hasSize(1).allMatch(r -> r.contains(NOT_FOUND));
    }
}
