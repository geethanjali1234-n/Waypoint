package com.waypoint.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Month;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks a model-written answer against TYPED evidence instead of scanning its prose for patterns of English
 * capitalisation. The evidence is what the model was allowed to see (authorized tool results, the user's own message,
 * the verified exchange before it) plus counts the server derives from those results (list rows, distinct people).
 *
 * <p>What is verified, independent of the answer's language:
 * <ul>
 *   <li><b>Figures</b> (digits): each number, and each date, must be present in the evidence, be one of its derived
 *       counts, or be calculated from stated figures (see {@code calculated}). Dates are compared as dates, so "2026-11-02", "2.11.2026" and "Nov 2, 2026" are the same fact, and
 *       numbers are compared by value ("08" is 8). A list marker ("1.", "2)") needs no evidence. The model is told to
 *       write numbers as digits; a spelled-out number cannot be checked and is not.</li>
 *   <li><b>People</b>: the answer refers to people with handles ({@code [P1]}); every handle must be one the model was
 *       shown. A handle it was never given is an invented person.</li>
 *   <li><b>Withheld results</b>: a {@code [[L1]]} placeholder must be one the server issued.</li>
 *   <li><b>Plain names</b> (a person written out): only where capitalisation is a usable signal. In a language that
 *       capitalises every noun (German) a capital means nothing, so that check is switched off by measuring how many
 *       words in the answer are capitalised, not by naming languages; the handle rule above then carries the people check.</li>
 * </ul>
 *
 * It cannot prove a sentence true: a figure that is in the evidence but attached to the wrong thing passes. It rejects
 * what the evidence cannot support, which is the class of error that fabricates facts.
 */
final class WaviAnswerVerifier {

    enum Kind { NUMBER, DATE, UNKNOWN_HANDLE, UNKNOWN_PLACEHOLDER, NAME, UNRESOLVED_HANDLE,
        /** A count was asked and the tool results state numbers, but the answer states none. */
        MISSING_COUNT,
        /** The answer does not say which results it is based on, or cites one that was not a successful read. */
        BASIS,
        /** A figure or date that IS in the records, stated for a different person, status or period than its record's. */
        ASSOCIATION,
        /** A calculation over a list Waypoint said is incomplete, presented as if it covered everything. */
        INCOMPLETE,
        /** The question names a person the answer neither addresses nor looked up. */
        UNADDRESSED }

    /** One unsupported claim: its kind and the exact text, safe to show the model and to record for diagnostics. */
    record Problem(Kind kind, String token) {
        @Override
        public String toString() {
            return kind + ":" + token;
        }
    }

    /**
     * The statuses records carry (timesheets, requests, accounts): a figure stated "approved" must come from an approved
     * record. Taken from the domain's own status types, so it is the same for every question.
     */
    static final Set<String> STATUS_WORDS;

    static {
        Set<String> words = new LinkedHashSet<>();
        List<Enum<?>[]> types = List.of(com.waypoint.enums.TimesheetStatus.values(),
                com.waypoint.enums.ProfileChangeStatus.values(), com.waypoint.enums.DocumentRequestStatus.values(),
                com.waypoint.enums.AccountStatus.values(), com.waypoint.enums.PayrollReadinessState.values());
        for (Enum<?>[] values : types) {
            for (Enum<?> value : values) {
                if (value.name().length() >= 4) words.add(value.name());
            }
        }
        STATUS_WORDS = Set.copyOf(words);
    }

    /**
     * Waypoint's own vocabulary, from the domain's types: every status, role, employment type, document type, request
     * field, audit category and payroll state, and the calendar's month and day names. These may be written capitalised
     * ("Awaiting Approval", "Offer Letter", "December") without being taken for a person's name; no person's name comes
     * from them, so an invented name is still caught.
     */
    static final String DOMAIN_VOCABULARY;

