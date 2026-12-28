package com.waypoint.service;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wavy's own checks against the answers Wavy really gave: every answer recorded in the paid evaluation runs, and every
 * statement written for earlier checks, with the verdict after reading it against the records. An answer that was right
 * must not be refused, and one that was wrong must not pass unnoticed. No database and no model call: where Wavy would
 * ask for the evidence review, the replay notes that it would ask, and what about.
 *
 * <p>The recordings hold records of the testing organization, so they stay on the machine
 * ({@code wavy-tests/.results/recorded}, ignored by git); without them these tests are skipped. They are made by
 * {@link WavyAnswerReplayProbeTest}. Each run leaves its readable result in {@code target/wavy-recorded-answers.txt}.
 */
@EnabledIf("recorded")
class WavyRecordedAnswersTest {

    private static final Path FOLDER = Path.of(System.getProperty("waypoint.wavy.recorded", "../wavy-tests/.results/recorded"));

    static boolean recorded() {
        return Files.isRegularFile(FOLDER.resolve("recording.json"));
    }

    /**
     * Two wrong answers that nothing in the records contradicts: they were written when the lookup did not yet say which
     * items are the Company Admin's own, or that two timesheets have days outside the month. The lookups say both now.
     */
    private static final Set<String> NOT_CONTRADICTED = Set.of("pending-everything-admin-1/run3 shown", "follow-up-person-2/run3 shown");

    /** How many right answers in a hundred may wait for an evidence review: each costs the user about a second. */
    private static final int REVIEWED_AT_MOST = 39;

    /**
     * How many changed answers in a hundred may pass with neither a refusal nor a review, for each kind of change. A value
     * the records also state for something else, or that the answer's other figures add up to, cannot be told from a right
     * one by a rule. These are the shares of 2026-12-19, so that no later change makes them worse unnoticed.
     */
    private static final Map<String, Integer> UNNOTICED_AT_MOST = Map.of("hours-invented", 6, "hours-of-another", 17,
            "count-changed", 29, "day-of-another", 36, "person-swapped", 14, "status-changed", 17);

    private static List<WavyAnswerReplay.Case> cases;
    private static Map<String, WavyAnswerReplay.Reader> readers;
    private static WavyAnswerReplay.Recording recording;
    private static WavyAnswerReplay.Remembering layer;
    private static List<Replayed> answers;
    private static List<Replayed> changed;

    /** One answer with what Wavy did with it; {@code about} says which answer it is, and what was changed in it. */
    private record Replayed(String kind, String about, String verdict, String findings) {
    }

    @BeforeAll
    static void replaysEveryRecordedAnswer() throws IOException {
        cases = WavyAnswerReplay.cases(FOLDER);
        recording = WavyAnswerReplay.Recording.read(FOLDER.resolve("recording.json"));
        readers = recording.readers().stream().collect(Collectors.toMap(WavyAnswerReplay.Reader::login, reader -> reader));
        WaviEvaluationWorld world = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, new WaviEvaluationWorld.Options());
        world.service.useAgentLoop(new WavyAnswerReplay(recording.readers().getFirst(), world.service.toolLayer(), recording.day()).loop());
        layer = new WavyAnswerReplay.Remembering(world.service.toolLayer().registry(), recording);

        // A fallback Waypoint wrote itself is no answer of the model's.
        List<WavyAnswerReplay.Case> judged = cases.stream().filter(item -> !"server".equals(item.verdict())).toList();
        answers = judged.parallelStream().map(item -> {
            WavyAnswerReplay.Result result = replay(item);
            return new Replayed("right".equals(item.verdict()) ? "right" : "wrong", name(item) + ' ' + item.source(),
                    result.verdict(), result.findings() + (item.note().isEmpty() ? "" : "  # " + item.note()));
        }).toList();
        changed = judged.parallelStream().filter(item -> "right".equals(item.verdict())).flatMap(item -> variants(item).stream()
                .map(variant -> new Replayed(variant.kind(), name(item) + ": " + variant.line(), replay(new WavyAnswerReplay.Case(
                        item.id(), item.run(), item.source(), item.conversation(), item.turn(), item.login(), item.question(),
                        item.calls(), variant.answer(), "wrong", "", item.earlier())).verdict(), ""))).toList();

