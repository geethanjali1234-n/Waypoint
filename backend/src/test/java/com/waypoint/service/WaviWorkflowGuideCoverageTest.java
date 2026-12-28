package com.waypoint.service;

import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps the single workflow catalog (WaviWorkflowGuide) complete and true to the application: every My HR operation a
 * user can perform has guidance, every operation and page label the guidance relies on still exists, and every topic
 * answers for every My HR role. The application itself (controllers, pages) is the source of truth.
 */
class WaviWorkflowGuideCoverageTest {

    /** Account operations of the My HR sign-in and profile menu, served by the shared AuthController. */
    private static final Set<String> MY_HR_AUTH_PATHS = Set.of("/api/auth/change-password",
            "/api/auth/first-login/change-password", "/api/auth/change-email", "/api/auth/change-email/request",
            "/api/auth/change-email/confirm", "/api/auth/forgot-password", "/api/auth/verify-reset-otp",
            "/api/auth/reset-password");

    /** Write operations no page offers to a user; each states why it has no guidance. */
    private static final Map<String, String> NOT_A_USER_OPERATION = Map.ofEntries(
            Map.entry("PUT /api/myhr/document-requests/{}/offer-letter", "legacy server-side offer letter flow; no page uses it"),
            Map.entry("POST /api/myhr/document-requests/{}/offer-letter/generate", "legacy server-side offer letter flow; no page uses it"),
            Map.entry("POST /api/myhr/document-requests/{}/offer-letter/send", "legacy endpoint that always refuses"),
            Map.entry("POST /api/myhr/document-requests/{}/fulfillment-email", "resend endpoint that no page calls"),
            Map.entry("POST /api/myhr/chat", "Wavy itself"),
            Map.entry("POST /api/myhr/organization-settings/wavy-ai/disable", "organization opt-out API without a page"),
            Map.entry("PUT /api/myhr/organization-settings/profile/login-id", "login IDs are read-only in the pages; no page calls it"),
            Map.entry("POST /api/myhr/knowledge/external-processing/documents/{}/approve", "no page calls it"),
            Map.entry("POST /api/myhr/knowledge/external-processing/documents/{}/revoke", "no page calls it"),
            // Organization Settings no longer shows the Google email card (production 8c19f56); only that unused
            // component calls these.
            Map.entry("POST /api/myhr/organization-settings/email/google/connect", "Organization Settings no longer offers it"),
            Map.entry("POST /api/myhr/organization-settings/email/google/test", "Organization Settings no longer offers it"),
            Map.entry("DELETE /api/myhr/organization-settings/email/google", "Organization Settings no longer offers it"));

    /**
     * Dialogs a page opens that are not a workflow of their own: the confirmation or details of a step the guide already
     * names (shown in brackets), so the guide need not repeat their titles.
     */
    private static final Map<String, String> PAGE_ELEMENTS_NOT_GUIDED = Map.of(
            "Timesheet details", "the details of a timesheet listed under Delegated Access > Timesheets (TIMESHEET_REVIEW)",
            "Reject document request", "the confirmation of Reject request (DOCUMENT_RESPOND)",
            "Apply organization signature?", "the confirmation of Apply Signature (I983)",
            "Resend sign-in details", "the dialog of Edit email & resend (EMPLOYEE_CREATE)",
            "Send timesheet reminders?", "the confirmation of Send to selected or Send to matching filters (PAYROLL_READINESS)");

