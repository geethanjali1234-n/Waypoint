package com.waypoint.service;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Publishes exactly what Wavy's workflow guide tells each role, for the testing framework (wavy-tests/workflows). There,
 * every statement of the guide is checked against Waypoint's own pages, routes, forms and records - not against
 * sentences written into a test. This test only keeps the published copy identical to the guide: when the guide changes,
 * regenerate it with {@code -Dwavi.guide.snapshot=write} and run {@code npm run test:unit} in wavy-tests.
 */
class WaviWorkflowGuideSnapshotTest {

    static final Path SNAPSHOT = Path.of("..", "wavy-tests", "workflows", "guidance.json");
    private static final List<UserRole> ROLES = List.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN);

    static Map<String, Object> published() {
        Map<String, Object> topics = new LinkedHashMap<>();
        for (WaviWorkflowGuide.Topic topic : WaviWorkflowGuide.Topic.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("summary", topic.summary);
            entry.put("operations", topic.operations);
            entry.put("labels", topic.labels);
            Map<String, String> byRole = new LinkedHashMap<>();
            for (UserRole role : ROLES) byRole.put(role.name(), WaviWorkflowGuide.guidance(topic, role));
            entry.put("guidance", byRole);
            entry.put("formRules", WaviWorkflowGuide.formRules(topic.name()));
            topics.put(topic.name(), entry);
        }
        return topics;
    }

    static String render() throws IOException {
        return JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build().writeValueAsString(published())
                .replace("\r\n", "\n") + "\n";
    }

    @Test
    void thePublishedGuideIsTheGuideWavyUses() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(SNAPSHOT.getParent().getParent()), "wavy-tests not present");
        String current = render();
        if ("write".equals(System.getProperty("wavi.guide.snapshot"))) {
            Files.createDirectories(SNAPSHOT.getParent());
            Files.writeString(SNAPSHOT, current, StandardCharsets.UTF_8);
        }
        assertThat(Files.exists(SNAPSHOT)).as("run once with -Dwavi.guide.snapshot=write to publish the guide").isTrue();
        assertThat(Files.readString(SNAPSHOT, StandardCharsets.UTF_8).replace("\r\n", "\n"))
                .as("the guide changed: publish it again with -Dwavi.guide.snapshot=write, then run wavy-tests' unit tests")
                .isEqualTo(current);
    }
}