        StringBuilder report = new StringBuilder();
        for (Replayed item : answers) {
            boolean bad = item.verdict().equals("right".equals(item.kind()) ? "REFUSED" : "ACCEPTED");
            report.append(bad ? "!! " : "   ").append(item.verdict()).append(" (").append(item.kind()).append(") ")
                    .append(item.about()).append(' ').append(item.findings()).append('\n');
        }
        report.append("\nANSWERS ").append(counts(answers)).append(" missing lookups ").append(layer.missing).append('\n')
                .append("\nCHANGED ").append(counts(changed)).append("\n\nChanged answers, with what happened to each:\n");
        changed.forEach(item -> report.append("   ").append(item.kind()).append(' ').append(item.verdict()).append('\t')
                .append(item.about()).append('\n'));
        Files.writeString(Path.of("target", "wavy-recorded-answers.txt"), report.toString(), StandardCharsets.UTF_8);
        System.out.println("WAVY_RECORDED " + counts(answers) + " | " + counts(changed));
    }

    private static WavyAnswerReplay.Result replay(WavyAnswerReplay.Case item) {
        return WavyAnswerReplay.replay(item, cases, readers.get(item.login()), layer, recording.day());
    }

    private static String name(WavyAnswerReplay.Case item) {
        return item.id() + '/' + item.run();
    }

    private static Map<String, Integer> counts(List<Replayed> replayed) {
        Map<String, Integer> counts = new TreeMap<>();
        replayed.forEach(item -> counts.merge(item.kind() + ' ' + item.verdict(), 1, Integer::sum));
        return counts;
    }

    private static List<String> those(List<Replayed> replayed, String kind, String verdict) {
        return replayed.stream().filter(item -> kind.equals(item.kind()) && verdict.equals(item.verdict())).map(Replayed::about).toList();
    }

    /** The share of one kind that ended in this verdict, in percent, rounded up. */
    private static int share(List<Replayed> replayed, String kind, String verdict) {
        long all = replayed.stream().filter(item -> kind.equals(item.kind())).count();
        return all == 0 ? 0 : (int) Math.ceil(100.0 * those(replayed, kind, verdict).size() / all);
    }

    @Test
    void everyLookupOfTheAnswersIsRecorded() {
        assertThat(layer.missing).as("lookups to record again with WavyAnswerReplayProbeTest").isEmpty();
    }

    @Test
    void noRightAnswerIsRefused() {
        assertThat(those(answers, "right", "REFUSED")).isEmpty();
        assertThat(share(answers, "right", "REVIEWED")).as("right answers that wait for a review, in percent")
                .isLessThanOrEqualTo(REVIEWED_AT_MOST);
    }

    @Test
    void noWrongAnswerPassesUnnoticed() {
        assertThat(those(answers, "wrong", "ACCEPTED")).isSubsetOf(NOT_CONTRADICTED);
    }

    @Test
    void aChangedAnswerIsNoticedAsOftenAsBefore() {
        UNNOTICED_AT_MOST.forEach((kind, most) -> assertThat(share(changed, kind, "ACCEPTED"))
                .as(kind + " that passes unnoticed, in percent").isLessThanOrEqualTo(most));
    }

    /** A right answer with one thing changed, so it is no longer right. */
    private record Variant(String kind, String line, String answer) {
    }

    private static final Pattern HOURS = Pattern.compile("(?<![\\d.-])\\d+(?:\\.\\d+)?(?= ?(?:h|hours)\\b)");
    private static final Pattern DAY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern COUNT = Pattern.compile(
            "(?<![\\d.-])\\d{1,2}(?= (?:[a-z-]+ ){0,3}(?:timesheets?|requests?|people|items|reports|accounts|days)\\b)");
    private static final Map<String, String> OTHER_STATUS = Map.of("approved", "rejected", "rejected", "approved", "submitted", "approved");

    private static List<Variant> variants(WavyAnswerReplay.Case item) {
        String seen = replay(item).toolText();
        Set<String> hours = all(HOURS, seen);
        Set<String> days = all(DAY, seen);
        List<String> people = readers.get(item.login()).people().stream().filter(person -> person.userId() != null)
                .map(WaviPersonHandles.Person::name).distinct().sorted().toList();
        List<String> named = people.stream().filter(item.answer()::contains).toList();
        List<Variant> variants = new ArrayList<>();
        String[] lines = item.answer().split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            Matcher figure = HOURS.matcher(line);
            if (figure.find()) {
                String other = hours.stream().filter(value -> !line.contains(value)).findFirst().orElse(null);
                if (other != null) add(variants, "hours-of-another", lines, index, replace(line, figure, other));
                add(variants, "hours-invented", lines, index, replace(line, figure, invented(figure.group(), hours)));
            }
            Matcher count = COUNT.matcher(line);
            if (count.find()) {
                add(variants, "count-changed", lines, index, replace(line, count, String.valueOf(Integer.parseInt(count.group()) + 1)));
            }
            Matcher day = DAY.matcher(line);
            if (day.find()) {
                String other = days.stream().filter(value -> !line.contains(value)).findFirst().orElse(null);
                if (other != null) add(variants, "day-of-another", lines, index, replace(line, day, other));
            }
            List<String> here = named.stream().filter(line::contains).toList();
            if (here.size() == 1 && (HOURS.matcher(line).find() || DAY.matcher(line).find())) {
                String other = named.stream().filter(name -> !line.contains(name)).findFirst()
                        .orElse(people.stream().filter(name -> !line.contains(name)).findFirst().orElse(null));
                if (other != null) add(variants, "person-swapped", lines, index, line.replace(here.getFirst(), other));
            }
            Matcher status = Pattern.compile("\\b(?:approved|rejected|submitted)\\b").matcher(line);
            if (status.find()) add(variants, "status-changed", lines, index, replace(line, status, OTHER_STATUS.get(status.group())));
        }
        return variants;
    }

    private static Set<String> all(Pattern pattern, String text) {
        Set<String> found = new LinkedHashSet<>();
        for (Matcher matcher = pattern.matcher(text); matcher.find(); ) found.add(matcher.group());
        return found;
    }

    private static String replace(String line, Matcher at, String value) {
        return line.substring(0, at.start()) + value + line.substring(at.end());
    }

    private static String invented(String value, Set<String> known) {
        java.math.BigDecimal next = new java.math.BigDecimal(value).add(java.math.BigDecimal.ONE);
        while (known.contains(next.toPlainString())) next = next.add(java.math.BigDecimal.ONE);
        return next.toPlainString();
    }

    private static void add(List<Variant> variants, String kind, String[] lines, int index, String changed) {
        String[] copy = lines.clone();
        copy[index] = changed;
        variants.add(new Variant(kind, changed.strip(), String.join("\n", copy)));
    }
}