    private static final List<UserRole> MY_HR_ROLES = List.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN);

    @Test
    void profileSummaryEditingIsGuidedOnlyForCompanyAdminsAsProductionAllows() {
        assertThat(WaviWorkflowGuide.guidance("EMPLOYEE_ACCOUNT", UserRole.COMPANY_ADMIN))
                .contains("choose Edit next to Profile Summary", "Edit Profile Summary", "Save Changes",
                        "their sign-in email does not change", "use Edit email & resend", "6-digit PIN",
                        "HR and Employee accounts in your organization");
        assertThat(WaviWorkflowGuide.guidance("EMPLOYEE_ACCOUNT", UserRole.HR))
                .contains("Only a Company Admin can edit someone's Profile Summary").doesNotContain("Edit Profile Summary");
        assertThat(WaviWorkflowGuide.guidance("EMPLOYEE_ACCOUNT", UserRole.EMPLOYEE))
                .contains("Only a Company Admin can edit the Profile Summary", "submit a profile change request")
                .doesNotContain("Edit Profile Summary");
    }

    @Test
    void everyMyHrWriteOperationIsExplainedByATopic() {
        Set<String> explained = explainedOperations();
        List<String> missing = writeOperations().stream()
                .filter(operation -> !explained.contains(operation) && !NOT_A_USER_OPERATION.containsKey(operation))
                .toList();
        assertThat(missing).as("My HR operations without workflow guidance").isEmpty();
    }

    @Test
    void everyOperationNamedByTheCatalogOrItsExceptionsExists() {
        Set<String> real = writeOperations();
        assertThat(explainedOperations().stream().filter(operation -> !real.contains(operation)).toList())
                .as("catalog operations that no controller serves").isEmpty();
        assertThat(NOT_A_USER_OPERATION.keySet().stream().filter(operation -> !real.contains(operation)).toList())
                .as("stale exceptions").isEmpty();
    }

    @Test
    void everyTopicGuidesEveryMyHrRoleAndNoOtherRole() {
        for (WaviWorkflowGuide.Topic topic : WaviWorkflowGuide.Topic.values()) {
            for (UserRole role : MY_HR_ROLES) {
                assertThat(WaviWorkflowGuide.guidance(topic, role)).as(topic + " for " + role).isNotBlank();
            }
            assertThat(WaviWorkflowGuide.guidance(topic, UserRole.JOB_SEEKER)).as(topic + " outside My HR").isNull();
            assertThat(topic.summary).as(topic + " summary").isNotBlank();
        }
    }

    @Test
    void workflowHelpOffersEveryTopicWithItsSummaryAndKnowledgeBaseHasItsOwnTool() {
        String descriptions = WaviWorkflowGuide.topicDescriptions();
        for (String topic : WaviWorkflowGuide.offeredTopicNames()) {
            assertThat(descriptions).contains(topic + " = " + WaviWorkflowGuide.find(topic).orElseThrow().summary);
        }
        assertThat(WaviWorkflowGuide.offeredTopicNames()).doesNotContain("KNOWLEDGE_BASE")
                .hasSize(WaviWorkflowGuide.Topic.values().length - 1);
    }

    @Test
    void everyPageLabelExistsInTheFrontendAndIsUsedByItsGuidance() throws IOException {
        Path source = Path.of("..", "frontend", "src");
        Assumptions.assumeTrue(Files.isDirectory(source), "frontend source not present");
        String pages;
        try (Stream<Path> files = Files.walk(source)) {
            pages = files.filter(Files::isRegularFile)
                    .filter(file -> file.toString().endsWith(".js") || file.toString().endsWith(".jsx"))
                    .filter(file -> !file.toString().replace('\\', '/').contains("/test/")
                            && !file.toString().replace('\\', '/').contains("/components/chatbot/"))
                    .map(WaviWorkflowGuideCoverageTest::read)
                    .collect(Collectors.joining("\n")).replace("&amp;", "&");
        }
        List<String> notOnAPage = new ArrayList<>();
        List<String> unused = new ArrayList<>();
        for (WaviWorkflowGuide.Topic topic : WaviWorkflowGuide.Topic.values()) {
            String allGuidance = MY_HR_ROLES.stream().map(role -> WaviWorkflowGuide.guidance(topic, role))
                    .collect(Collectors.joining("\n")).toLowerCase();
            for (String label : topic.labels) {
                if (!pages.contains(label)) notOnAPage.add(topic + ": " + label);
                if (!allGuidance.contains(label.toLowerCase())) unused.add(topic + ": " + label);
            }
        }
        assertThat(notOnAPage).as("labels the pages don't show").isEmpty();
        assertThat(unused).as("labels the guidance doesn't use").isEmpty();
    }

    /**
     * The other direction: every way a My HR page offers to start a workflow (an action card's title and button) and
     * every dialog it opens is in the guide, or is the confirmation or details of a step the guide names. A new or
     * renamed page element fails here until the guide says what it does, so the guide cannot quietly fall behind.
     */
    @Test
    void everyActionCardAndDialogOfTheMyHrPagesIsInTheGuide() throws IOException {
        Path source = Path.of("..", "frontend", "src", "pages", "myhr");
        Assumptions.assumeTrue(Files.isDirectory(source), "frontend source not present");
        String guide = Stream.of(WaviWorkflowGuide.Topic.values())
                .flatMap(topic -> MY_HR_ROLES.stream().map(role -> WaviWorkflowGuide.guidance(topic, role)))
                .collect(Collectors.joining("\n")).toLowerCase();
        Set<String> offered = new TreeSet<>();
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : files.filter(Files::isRegularFile).filter(file -> file.toString().endsWith(".jsx"))
                    .filter(file -> !file.toString().replace('\\', '/').contains("/test/")).toList()) {
                offered.addAll(pageElements(read(file).replace("&amp;", "&")));
            }
        }
        assertThat(offered).as("page scan").contains("Enter Timesheet", "Request a Profile Change", "Change Role");
        assertThat(offered.stream().filter(element -> !guide.contains(element.toLowerCase())
                && !PAGE_ELEMENTS_NOT_GUIDED.containsKey(element)).toList())
                .as("page actions and dialogs the guide does not describe").isEmpty();
        assertThat(PAGE_ELEMENTS_NOT_GUIDED.keySet().stream().filter(element -> !offered.contains(element)).toList())
                .as("stale page exceptions").isEmpty();
    }

    private static final java.util.regex.Pattern ELEMENT = java.util.regex.Pattern.compile("<(ActionCard|Modal)\\b");
    private static final java.util.regex.Pattern TEXT = java.util.regex.Pattern.compile("\\b(title|actionLabel)=\"([^\"]+)\"");

    /** The static title and button of each action card, and the static title of each dialog, in one page's source. */
    static Set<String> pageElements(String page) {
        Set<String> elements = new TreeSet<>();
        for (var element = ELEMENT.matcher(page); element.find(); ) {
            boolean card = element.group(1).equals("ActionCard");
            for (var text = TEXT.matcher(ownAttributes(page, element.end())); text.find(); ) {
                if (card || text.group(1).equals("title")) elements.add(text.group(2));
            }
        }
        return elements;
    }

    /** A JSX opening tag's own attributes: up to its closing bracket, without the props in braces (icons, footers). */
    private static String ownAttributes(String page, int from) {
        StringBuilder own = new StringBuilder();
        int depth = 0;
        for (int at = from; at < page.length() && at < from + 4_000; at++) {
            char c = page.charAt(at);
            if (c == '{') depth++;
            else if (c == '}') depth--;
            else if (depth == 0 && c == '>') break;
            else if (depth == 0) own.append(c);
        }
        return own.toString();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<String> explainedOperations() {
        return Stream.of(WaviWorkflowGuide.Topic.values()).flatMap(topic -> topic.operations.stream())
                .map(WaviWorkflowGuideCoverageTest::normalize).collect(Collectors.toCollection(TreeSet::new));
    }

    /** "METHOD /path" of every write endpoint of the My HR controllers and the My HR account operations. */
    private static Set<String> writeOperations() {
        // Every controller in the code, whatever its on/off switch (a component scan would skip the conditional ones).
        Set<String> operations = new TreeSet<>();
        for (Class<?> controller : restControllers()) {
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String[] bases = base == null || base.path().length == 0 ? new String[] {""} : base.path();
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) continue;
                String[] paths = mapping.path().length == 0 ? new String[] {""} : mapping.path();
                for (RequestMethod verb : mapping.method()) {
                    if (verb == RequestMethod.GET || verb == RequestMethod.HEAD || verb == RequestMethod.OPTIONS) continue;
                    for (String prefix : bases) {
                        for (String path : paths) {
                            String full = prefix + path;
                            if (full.startsWith("/api/myhr") || MY_HR_AUTH_PATHS.contains(full)) {
                                operations.add(normalize(verb.name() + " " + full));
                            }
                        }
                    }
                }
            }
        }
        assertThat(operations).as("controller scan").hasSizeGreaterThan(50);
        return operations;
    }

    private static List<Class<?>> restControllers() {
        try {
            var resolver = new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
            var readers = new org.springframework.core.type.classreading.CachingMetadataReaderFactory(resolver);
            List<Class<?>> controllers = new ArrayList<>();
            for (var resource : resolver.getResources("classpath*:com/waypoint/controller/**/*.class")) {
                var metadata = readers.getMetadataReader(resource).getAnnotationMetadata();
                if (metadata.hasAnnotation(RestController.class.getName())) {
                    controllers.add(Class.forName(metadata.getClassName()));
                }
            }
            return controllers;
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String normalize(String operation) {
        return operation.replaceAll("\\{[^}]*}", "{}");
    }
}