    static {
        StringBuilder words = new StringBuilder();
        List<Enum<?>[]> types = List.of(com.waypoint.enums.UserRole.values(), com.waypoint.enums.AccountStatus.values(),
                com.waypoint.enums.EmploymentType.values(), com.waypoint.enums.TimesheetStatus.values(),
                com.waypoint.enums.TimesheetEntryType.values(), com.waypoint.enums.ProfileChangeStatus.values(),
                com.waypoint.enums.ProfileChangeField.values(), com.waypoint.enums.DocumentRequestStatus.values(),
                com.waypoint.enums.RequestedDocumentType.values(), com.waypoint.enums.DocumentType.values(),
                com.waypoint.enums.PayrollReadinessState.values(), com.waypoint.enums.PayrollReadinessResponsibility.values(),
                com.waypoint.enums.AuditEventCategory.values(), com.waypoint.enums.AuditActionType.values(),
                com.waypoint.enums.NotificationType.values(), com.waypoint.enums.WorkMode.values());
        for (Enum<?>[] values : types) {
            for (Enum<?> value : values) words.append(value.name().replace('_', ' ')).append(' ');
        }
        for (java.time.Month month : java.time.Month.values()) {
            words.append(month.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH)).append(' ')
                    .append(month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH)).append(' ');
        }
        for (java.time.DayOfWeek day : java.time.DayOfWeek.values()) {
            words.append(day.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH)).append(' ');
        }
        DOMAIN_VOCABULARY = words.toString();
    }

    /** One line of a cited result, with what qualifies the figures on it: whose, which status, which dates. */
    record Line(String text, Set<String> numbers, Set<String> people, Set<String> statuses, boolean row,
                List<LocalDate[]> periods, Set<LocalDate> dates) {
    }

    /**
     * Evidence the answer is checked against. Three kinds, kept apart:
     * <ul>
     *   <li><b>Records</b>: the results of record reads made in THIS turn that the answer cites ({@link #addResult}).
     *       Only they can support a figure, a date, a value reference or a person.</li>
     *   <li><b>The user's words</b> ({@link #addUserText}): what the user asserted. A figure or date the user typed can
     *       be repeated only next to a figure the records support (a comparison) or in a question back to the user; on
     *       its own it is the user's claim, not a fact, so "you have 99" is not supported by the user having said 99.</li>
     *   <li><b>Server context</b> ({@link #addContext}): today's date.</li>
     * </ul>
     * Earlier answers are not evidence at all: a follow-up that states a fact reads it again.
     */
    static final class Evidence {
        final Set<String> numbers = new HashSet<>();
        final Set<LocalDate> dates = new HashSet<>();
        final Set<Integer> structuralCounts = new HashSet<>();
        /** Every figure stated by a cited result: kept for diagnostics; a calculation must quote its operands. */
        final List<java.math.BigDecimal> figures = new ArrayList<>();
        final Set<String> handles = new LinkedHashSet<>();
        final Set<String> placeholders = new LinkedHashSet<>();
        final Set<String> words = new HashSet<>();
        /** What the user typed: repeatable only alongside a supported figure, or in a question back to them. */
        final Set<String> echoNumbers = new HashSet<>();
        final Set<LocalDate> echoDates = new HashSet<>();
        final List<Line> lines = new ArrayList<>();

        /** Every status the cited records carry. */
        Set<String> recordStatuses() {
            Set<String> all = new HashSet<>();
            for (Line line : lines) all.addAll(line.statuses());
            return all;
        }
        int maxRows;
        /** A cited result lists only part of the matching records: its rows cannot be counted or added up as all. */
        boolean incomplete;
        /** The user wrote in a language that capitalises its nouns, so a capital says nothing about a name. */
        boolean capitalNounLanguage;

        /**
         * The user's own words. A sample of the language the answer will be in (where capitals stand alone on nouns,
         * name detection by capitals is off), the people they named (as handles), and their figures and dates - which
         * are claims, not evidence (see the class comment).
         */
        void addUserText(String text) {
            if (text == null) return;
            handles.addAll(WaviPersonHandles.handlesIn(text));
            for (Matcher token = NUMBER.matcher(stripMarkers(text)); token.find(); ) {
                echoNumbers.add(normalize(token.group()));
                echoNumbers.add(normalize(token.group().replace(',', '.')));
                if (COMPOSITE.matcher(token.group()).find()) {
                    for (String part : token.group().split("[:/-]")) if (!part.isEmpty()) echoNumbers.add(normalize(part));
                }
            }
            for (LocalDate date : datesIn(text)) {
                echoDates.add(date);
                echoNumbers.add(normalize(String.valueOf(date.getDayOfMonth())));
                echoNumbers.add(normalize(String.valueOf(date.getMonthValue())));
                echoNumbers.add(normalize(String.valueOf(date.getYear())));
            }
            addWords(text);
            if (!capitalSignalUsable(text)) capitalNounLanguage = true;
        }

        /** A complete tool result AS THE MODEL SAW IT (handles in place of names). */
        void addResult(String shown) {
            addResult(shown, true);
        }

        /**
         * A cited tool result as the model saw it: its figures, dates, handles, value references, and its lines with
         * what qualifies each figure. {@code complete} is false when the result lists only part of the matching records:
         * its rows are then not a count of anything.
         */
        void addResult(String shown, boolean complete) {
            addResult(shown, complete, List.of());
        }

        /**
         * A cited tool result with its listed records as typed rows. The rows are the evidence for which person,
         * status, period and date each figure belongs to; the rendered row lines are then not parsed for those
         * relationships. Summary lines (counts, totals) the server wrote are still read from the text.
         */
        void addResult(String shown, boolean complete, List<WaviToolResult.Row> rows) {
            boolean typed = rows != null && !rows.isEmpty();
            addContext(shown);
            if (shown == null) return;
            Matcher notice = WITHHELD_NOTICE.matcher(shown);
            if (notice.find()) placeholders.add(notice.group(1));
            for (Matcher value = WaviDataMinimizer.VALUE_PLACEHOLDER.matcher(shown); value.find(); ) {
                placeholders.add(value.group());
            }
            String plainFigures = withoutDates(stripMarkers(shown));
            for (Matcher token = DECIMAL.matcher(plainFigures); token.find(); ) {
                try {
                    figures.add(new java.math.BigDecimal(token.group()));
                } catch (NumberFormatException ignored) {
                    // not a plain figure
                }
            }
            List<String> blocks = new ArrayList<>();
            for (String text : shown.split("\n")) {
                if (text.isBlank()) continue;
                // A listed record (or its continuation) is taken from its typed row below, not from its rendering.
                if (typed && LIST_ROW.matcher(text).find()) {
                    blocks.add(text);
                    continue;
                }
                if (typed && text.startsWith("    ")) {
                    if (!blocks.isEmpty()) blocks.set(blocks.size() - 1, blocks.get(blocks.size() - 1) + "\n" + text);
                    continue;
                }
                lines.add(line(text));
            }
            if (typed) {
                // Each listed record with everything its rendering states about it (who it waits on, who asked, the
                // reviewer, its step): checked as one record, paired with its typed row when the order is certain.
                boolean paired = blocks.size() == rows.size();
                for (int i = 0; i < rows.size(); i++) {
                    lines.add(paired ? recordLine(rows.get(i), blocks.get(i)) : typedLine(rows.get(i)));
                }
            }
            if (!complete) {
                incomplete = true;
                return;
            }
            int listed = (int) shown.lines().filter(line -> LIST_ROW.matcher(line).find()).count();
            structuralCounts.add(listed);
            maxRows = Math.max(maxRows, listed);
            structuralCounts.add(WaviPersonHandles.handlesIn(shown).size());
        }

        /**
         * Server-computed periods (the calendar, the range a read searched): their DATES only. Their day, month and
         * year numbers never become supported figures, so "8 items" is not backed by the 8th of a month.
         */
        void addPeriods(String text) {
            if (text == null) return;
            dates.addAll(datesIn(text));
        }

        /** Server-stated context (today's date) and cited results: figures, dates, handles and words. */
        void addContext(String text) {
            if (text == null) return;
            handles.addAll(WaviPersonHandles.handlesIn(text));
            for (Matcher token = NUMBER.matcher(stripMarkers(text)); token.find(); ) {
                addNumberToken(token.group());
            }
            for (LocalDate date : datesIn(text)) {
                dates.add(date);
                numbers.add(normalize(String.valueOf(date.getDayOfMonth())));
                numbers.add(normalize(String.valueOf(date.getMonthValue())));
                numbers.add(normalize(String.valueOf(date.getYear())));
            }
            addWords(text);
        }

        /** Vocabulary that is allowed to appear capitalised (product, page and role names, tool descriptions). */
        void addWords(String text) {
            if (text == null) return;
            Matcher matcher = WORD.matcher(text);
            while (matcher.find()) addForms(matcher.group());
        }

        /** A fact a tool states explicitly (for example a count it computed). */
        void addFact(long value) {
            numbers.add(normalize(Long.toString(value)));
            structuralCounts.add((int) Math.max(0, Math.min(Integer.MAX_VALUE, value)));
        }

        /** A word and its equivalent forms: possessive, apostrophe style, accents, and the parts of a hyphenated name. */
        private void addForms(String word) {
            String form = normalizeWord(word);
            if (form.isEmpty()) return;
            words.add(form);
            if (form.indexOf('-') > 0) {
                for (String part : form.split("-")) {
                    if (!part.isEmpty()) words.add(part);
                }
            }
        }

        boolean knows(String word) {
            String form = normalizeWord(word);
            if (form.isEmpty() || words.contains(form)) return true;
            if (form.indexOf('-') > 0) {
                for (String part : form.split("-")) {
                    if (!part.isEmpty() && !words.contains(part)) return false;
                }
                return true;
            }
            return false;
        }

        private void addNumberToken(String token) {
            numbers.add(normalize(token));
            numbers.add(normalize(token.replace(',', '.')));
            // The parts of a time, a range or a date stand alone ("17:00" supports 17); the fraction of a decimal
            // does not ("38.5" does not support 5).
            if (COMPOSITE.matcher(token).find()) {
                for (String part : token.split("[:/-]")) {
                    if (!part.isEmpty()) numbers.add(normalize(part));
                }
            }
        }
    }

    /** A result line and its qualifiers: the people on it, the status of each figure's field, its dates and periods. */
    static Line line(String text) {
        String plain = stripMarkers(text);
        Set<String> numbers = new HashSet<>();
        for (Matcher token = NUMBER.matcher(withoutDates(plain)); token.find(); ) numbers.add(normalize(token.group()));
        Set<String> people = new LinkedHashSet<>(WaviPersonHandles.handlesIn(text));
        String start = text.stripLeading();
        if (start.startsWith("- you") || text.contains("(you)")) people.add("you");
        Set<String> statuses = statusesIn(text);
        List<LocalDate[]> periods = new ArrayList<>();
        for (Matcher range = PERIOD.matcher(text); range.find(); ) {
            try {
                LocalDate from = LocalDate.parse(range.group(1));
                LocalDate to = LocalDate.parse(range.group(2));
                periods.add(new LocalDate[]{from.isAfter(to) ? to : from, from.isAfter(to) ? from : to});
            } catch (java.time.DateTimeException notADate) {
                // not a period
            }
        }
        return new Line(text, numbers, people, statuses, start.startsWith("- "), periods, datesIn(text));
    }

    /** Record statuses the answer states that none of the cited result texts carry. */
    static Set<String> statusesNotIn(String answer, java.util.Collection<String> cited) {
        Set<String> stated = statusesIn(stripMarkers(answer));
        for (String text : cited) stated.removeAll(statusesIn(text));
        stated.removeIf(status -> statedInWording(status, cited));
        return stated;
    }

    /** A typed row as a verifier line: its figures, its subject's handle, its status, its period and dates. */
    static Line typedLine(WaviToolResult.Row row) {
        Set<String> numbers = new HashSet<>();
        // Each figure with its field name ("approved hours 152"): a status its field names qualifies that figure
        // (see fieldStatuses), so "152 approved hours" on a CORRECTION_REQUIRED payroll row is the row's own figure.
        List<String> fields = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> figure : row.figures().entrySet()) {
            if (figure.getValue() == null) continue;
            String value = normalize(figure.getValue().toPlainString());
            numbers.add(value);
            fields.add(figure.getKey() + " " + value);
        }
        Set<String> people = new LinkedHashSet<>();
        if (row.subject() != null) {
            String subject = row.subject().strip();
            if (subject.equals("you") || subject.endsWith("(you)")) people.add("you");
            people.addAll(WaviPersonHandles.handlesIn(subject));
        }
        Set<String> statuses = new LinkedHashSet<>();
        if (row.status() != null && STATUS_WORDS.contains(row.status())) statuses.add(row.status());
        List<LocalDate[]> periods = new ArrayList<>();
        if (row.from() != null && row.to() != null) {
            periods.add(row.from().isAfter(row.to()) ? new LocalDate[]{row.to(), row.from()} : new LocalDate[]{row.from(), row.to()});
        }
        Set<LocalDate> dates = new LinkedHashSet<>(row.dates().values());
        if (row.from() != null) dates.add(row.from());
        if (row.to() != null) dates.add(row.to());
        return new Line(String.join(" | ", fields), numbers, people, statuses, true, periods, dates);
    }

    /**
     * A typed row together with its rendered record: the row's figures, status, period and dates stay authoritative;
     * the record's other people (waiting on, asked by, reviewer, "you") and its other dates are added, so a sentence
     * about the record is checked against the whole record.
     */
    static Line recordLine(WaviToolResult.Row row, String rendered) {
        Line base = typedLine(row);
        Line shown = line(rendered);
        Set<String> people = new LinkedHashSet<>(base.people());
        people.addAll(shown.people());
        if (YOU_ON_RECORD.matcher(rendered).find()) people.add("you");
        // The record's typed status governs; the rendering's status words count only for a row that has none.
        Set<String> statuses = new LinkedHashSet<>(base.statuses().isEmpty() ? shown.statuses() : base.statuses());
        Set<LocalDate> dates = new LinkedHashSet<>(base.dates());
        dates.addAll(shown.dates());
        List<LocalDate[]> periods = new ArrayList<>(base.periods());
        if (periods.isEmpty()) periods.addAll(shown.periods());
        return new Line(base.text(), base.numbers(), people, statuses, true, periods, dates);
    }

    /** "you" named on a record in a role (waiting on you, by you, for you, awaiting your review). */
    private static final Pattern YOU_ON_RECORD = Pattern.compile("(?i)\\b(?:on|by|for|awaiting) you(?:r)?\\b|\\byou \\(");

    /**
     * Whether the cited texts state a status in their own step wording: every word of it on one line ("awaiting
     * Company Admin approval" states AWAITING_APPROVAL; "waiting on" and "awaiting" state PENDING).
     */
    private static boolean statedInWording(String status, java.util.Collection<String> cited) {
        List<String> parts = List.of(status.toLowerCase(Locale.ROOT).split("_"));
        for (String text : cited) {
            for (String lineText : text.split("\n")) {
                String lower = " " + lineText.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", " ") + " ";
                if (parts.stream().allMatch(part -> lower.contains(" " + part + " "))) return true;
                if ("PENDING".equals(status) && (lower.contains(" waiting on ") || lower.contains(" awaiting "))) return true;
            }
        }
        return false;
    }

    private static Set<String> statusesIn(String text) {
        Set<String> found = new LinkedHashSet<>();
        if (text == null) return found;
        String upper = " " + text.toUpperCase(Locale.ROOT).replaceAll("[^A-Z_]+", " ") + " ";
        String spaced = upper.replace('_', ' ');
        for (String status : STATUS_WORDS) {
            if (upper.contains(" " + status + " ") || spaced.contains(" " + status.replace('_', ' ') + " ")) found.add(status);
        }
        return found;
    }

    private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,:/-]\\d+)*");
    /** A number written with a time, range or date separator (not a decimal point or comma). */
    private static final Pattern COMPOSITE = Pattern.compile("[:/-]");
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}'\u2019-]*");
    private static final Pattern CAPITALISED = Pattern.compile("\\p{Lu}\\p{Ll}[\\p{L}'\u2019-]*");
    private static final Pattern LIST_ROW = Pattern.compile("^\\s*(?:[-*\u2022]|\\d{1,3}[.)])\\s+\\S");
    private static final Pattern LIST_MARKER = Pattern.compile("(?m)^\\s*(\\d{1,3})[.)](?=\\s)");
    private static final Pattern WITHHELD_NOTICE = Pattern.compile("^(\\[\\[L\\d{1,4}\\]\\]) - this result is withheld");
    private static final Pattern HANDLE_TEXT = Pattern.compile("\\[P\\d{1,4}\\]");
    /** A withheld result ([[L1]]) or a value Waypoint fills in ([[V1]]): issued by the server, never a claim. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\[\\[[LV]\\d{1,4}\\]\\]");
    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern DAY_FIRST_DATE = Pattern.compile("(\\d{1,2})[./](\\d{1,2})[./](\\d{4})");
    /** The server's own date format: "Mon Nov 2, 2026" or "Nov 2, 2026". */
    private static final Pattern SERVER_DATE = Pattern.compile("(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun),?\\s+)?(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+(\\d{1,2}),?\\s+(\\d{4})");
    /** The share of words that are isolated capitalised nouns above which capitalisation says nothing about names. */
    static final double ISOLATED_CAPITAL_LIMIT = 0.20;

    private WaviAnswerVerifier() {
    }

    /**
     * Whether the answer has the form the turn's interpretation asked for. A COUNT question whose tool results state
     * numbers must be answered with a number, which {@link #verify} then checks against the evidence like any other.
     * Other operations are not checked here, and a question whose results state no number is not checked at all.
     */
    static List<Problem> answerType(String answer, Evidence evidence, WaviQuestionUnderstanding.Operation asked) {
        if (asked != WaviQuestionUnderstanding.Operation.COUNT || answer == null || answer.isBlank()
                || evidence.numbers.isEmpty()) {
            return List.of();
        }
        return NUMBER.matcher(answer).find() ? List.of() : List.of(new Problem(Kind.MISSING_COUNT, "count"));
    }

    static List<Problem> verify(String answer, Evidence evidence) {
        List<Problem> problems = new ArrayList<>();
        if (answer == null || answer.isBlank()) {
            problems.add(new Problem(Kind.NUMBER, "(empty answer)"));
            return problems;
        }
        for (Matcher matcher = HANDLE_TEXT.matcher(answer); matcher.find(); ) {
            String handle = matcher.group().substring(1, matcher.group().length() - 1);
            if (!evidence.handles.contains(handle)) problems.add(new Problem(Kind.UNKNOWN_HANDLE, matcher.group()));
        }
        for (Matcher matcher = PLACEHOLDER.matcher(answer); matcher.find(); ) {
            if (!evidence.placeholders.contains(matcher.group())) problems.add(new Problem(Kind.UNKNOWN_PLACEHOLDER, matcher.group()));
        }
        // Pass 1, over the whole answer: the figures the records support. They are the operands a calculation may use.
        List<java.math.BigDecimal> quoted = new ArrayList<>();
        for (String sentence : sentences(answer)) {
            for (Matcher token = NUMBER.matcher(figuresOf(sentence)); token.find(); ) {
                String value = token.group();
                if (!recordNumber(value, evidence)) continue;
                try {
                    quoted.add(new java.math.BigDecimal(value.replace(',', '.')));
                } catch (NumberFormatException notPlain) {
                    // a time or a range: supported, but not an operand
                }
            }
        }
        // Pass 2, sentence by sentence: every figure and date is a record's (and attached to the right record), a
        // calculation shown from quoted record figures, or the user's own value repeated next to a record's.
        for (String sentence : recordUnits(answer)) {
            Set<String> people = WaviPersonHandles.handlesIn(sentence);
            // Only statuses the cited records actually carry qualify a figure: "pending" said of timesheets whose
            // status is SUBMITTED is a synonym, not a claim about another status.
            Set<String> statuses = new LinkedHashSet<>(statusesIn(stripMarkers(sentence)));
            statuses.retainAll(evidence.recordStatuses());
            List<Set<LocalDate>> sentenceDates = dateTokens(sentence);
            boolean recordValue = PLACEHOLDER.matcher(sentence).find();
            List<Problem> echoes = new ArrayList<>();
            for (Set<LocalDate> readings : sentenceDates) {
                String shown = readings.iterator().next().toString();
                if (readings.stream().anyMatch(evidence.dates::contains)) {
                    recordValue = true;
                    if (!associated(readings.stream().map(LocalDate::toString).toList(), true, people, statuses, List.of(), evidence)) {
                        problems.add(new Problem(Kind.ASSOCIATION, shown));
                    }
                } else if (readings.stream().anyMatch(evidence.echoDates::contains)) {
                    echoes.add(new Problem(Kind.DATE, shown));
                } else {
                    problems.add(new Problem(Kind.DATE, shown));
                }
            }
            String figures = figuresOf(sentence);
            for (Matcher token = NUMBER.matcher(figures); token.find(); ) {
                String value = token.group();
                boolean percent = PERCENT_AFTER.matcher(figures).region(token.end(), figures.length()).lookingAt();
                if (recordNumber(value, evidence)) {
                    recordValue = true;
                    if (!associated(List.of(normalize(value), normalize(value.replace(',', '.'))), false, people, statuses,
                            sentenceDates, evidence)) {
                        problems.add(new Problem(Kind.ASSOCIATION, value));
                    }
                } else if (calculatedFromQuoted(value, quoted, percent)) {
                    recordValue = true;
                    // Rows of an incomplete list are not all the records: no total, average or share over them.
                    if (evidence.incomplete) problems.add(new Problem(Kind.INCOMPLETE, value));
                } else if (evidence.echoNumbers.contains(normalize(value))
                        || evidence.echoNumbers.contains(normalize(value.replace(',', '.')))) {
                    echoes.add(new Problem(Kind.NUMBER, value));
                } else {
                    problems.add(new Problem(Kind.NUMBER, value));
                }
            }
            // The user's own figure or date, repeated: fine beside a record's (a comparison) or asked back as a question;
            // on its own it would present the user's claim as a fact.
            if (!echoes.isEmpty() && !recordValue && !isQuestion(sentence)) problems.addAll(echoes);
        }
        if (!evidence.capitalNounLanguage && capitalSignalUsable(withoutHandles(answer))) {
            problems.addAll(unknownNames(withoutHandles(answer), evidence));
        }
        return dedupe(problems);
    }

    /** The answer in sentences (a decimal point is not a sentence end; a line break is). */
    static List<String> sentences(String answer) {
        List<String> out = new ArrayList<>();
        for (String part : SENTENCE_END.split(answer)) {
            if (!part.isBlank()) out.add(part);
        }
        return out;
    }

    /**
     * The answer in the units its values are checked in: a list item together with its indented continuation lines is
     * one record (all it says is about that record); other text is split into sentences.
     */
    static List<String> recordUnits(String answer) {
        List<String> out = new ArrayList<>();
        StringBuilder prose = new StringBuilder();
        StringBuilder item = null;
        for (String text : answer.split("\n", -1)) {
            boolean listed = LIST_ROW.matcher(text).find();
            boolean continuation = item != null && !listed && !text.isBlank() && Character.isWhitespace(text.charAt(0));
            if (continuation) {
                item.append('\n').append(text);
                continue;
            }
            if (item != null) {
                out.add(item.toString());
                item = null;
            }
            if (listed) {
                out.addAll(sentences(prose.toString()));
                prose.setLength(0);
                item = new StringBuilder(text);
            } else {
                prose.append(text).append('\n');
            }
        }
        if (item != null) out.add(item.toString());
        out.addAll(sentences(prose.toString()));
        return out;
    }

    private static boolean isQuestion(String sentence) {
        String text = sentence.strip();
        return text.endsWith("?") || text.startsWith("¿");
    }

    /** A sentence's figures to check: list markers, handles, placeholders and dates removed (dates are checked as dates). */
    private static String figuresOf(String sentence) {
        String stripped = LIST_MARKER.matcher(stripMarkers(sentence)).replaceAll(" ");
        return withoutDates(stripped);
    }

    private static String withoutDates(String text) {
        return DAY_FIRST_DATE.matcher(ISO_DATE.matcher(SERVER_DATE.matcher(text).replaceAll(" ")).replaceAll(" ")).replaceAll(" ");
    }

    /**
     * Whether a record value is attached to a record it belongs to. The lines of the cited results that state the
     * value are its records; the sentence's people (handles), statuses and dates must agree with at least one of them.
     * A line that names no person, carries no status or has no date says nothing on that point (a total is no one's
     * in particular). A value no line states (a server fact, today's date) has nothing to disagree with.
     */
    private static boolean associated(List<String> forms, boolean date, Set<String> people, Set<String> statuses,
                                      List<Set<LocalDate>> sentenceDates, Evidence evidence) {
        if (people.isEmpty() && statuses.isEmpty() && sentenceDates.isEmpty()) return true;
        List<Line> stating = new ArrayList<>();
        for (Line line : evidence.lines) {
            boolean states = date
                    ? forms.stream().anyMatch(form -> line.dates().contains(LocalDate.parse(form)))
                    : forms.stream().anyMatch(line.numbers()::contains);
            if (states) stating.add(line);
        }
        if (stating.isEmpty()) return true;
        for (Line line : stating) {
            boolean person = people.isEmpty() || line.people().isEmpty()
                    || line.people().stream().anyMatch(people::contains);
            Set<String> lineStatuses = fieldStatuses(line, forms, date);
            boolean status = statuses.isEmpty() || lineStatuses.isEmpty() || lineStatuses.stream().anyMatch(statuses::contains);
            boolean period = date || sentenceDates.isEmpty() || (line.periods().isEmpty() && line.dates().isEmpty())
                    || sentenceDates.stream().anyMatch(readings -> readings.stream().anyMatch(day -> covers(line, day)));
            if (person && status && period) return true;
        }
        return false;
    }

    /** The statuses that qualify a value on a record row: those in the value's own field, else the row's. */
    private static Set<String> fieldStatuses(Line line, List<String> forms, boolean date) {
        for (String field : line.text().split("[|;,]")) {
            boolean here;
            if (date) {
                Set<LocalDate> inField = datesIn(field);
                here = forms.stream().anyMatch(form -> inField.contains(LocalDate.parse(form)));
            } else {
                Set<String> numbers = new HashSet<>();
                for (Matcher token = NUMBER.matcher(withoutDates(stripMarkers(field))); token.find(); ) {
                    numbers.add(normalize(token.group()));
                }
                here = forms.stream().anyMatch(numbers::contains);
            }
            if (here) {
                Set<String> own = statusesIn(field);
                // A record row's status qualifies every value on it; a summary line's only the value beside it.
                return own.isEmpty() ? (line.row() ? line.statuses() : Set.of()) : own;
            }
        }
        return line.row() ? line.statuses() : Set.of();
    }

    private static boolean covers(Line line, LocalDate day) {
        if (line.dates().contains(day)) return true;
        for (LocalDate[] period : line.periods()) {
            if (!day.isBefore(period[0]) && !day.isAfter(period[1])) return true;
        }
        return false;
    }

    /** A figure the records state: as written, as a time or range of stated parts, or a count of a complete result. */
    private static boolean recordNumber(String token, Evidence evidence) {
        if (evidence.numbers.contains(normalize(token))) return true;
        if (evidence.numbers.contains(normalize(token.replace(',', '.')))) return true;
        // A time or a range: every part must itself be supported. A decimal is supported only as the whole number.
        String[] parts = token.split("[:/-]");
        if (COMPOSITE.matcher(token).find() && parts.length > 1) {
            boolean all = true;
            for (String part : parts) {
                if (!part.isEmpty() && !evidence.numbers.contains(normalize(part))) {
                    all = false;
                    break;
                }
            }
            if (all) return true;
        }
        // Derived counts: the rows of a complete result, or the people it names.
        return token.chars().allMatch(Character::isDigit) && token.length() <= 3
                && evidence.structuralCounts.contains(Integer.parseInt(token));
    }

    /**
     * A figure calculated from record figures the answer itself quotes - it shows its working: a total of several, the
     * difference of two, or their ratio, average (a total over a count) or percentage (a number followed by %), rounded
     * as written ("33%" or "33.3%" for 1 of 3; a whole-number ratio or average must be exact). A figure that is merely
     * obtainable from numbers somewhere in the results is not supported: the operands must be in the answer.
     */
    private static boolean calculatedFromQuoted(String token, List<java.math.BigDecimal> quoted, boolean percent) {
        java.math.BigDecimal value;
        try {
            value = new java.math.BigDecimal(token.replace(',', '.')).stripTrailingZeros();
        } catch (NumberFormatException notPlain) {
            return false;
        }
        if (quoted.size() < 2) return false;
        if (!percent && sumOfQuoted(value, quoted)) return true;
        int dot = token.replace(',', '.').indexOf('.');
        int decimals = dot < 0 ? 0 : token.length() - dot - 1;
        double near = 0.5 * Math.pow(10, -decimals) + 1e-9;
        double target = value.doubleValue();
        java.math.BigDecimal written = value.setScale(decimals, java.math.RoundingMode.HALF_UP);
        int operands = Math.min(quoted.size(), MAX_QUOTED_OPERANDS);
        for (int i = 0; i < operands; i++) {
            for (int j = 0; j < operands; j++) {
                if (i == j) continue;
                java.math.BigDecimal a = quoted.get(i);
                java.math.BigDecimal b = quoted.get(j);
                if (!percent && a.subtract(b).compareTo(value) == 0) return true;
                if (b.signum() == 0) continue;
                double result = percent ? a.doubleValue() / b.doubleValue() * 100 : a.doubleValue() / b.doubleValue();
                if (Math.abs(result - target) > near) continue;
                if (!percent && decimals == 0 && Math.abs(result - target) > 1e-9) continue;
                if (java.math.BigDecimal.valueOf(result).setScale(decimals, java.math.RoundingMode.HALF_UP)
                        .compareTo(written) == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A total of two or more of the quoted figures ("40, 32 and 38 hours - 110 together"). */
    private static boolean sumOfQuoted(java.math.BigDecimal value, List<java.math.BigDecimal> quoted) {
        if (quoted.size() > MAX_QUOTED_ADDENDS) return false;
        for (int subset = 1; subset < (1 << quoted.size()); subset++) {
            if (Integer.bitCount(subset) < 2) continue;
            java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
            for (int index = 0; index < quoted.size(); index++) {
                if ((subset & (1 << index)) != 0) sum = sum.add(quoted.get(index));
            }
            if (sum.compareTo(value) == 0) return true;
        }
        return false;
    }

    /** Supported figures in one answer that a stated total may add up (2^12 combinations at most). */
    private static final int MAX_QUOTED_ADDENDS = 12;
    /** Quoted figures considered as the operands of a difference, ratio or percentage. */
    private static final int MAX_QUOTED_OPERANDS = 40;
    private static final Pattern DECIMAL = Pattern.compile("(?<![\\d.])\\d+(?:\\.\\d+)?(?![\\d.])");
    /** A percentage: the number is followed by a percent sign or word. */
    private static final Pattern PERCENT_AFTER = Pattern.compile(
            "\\s*(?:%|percent\\b|per\\s?cent\\b|prozent\\b|por\\s+ciento\\b|pour\\s?cent\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** A sentence ends at . ! ? followed by space, or at a line break; "38.5" does not end one. */
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?。])\\s+|\\n+");
    /** A work period as Waypoint writes it: "2026-11-02 to 2026-11-08". */
    private static final Pattern PERIOD = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\s+to\\s+(\\d{4}-\\d{2}-\\d{2})");

    private static List<Problem> unknownNames(String answer, Evidence evidence) {
        List<Problem> problems = new ArrayList<>();
        Matcher words = WORD.matcher(answer);
        List<String> run = new ArrayList<>();
        boolean runStartsSentence = false;
        int previousEnd = 0;
        while (words.find()) {
            String word = words.group();
            boolean contiguous = !run.isEmpty() && answer.substring(previousEnd, words.start()).chars().allMatch(c -> c == ' ');
            if (CAPITALISED.matcher(word).matches()) {
                if (!contiguous) {
                    flush(run, runStartsSentence, evidence, problems);
                    run.clear();
                    runStartsSentence = startsSentence(answer, words.start());
                }
                run.add(word);
            } else {
                flush(run, runStartsSentence, evidence, problems);
                run.clear();
            }
            previousEnd = words.end();
        }
        flush(run, runStartsSentence, evidence, problems);
        return problems;
    }

    private static void flush(List<String> run, boolean startsSentence, Evidence evidence, List<Problem> problems) {
        if (run.size() < 2) return;
        // A sentence's first word is capitalised whatever it is.
        List<String> checked = run.subList(startsSentence ? 1 : 0, run.size());
        if (checked.isEmpty()) return;
        long unknown = checked.stream().filter(word -> !evidence.knows(word)).count();
        // Mostly unknown: a person's name, or a title that appears nowhere the model was allowed to look.
        if (unknown > 0 && unknown * 2 >= checked.size()) problems.add(new Problem(Kind.NAME, String.join(" ", run)));
    }

    /**
     * Whether capital letters tell a name from a common noun in this answer. In a language that capitalises every noun
     * (German) capitals are scattered through the sentence on single words; a person's name is a RUN of capitalised
     * words. So the signal is lost only when several capitalised words stand alone between lowercase ones: a name
     * does not make it unusable (it is a run), and neither does one stray proper noun.
     */
    static boolean capitalSignalUsable(String answer) {
        List<String> words = new ArrayList<>();
        List<Boolean> sentenceStart = new ArrayList<>();
        Matcher matcher = WORD.matcher(answer);
        while (matcher.find()) {
            words.add(matcher.group());
            sentenceStart.add(startsSentence(answer, matcher.start()));
        }
        int considered = 0;
        int isolated = 0;
        for (int index = 0; index < words.size(); index++) {
            String word = words.get(index);
            if (word.length() < 4 || sentenceStart.get(index)) continue;
            considered++;
            boolean capital = Character.isUpperCase(word.codePointAt(0));
            boolean previousCapital = index > 0 && !sentenceStart.get(index) && Character.isUpperCase(words.get(index - 1).codePointAt(0));
            boolean nextCapital = index + 1 < words.size() && !sentenceStart.get(index + 1)
                    && Character.isUpperCase(words.get(index + 1).codePointAt(0));
            if (capital && !previousCapital && !nextCapital) isolated++;
        }
        return !(isolated >= 2 && isolated / (double) Math.max(1, considered) >= ISOLATED_CAPITAL_LIMIT);
    }

    private static boolean startsSentence(String text, int index) {
        for (int position = index - 1; position >= 0; position--) {
            char c = text.charAt(position);
            if (c == ' ' || c == '\t') continue;
            return c == '\n' || c == '.' || c == '!' || c == '?' || c == ':' || c == '-' || c == '*' || c == '\u2022'
                    || c == '\u00bf' || c == '\u00a1' || c == ')';
        }
        return true;
    }

    /** Every date a text can be read as stating (an ambiguous 02.11.2026 contributes both readings): evidence side. */
    static Set<LocalDate> datesIn(String text) {
        Set<LocalDate> dates = new LinkedHashSet<>();
        for (Set<LocalDate> readings : dateTokens(text)) dates.addAll(readings);
        return dates;
    }

    /** One entry per date written in the text, each with the readings it can have: answer side. */
    static List<Set<LocalDate>> dateTokens(String text) {
        List<Set<LocalDate>> tokens = new ArrayList<>();
        if (text == null) return tokens;
        for (Matcher matcher = ISO_DATE.matcher(text); matcher.find(); ) {
            Set<LocalDate> readings = new LinkedHashSet<>();
            add(readings, Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)));
            if (!readings.isEmpty()) tokens.add(readings);
        }
        for (Matcher matcher = DAY_FIRST_DATE.matcher(text); matcher.find(); ) {
            int first = Integer.parseInt(matcher.group(1));
            int second = Integer.parseInt(matcher.group(2));
            int year = Integer.parseInt(matcher.group(3));
            Set<LocalDate> readings = new LinkedHashSet<>();
            add(readings, year, second, first);   // day.month.year
            add(readings, year, first, second);   // month/day/year
            if (!readings.isEmpty()) tokens.add(readings);
        }
        for (Matcher matcher = SERVER_DATE.matcher(text); matcher.find(); ) {
            Set<LocalDate> dates = new LinkedHashSet<>();
            Month month = switch (matcher.group(1)) {
                case "Jan" -> Month.JANUARY;
                case "Feb" -> Month.FEBRUARY;
                case "Mar" -> Month.MARCH;
                case "Apr" -> Month.APRIL;
                case "May" -> Month.MAY;
                case "Jun" -> Month.JUNE;
                case "Jul" -> Month.JULY;
                case "Aug" -> Month.AUGUST;
                case "Sep" -> Month.SEPTEMBER;
                case "Oct" -> Month.OCTOBER;
                case "Nov" -> Month.NOVEMBER;
                default -> Month.DECEMBER;
            };
            add(dates, Integer.parseInt(matcher.group(3)), month.getValue(), Integer.parseInt(matcher.group(2)));
            if (!dates.isEmpty()) tokens.add(dates);
        }
        return tokens;
    }

    private static boolean add(Set<LocalDate> dates, int year, int month, int day) {
        try {
            dates.add(LocalDate.of(year, month, day));
            return true;
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    /**
     * One comparable form of a word: lower case, every apostrophe style as one, the possessive ending removed
     * ("Teja's", "Teja’s", "Jones'" all become the name), and accents folded ("José" matches "Jose"). Applied to BOTH sides
     * of every name comparison, so a name that is in the evidence or the user's question is never rejected for its
     * ending or its accents, and a name that is not still is.
     */
    static String normalizeWord(String word) {
        if (word == null) return "";
        String form = word.toLowerCase(Locale.ROOT).replace('\u2019', '\'').replace('\u02bc', '\'').replace('\u2018', '\'')
                .replace('`', '\'');
        form = java.text.Normalizer.normalize(form, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        if (form.endsWith("'s") && form.length() > 3) form = form.substring(0, form.length() - 2);
        else if (form.endsWith("s'") && form.length() > 3) form = form.substring(0, form.length() - 1);
        form = form.replace("'", "");
        return form.strip();
    }

    private static String stripMarkers(String text) {
        return PLACEHOLDER.matcher(HANDLE_TEXT.matcher(text).replaceAll(" ")).replaceAll(" ");
    }

    private static String withoutHandles(String text) {
        return stripMarkers(text);
    }

    private static String normalize(String number) {
        try {
            return new BigDecimal(number.replace(',', '.')).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException notDecimal) {
            return number;
        }
    }

    private static List<Problem> dedupe(List<Problem> problems) {
        return new ArrayList<>(new LinkedHashSet<>(problems));
    }

    /** Kinds only, for logs (never the text). */
    static String kinds(List<Problem> problems) {
        java.util.Map<Kind, Integer> counts = new java.util.EnumMap<>(Kind.class);
        for (Problem problem : problems) counts.merge(problem.kind(), 1, Integer::sum);
        return counts.entrySet().stream().map(entry -> entry.getKey() + ":" + entry.getValue())
                .collect(java.util.stream.Collectors.joining(","));
    }
}
