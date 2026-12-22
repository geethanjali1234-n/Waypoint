package com.waypoint.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.never;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Timesheet OCR can use its own Claude key (CLAUDE_TIMESHEET_OCR_API_KEY) while Wavy keeps CLAUDE_API_KEY; without the
 * dedicated key OCR behaves exactly as before. Keys here are fake.
 */
class ClaudeDocumentExtractionKeyTest {

    private static final String API_URL = "https://claude.test/v1/messages";
    private static final String SHARED = "fake-shared-chat-key";
    private static final String DEDICATED = "fake-dedicated-ocr-key";
    private static final String REPLY = """
            {"content":[{"type":"text","text":"[{\\"date\\":\\"2026-09-01\\",\\"hours\\":8,\\"description\\":\\"\\"}]"}]}
            """;

    private final Logger logger = (Logger) LoggerFactory.getLogger(ClaudeDocumentExtractionService.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    // --- how application.yaml binds the environment variables ---

    @Test
    void theDedicatedVariableReachesOnlyTimesheetOcrAndWavyKeepsTheSharedKey() throws Exception {
        StandardEnvironment env = environment(Map.of("CLAUDE_API_KEY", SHARED, "CLAUDE_TIMESHEET_OCR_API_KEY", DEDICATED));

        assertThat(env.getProperty("waypoint.myhr.ai.claude.api-key")).isEqualTo(SHARED);
        assertThat(env.getProperty("waypoint.myhr.timesheet-document-ai.api-key")).isEqualTo(SHARED);
        assertThat(env.getProperty("waypoint.myhr.timesheet-document-ai.dedicated-api-key")).isEqualTo(DEDICATED);
    }

    @Test
    void withoutTheDedicatedVariableTheBindingIsUnchanged() throws Exception {
        StandardEnvironment env = environment(Map.of("CLAUDE_API_KEY", SHARED));

        assertThat(env.getProperty("waypoint.myhr.ai.claude.api-key")).isEqualTo(SHARED);
        assertThat(env.getProperty("waypoint.myhr.timesheet-document-ai.api-key")).isEqualTo(SHARED);
        assertThat(env.getProperty("waypoint.myhr.timesheet-document-ai.dedicated-api-key")).isEmpty();
    }

    @Test
    void theDocumentedOffSwitchVariableTurnsTheFallbackOff() throws Exception {
        StandardEnvironment env = environment(Map.of("WAYPOINT_MYHR_TIMESHEET_DOCUMENT_AI_ENABLED", "false"));

        assertThat(env.getProperty("waypoint.myhr.timesheet-document-ai.enabled")).isEqualTo("false");
    }

    // --- which key the wired service sends ---

    @Test
    void theDedicatedKeyIsSentWhenSet() {
        withService(Map.of("api-key", SHARED, "dedicated-api-key", DEDICATED), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", DEDICATED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
        });
    }

    @Test
    void theDedicatedKeyIsEnoughOnItsOwn() {
        withService(Map.of("dedicated-api-key", DEDICATED), (service, server) -> {
            assertThat(service.isConfigured()).isTrue();
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", DEDICATED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
        });
    }

