package com.waypoint.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.waypoint.dto.myhr.ParsedTimesheetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.never;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Timesheet OCR can use its own Claude key (CLAUDE_TIMESHEET_OCR_API_KEY) while Wavy keeps CLAUDE_API_KEY. Only the
 * key changes: the request, the parsed result, the off switch and failure handling are exactly as before. Keys here
 * are fake and every request goes to a mock server.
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
    void theExistingOffSwitchVariableStillTurnsTheFallbackOff() throws Exception {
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
            server.verify();
        });
    }

    @Test
    void theDedicatedKeyIsEnoughOnItsOwn() {
        withService(Map.of("dedicated-api-key", DEDICATED), (service, server) -> {
            assertThat(service.isConfigured()).isTrue();
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", DEDICATED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
            server.verify();
        });
    }

    @Test
    void surroundingWhitespaceInTheDedicatedKeyIsIgnored() {
        withService(Map.of("dedicated-api-key", "  " + DEDICATED + "  "), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", DEDICATED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
            server.verify();
        });
    }

    @Test
    void withoutTheDedicatedKeyTheSharedKeyIsSentAsBefore() {
        withService(Map.of("api-key", SHARED), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", SHARED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
            server.verify();
        });
    }

    @Test
    void aBlankDedicatedKeyFallsBackToTheSharedKey() {
        withService(Map.of("api-key", SHARED, "dedicated-api-key", "   "), (service, server) -> {
            server.expect(requestTo(API_URL)).andExpect(header("x-api-key", SHARED))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isPresent();
            server.verify();
        });
    }

    @Test
    void withNoKeyAtAllNothingIsSent() {
        withService(Map.of(), (service, server) -> {
            server.expect(never(), requestTo(API_URL));
            assertThat(service.isConfigured()).isFalse();
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
            server.verify();
        });
    }

    @Test
    void theOffSwitchStillWinsOverTheDedicatedKey() {
        withService(Map.of("dedicated-api-key", DEDICATED, "enabled", "false"), (service, server) -> {
            server.expect(never(), requestTo(API_URL));
            assertThat(service.isConfigured()).isFalse();
            assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
            server.verify();
        });
    }

    // --- everything except the key is unchanged ---

    @Test
    void theRequestAndTheParsedResultAreIdenticalApartFromTheKey() {
        Sent shared = sendOnce(Map.of("api-key", SHARED));
        Sent dedicated = sendOnce(Map.of("api-key", SHARED, "dedicated-api-key", DEDICATED));

        assertThat(shared.key()).isEqualTo(SHARED);
        assertThat(dedicated.key()).isEqualTo(DEDICATED);
        // Same URL, headers (model version, content type), prompt, model, limits and document bytes.
        assertThat(dedicated.uri()).isEqualTo(shared.uri());
        assertThat(dedicated.otherHeaders()).isEqualTo(shared.otherHeaders());
        assertThat(dedicated.body()).isEqualTo(shared.body());
        // Same timesheet read from the same reply.
        assertThat(dedicated.result()).isPresent().isEqualTo(shared.result());
    }

    @Test
    void failuresKeepTheirExistingFallbackAndLogWithEitherKey() {
        for (Map<String, String> keys : List.of(Map.of("api-key", SHARED), Map.of("dedicated-api-key", DEDICATED))) {
            for (HttpStatus failure : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.INTERNAL_SERVER_ERROR)) {
                withService(keys, (service, server) -> {
                    server.expect(requestTo(API_URL)).andRespond(withStatus(failure));
                    capture();

                    assertThat(service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY")).isEmpty();
                    server.verify();
                    assertThat(appender.list).singleElement().satisfies(event -> {
                        assertThat(event.getFormattedMessage()).isEqualTo("Claude document extraction request failed for scan.pdf");
                        assertThat(event.getThrowableProxy()).isNotNull();
                    });
                    assertThat(messages()).noneMatch(message -> message.contains(DEDICATED) || message.contains(SHARED));
                });
            }
        }
    }

    // --- helpers ---

    private record Sent(String key, String uri, Map<String, List<String>> otherHeaders, String body,
                        Optional<ParsedTimesheetResponse> result) {
    }

    private Sent sendOnce(Map<String, String> settings) {
        List<Sent> sent = new ArrayList<>();
        withService(settings, (service, server) -> {
            List<MockClientHttpRequest> requests = new ArrayList<>();
            server.expect(requestTo(API_URL)).andExpect(request -> requests.add((MockClientHttpRequest) request))
                    .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
            Optional<ParsedTimesheetResponse> result = service.extract("scan".getBytes(), "scan.pdf", "doc-1", "MDY");
            server.verify();
            MockClientHttpRequest request = requests.getFirst();
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            request.getHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
            List<String> key = headers.remove("x-api-key");
            sent.add(new Sent(key == null ? null : String.join(",", key), request.getURI().toString(), headers,
                    request.getBodyAsString(), result));
        });
        return sent.getFirst();
    }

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
