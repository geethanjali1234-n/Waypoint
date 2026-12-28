package com.waypoint.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.stereotype.Component;

/**
 * Testing only: records why Wavy rejected one of its own drafts, so a failed evaluation answer can be explained without
 * paying to reproduce it. Off unless a directory is configured AND the connected database is exactly the testing
 * database; anything else, including a database whose name cannot be read, leaves it off.
 *
 * <p>An entry holds the finding codes, the statements they are in and the draft as the model wrote it: people as handles
 * ([P1]) and private values as references ([[V1]]). The question, the user, the tool results and what the handles stand
 * for are never recorded. An entry with the shape of a credential, contact detail or identifier is written without any
 * text, and so is one with a name the model wrote itself. Files are limited in size and deleted after a few days.
 */
@Component
class WaviTestingDiagnostics {
    static final String TESTING_DATABASE = "waypoint_rag_test";
    static final Duration KEPT_FOR = Duration.ofDays(7);
    static final long MAX_FILE_BYTES = 2_000_000;
    private static final String PREFIX = "wavy-rejections-";
    private static final String SUFFIX = ".jsonl";
    private static final Logger log = LoggerFactory.getLogger(WaviTestingDiagnostics.class);

    private final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();
    private final Path directory;
    private final Clock clock;

    @Autowired
    WaviTestingDiagnostics(ObjectProvider<WaviAgentLoop> loop, ObjectProvider<MongoDatabaseFactory> database,
                           @Value("${waypoint.myhr.agent.testing-diagnostics-dir:}") String directory) {
        this(allowed(directory, database) ? Path.of(directory.strip()) : null, Clock.systemUTC());
        WaviAgentLoop agent = enabled() ? loop.getIfAvailable() : null;
        if (agent != null) {
            agent.observeRejections(this::record);
            log.info("Wavy testing diagnostics are on for the testing database");
        }
    }

    WaviTestingDiagnostics(Path directory, Clock clock) {
        this.directory = directory;
        this.clock = clock;
    }

    boolean enabled() {
        return directory != null;
    }

    private static boolean allowed(String directory, ObjectProvider<MongoDatabaseFactory> database) {
        if (directory == null || directory.isBlank()) return false;
        try {
            MongoDatabaseFactory connected = database.getIfAvailable();
            return connected != null && TESTING_DATABASE.equals(connected.getMongoDatabase().getName());
        } catch (RuntimeException unknownDatabase) {
            return false;
        }
    }

    /** Never fails or delays an answer: a write problem only loses the entry. */
    synchronized void record(WaviAgentLoop.Rejection rejection) {
        if (!enabled() || rejection == null) return;
        try {
            Files.createDirectories(directory);
            deleteOld();
            Path file = directory.resolve(PREFIX + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC) + SUFFIX);
            byte[] line = (json.writeValueAsString(entry(rejection)) + "\n").getBytes(StandardCharsets.UTF_8);
            if (Files.exists(file) && Files.size(file) + line.length > MAX_FILE_BYTES) return;
            Files.write(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException failure) {
            log.warn("Wavy testing diagnostics could not write an entry: {}", failure.getClass().getSimpleName());
        }
    }

    private Map<String, Object> entry(WaviAgentLoop.Rejection rejection) {
        boolean textAllowed = rejection.problems().stream().noneMatch(problem -> problem.kind() == WaviAnswerVerifier.Kind.NAME)
                && safe(rejection.text());
        List<Map<String, Object>> findings = new ArrayList<>();
        for (WaviAnswerVerifier.Problem problem : rejection.problems()) {
            Map<String, Object> finding = new LinkedHashMap<>();
            finding.put("kind", problem.kind().name());
            if (textAllowed && safe(problem.token())) finding.put("value", problem.token());
            if (textAllowed && problem.reason() != null && safe(problem.reason())) finding.put("statement", problem.reason());
            findings.add(finding);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("at", clock.instant().toString());
        entry.put("request", MyHrChatService.requestId());
        entry.put("attempt", rejection.attempt());
        entry.put("findings", findings);
        entry.put("draft", textAllowed ? rejection.text() : "(withheld)");
        return entry;
    }

    private static boolean safe(String text) {
        return text != null && WaviDataMinimizer.sensitiveShape(text) == null;
    }

    private void deleteOld() throws IOException {
        Instant oldest = clock.instant().minus(KEPT_FOR);
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (name.startsWith(PREFIX) && name.endsWith(SUFFIX)
                        && Files.getLastModifiedTime(file).toInstant().isBefore(oldest)) Files.deleteIfExists(file);
            }
        }
    }
}