    @Test
    void surroundingWhitespaceInTheDedicatedKeyIsIgnored() {
        withService(Map.of("dedicated-api-key", "  " + DEDICATED + "  "), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", DEDICATED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
        });
    }

    @Test
    void withoutTheDedicatedKeyTheSharedKeyIsSentAsBefore() {
        withService(Map.of("api-key", SHARED), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", SHARED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
        });
    }

    @Test
    void aBlankDedicatedKeyFallsBackToTheSharedKey() {
        withService(Map.of("api-key", SHARED, "dedicated-api-key", "   "), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", SHARED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
        });
    }

    @Test
    void withNoKeyAtAllNothingIsSent() {
        withService(Map.of(), (service, server) -> {
            server.expect(never(), requestTo(API_URL));
            assertThat(service.isConfigured()).isFalse();
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
        });
    }

    @Test
    void theOffSwitchStillWinsOverTheDedicatedKey() {
        withService(Map.of("dedicated-api-key", DEDICATED, "enabled", "false"), (service, server) -> {
            server.expect(never(), requestTo(API_URL));
            assertThat(service.isConfigured()).isFalse();
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
        });
    }

    // --- logs: say which key, never the key ---

    @Test
    void startupSaysWhichKeyIsUsedWithoutTheKey() {
        withService(Map.of("api-key", SHARED, "dedicated-api-key", DEDICATED), (service, server) -> {
            capture();
            service.reportKeySource();
            assertThat(messages()).singleElement().asString()
                    .contains("dedicated Timesheet OCR key (CLAUDE_TIMESHEET_OCR_API_KEY)")
                    .doesNotContain(DEDICATED).doesNotContain(SHARED);
        });
        withService(Map.of("api-key", SHARED), (service, server) -> {
            capture();
            service.reportKeySource();
            assertThat(messages()).singleElement().asString()
                    .contains("shared Claude key (CLAUDE_API_KEY)").doesNotContain(SHARED);
        });
        withService(Map.of(), (service, server) -> {
            capture();
            service.reportKeySource();
            assertThat(messages()).singleElement().asString().contains("off: no Claude API key is configured");
        });
    }

    @Test
    void springReportsTheKeySourceOnceTheApplicationIsReady() {
        RestClient.Builder builder = RestClient.builder();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "waypoint.myhr.timesheet-document-ai.dedicated-api-key", DEDICATED)));
            context.registerBean(RestClient.Builder.class, () -> builder);
            context.register(ClaudeDocumentExtractionService.class);
            context.refresh();
            capture();

            context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], context, Duration.ZERO));

            assertThat(messages()).singleElement().asString()
                    .isEqualTo("Timesheet OCR Claude fallback uses the dedicated Timesheet OCR key (CLAUDE_TIMESHEET_OCR_API_KEY)");
        }
    }

    @Test
    void aRefusedKeyFallsBackToTheLocalResultAndNamesTheKeyToCheck() {
        for (HttpStatus refused : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            withService(Map.of("api-key", SHARED, "dedicated-api-key", DEDICATED), (service, server) -> {
                server.expect(requestTo(API_URL)).andRespond(withStatus(refused)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}"));
                capture();

                assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
                server.verify();
                assertThat(appender.list).singleElement().satisfies(event -> {
                    assertThat(event.getFormattedMessage())
                            .contains("was refused (HTTP " + refused.value() + ")")
                            .contains("CLAUDE_TIMESHEET_OCR_API_KEY")
                            .doesNotContain(DEDICATED).doesNotContain(SHARED);
                    assertThat(event.getThrowableProxy()).isNull();
                });
            });
        }
    }

    @Test
    void otherFailuresKeepTheirExistingLog() {
        withService(Map.of("dedicated-api-key", DEDICATED), (service, server) -> {
            server.expect(requestTo(API_URL)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
            capture();

            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
            assertThat(appender.list).singleElement().satisfies(event -> {
                assertThat(event.getFormattedMessage()).isEqualTo("Claude document extraction request failed for scan.pdf");
                assertThat(event.getThrowableProxy()).isNotNull();
            });
        });
    }

    // --- helpers ---

    private static StandardEnvironment environment(Map<String, Object> variables) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("fakeEnvironment", new HashMap<>(variables)));
        new YamlPropertySourceLoader().load("application.yaml", new ClassPathResource("application.yaml"))
                .forEach(env.getPropertySources()::addLast);
        return env;
    }

    private void withService(Map<String, String> settings, java.util.function.BiConsumer<ClaudeDocumentExtractionService,
            MockRestServiceServer> body) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Map<String, Object> values = new HashMap<>();
            values.put("waypoint.myhr.timesheet-document-ai.api-url", API_URL);
            settings.forEach((name, value) -> values.put("waypoint.myhr.timesheet-document-ai." + name, value));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", values));
            context.registerBean(RestClient.Builder.class, () -> builder);
            context.register(ClaudeDocumentExtractionService.class);
            context.refresh();
            body.accept(context.getBean(ClaudeDocumentExtractionService.class), server);
        } finally {
            logger.detachAppender(appender);
            appender.list.clear();
        }
    }

    private void capture() {
        appender.list.clear();
        if (!appender.isStarted()) appender.start();
        logger.addAppender(appender);
    }

    private List<String> messages() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
