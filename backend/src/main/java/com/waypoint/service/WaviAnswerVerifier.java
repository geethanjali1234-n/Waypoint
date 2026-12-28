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
        /**
         * A value or status stated in a clause that names its own person or status, which no record of that person and
         * status carries (two people's figures swapped, a rejected record called approved).
         */
        MISATTRIBUTED,
        /** The question names a person the answer neither addresses nor looked up. */
        UNADDRESSED,
        /**
         * A record-level detail no record states: a figure for one day that is not that day's own entry (an even split of
         * a period total), or a figure for one person derived from figures that are not theirs (a group total divided).
         */
        UNSTATED_DETAIL,
        /**
         * A claim about what the user may or must do on a record (review, approve, complete, provide) that the record's
         * own actions, decided by its module's service rule, contradict.
         */
        ACTION }

    /** Findings about whose a value is, or which day, status or step: the records state the value itself. */
    private static final Set<Kind> ABOUT_WHOSE = java.util.EnumSet.of(Kind.ASSOCIATION, Kind.INCOMPLETE, Kind.MISATTRIBUTED,
            Kind.UNSTATED_DETAIL, Kind.ACTION);

    /**
     * One unsupported claim: its kind and the exact text, safe to show the model and to record for diagnostics.
     *
     * @param settled whether the records decide it (an invented figure, a figure they give only to someone else), so the
     *                answer is refused. What a sentence means - whose a value is, which status or step it speaks of - no
     *                rule can settle: that is a doubt the evidence review decides, never a refusal.
     */
    record Problem(Kind kind, String token, String reason, boolean settled) {
        Problem(Kind kind, String token) {
            this(kind, token, null);
        }

        Problem(Kind kind, String token, String reason) {
            this(kind, token, reason, !ABOUT_WHOSE.contains(kind));
        }

        /** The same finding whatever words it was found in: {@code reason} only helps the correction. */
        @Override
        public boolean equals(Object other) {
            return other instanceof Problem problem && kind == problem.kind && java.util.Objects.equals(token, problem.token);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(kind, token);
        }

        /**
         * The code only: {@code reason} (the review's own words, or the statement the finding is in, for the correction)
         * is never logged.
         */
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

    /**
     * One line of a cited result, with what qualifies the figures on it: whose, which status, which dates.
     * {@code people} are everyone the line names; {@code owners} are the person (or people) the record is ABOUT - its
     * figures, dates and terms are theirs. The others are named in a role on it (who requested it, who prepares it, its
     * reviewer, the manager, who it waits on). A line that does not tell them apart has its people as owners.
     */
    record Line(String text, Set<String> numbers, Set<String> people, Set<String> statuses, boolean row,
                List<LocalDate[]> periods, Set<LocalDate> dates, String module, String category, Set<String> actions,
                Map<LocalDate, Set<String>> dayFigures, Set<String> owners) {
        Line {
            actions = actions == null ? Set.of() : Set.copyOf(actions);
            dayFigures = dayFigures == null ? Map.of() : Map.copyOf(dayFigures);
            owners = owners == null || owners.isEmpty() ? people : Set.copyOf(owners);
        }

        Line(String text, Set<String> numbers, Set<String> people, Set<String> statuses, boolean row,
             List<LocalDate[]> periods, Set<LocalDate> dates, String module, String category, Set<String> actions,
             Map<LocalDate, Set<String>> dayFigures) {
            this(text, numbers, people, statuses, row, periods, dates, module, category, actions, dayFigures, null);
        }

        /** A line read from text: no module, so nothing is known about its actions or its days' own entries. */
        Line(String text, Set<String> numbers, Set<String> people, Set<String> statuses, boolean row,
             List<LocalDate[]> periods, Set<LocalDate> dates) {
            this(text, numbers, people, statuses, row, periods, dates, null, null, Set.of(), Map.of());
        }

        /** The same line as one about this person; what it gives as the user's ("waiting on: you 2") stays theirs too. */
        Line about(Set<String> person, boolean mentionsYou) {
            Set<String> named = new LinkedHashSet<>(person);
            if (mentionsYou) named.add("you");
            return new Line(text, numbers, named, statuses, row, periods, dates, module, category, actions, dayFigures);
        }

        /** Its actions were decided by its module's service rule (empty then means: nothing for the user to do). */
        boolean actionsKnown() {
            return module != null;
        }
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
        /** Clock times the cited results state, on the 24-hour clock without a leading zero ("17:00", "9:30"). */
        final Set<String> times = new HashSet<>();
        /** Today, when the server stated it ({@link #addToday}). */
        LocalDate today;
        /**
         * The day, month and year of every date the evidence states. They support a figure only where the answer writes
         * it as part of a date ("Nov 2", "the 15th", "in 2026"), never as a count or amount: 11 timesheets is not
         * supported by November.
         */
        final Set<String> dateParts = new HashSet<>();
        /** Form names with a number in them ("I-983", kept as "I983"), as the evidence states them: a name, not a figure. */
        final Set<String> identifiers = new HashSet<>();
        final List<Line> lines = new ArrayList<>();
        /** For a line naming no one: the people whose records its result covers (see addResult). */
        final Map<Line, Set<String>> population = new java.util.IdentityHashMap<>();

        /** Every status the cited records carry. */
        Set<String> recordStatuses() {
            Set<String> all = new HashSet<>();
            for (Line line : lines) all.addAll(line.statuses());
            return all;
        }
        /**
         * A timesheet record's own hours that Hours Overview does not count in full (the record states a different
         * "counted hours": a draft, a rejection, days a later submission decides). Such a figure may be quoted as the
         * record's hours, but adding it into a total counts days twice or counts rejected hours.
         */
        final Set<String> uncountedHours = new HashSet<>();
        /** Every other figure the evidence states (summary lines, counted hours, other rows' figures). */
        final Set<String> addableFigures = new HashSet<>();
        /** The hours a summary line states as not counted ("Not counted: 40 h"), also in {@link #uncountedHours}. */
        final Set<String> statedUncounted = new HashSet<>();

        /** Figures that appear ONLY as uncounted record hours: never an addend of a stated total. */
        Set<String> notAddable() {
            Set<String> only = new HashSet<>(uncountedHours);
            only.removeAll(addableFigures);
            return only;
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
            // A form the user names ("my W-4", "the H-1B") is a name the answer may repeat, not a figure.
            for (Matcher name = ANY_CASE_IDENTIFIER.matcher(stripMarkers(text)); name.find(); ) {
                identifiers.add(identifierKey(name.group()));
            }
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
            addResult(shown, complete, rows, true);
        }

        void addResult(String shown, boolean complete, List<WaviToolResult.Row> rows, boolean rowsAreRecords) {
            addResult(shown, complete, rows, rowsAreRecords, Set.of());
        }

        /**
         * @param rowsAreRecords false for a summary whose lines are the server's own counts (work totals): how many
         *                       such lines it has is then not a count of anything
         * @param readFor        the person the lookup was made for, if any: a line of it that names no one is about them
         */
        void addResult(String shown, boolean complete, List<WaviToolResult.Row> rows, boolean rowsAreRecords, Set<String> readFor) {
            boolean typed = rows != null && !rows.isEmpty();
            addContext(shown);
            if (shown == null) return;
            int firstLine = lines.size();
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
                for (String part : personSegments(text)) {
                    Line read = line(part);
                    if (readFor.size() == 1 && read.people().isEmpty()) read = read.about(readFor, MENTIONS_YOU.matcher(part).find());
                    lines.add(read);
                    // A summary that restates hours Hours Overview does not count (the rejected hours of the records
                    // listed, "Not counted: 40 h") gives them as what they are, never as hours a total may add: they
                    // stay uncounted like the records' own figures, whatever else the line counts.
                    if (UNCOUNTED_SUMMARY.matcher(part).find()) {
                        Set<String> hours = new HashSet<>();
                        for (Matcher figure = HOURS_FIGURE.matcher(withoutDates(stripMarkers(part))); figure.find(); ) {
                            hours.add(normalize(figure.group(1)));
                        }
                        uncountedHours.addAll(hours);
                        statedUncounted.addAll(hours);
                        for (String number : read.numbers()) if (!hours.contains(number)) addableFigures.add(number);
                    } else {
                        addableFigures.addAll(read.numbers());
                    }
                }
            }
            if (typed) {
                for (WaviToolResult.Row row : rows) {
                    java.math.BigDecimal counted = row.figures().get(WaviRecordTools.COUNTED_HOURS);
                    for (var figure : row.figures().entrySet()) {
                        boolean ownHours = "hours".equals(figure.getKey())
                                || WaviRecordTools.INSIDE_PERIOD_HOURS.equals(figure.getKey());
                        String value = normalize(figure.getValue().toPlainString());
                        if (counted != null && ownHours && counted.compareTo(figure.getValue()) != 0) uncountedHours.add(value);
                        else addableFigures.add(value);
                    }
                }
                // Each listed record with everything its rendering states about it (who it waits on, who asked, the
                // reviewer, its step): checked as one record, paired with its typed row when the order is certain.
                boolean paired = blocks.size() == rows.size();
                for (int i = 0; i < rows.size(); i++) {
                    lines.add(paired ? recordLine(rows.get(i), blocks.get(i)) : typedLine(rows.get(i)));
                }
                // Unpaired: the listed lines include the server's own per-person, grouped or ranked figures
                // ("- [P2]: 120 h ..."), which have no typed row. They are evidence of whose figure is whose; dropping
                // them left those figures attributable to anyone (or only to an unrelated line).
                if (!paired) blocks.forEach(block -> lines.add(line(block)));
            }
            // Whose records this result covers: the subject of each listed record (the first person on a listed line,
            // or a typed row's subject). A line naming no one (a count, a total, a team or organization figure) is a
            // figure over all of them, never one person's, unless the result covers only that person.
            Set<String> covered = new LinkedHashSet<>();
            if (typed) {
                for (WaviToolResult.Row row : rows) covered.addAll(typedLine(row).people());
            }
            for (String text : shown.split("\n")) {
                if (LIST_ROW.matcher(text).find()) covered.addAll(listSubject(text));
            }
            for (int index = firstLine; index < lines.size(); index++) {
                if (lines.get(index).people().isEmpty()) population.put(lines.get(index), Set.copyOf(covered));
            }
            if (!complete) {
                incomplete = true;
                return;
            }
            int listed = (int) shown.lines().filter(line -> LIST_ROW.matcher(line).find()).count();
            if (rowsAreRecords) structuralCounts.add(listed);
            maxRows = Math.max(maxRows, listed);
            structuralCounts.add(WaviPersonHandles.handlesIn(shown).size());
        }

        /**
         * Server-computed periods (the calendar, the range a read searched): their DATES only. Their day, month and
         * year numbers never become supported figures, so "8 items" is not backed by the 8th of a month.
         */
        void addPeriods(String text) {
            if (text == null) return;
            for (LocalDate date : datesIn(text)) {
                dates.add(date);
                dateParts.add(normalize(String.valueOf(date.getDayOfMonth())));
                dateParts.add(normalize(String.valueOf(date.getMonthValue())));
                dateParts.add(normalize(String.valueOf(date.getYear())));
            }
        }

        /**
         * Today's date (server context): also the date a number of days is counted from or to when the answer says so
         * ("7 days from today", "3 days ago").
         */
        void addToday(LocalDate date) {
            if (date == null) return;
            today = date;
            addContext(date.toString());
        }

        /** Server-stated context (today's date) and cited results: figures, dates, handles and words. */
        void addContext(String text) {
            if (text == null) return;
            handles.addAll(WaviPersonHandles.handlesIn(text));
            for (Matcher name = IDENTIFIER.matcher(text); name.find(); ) identifiers.add(identifierKey(name.group()));
            // A clock time a result states ("submitted at 17:00"), which an answer may write on the 12-hour clock.
            for (Matcher time = CLOCK.matcher(withoutDates(stripMarkers(text))); time.find(); ) {
                times.add(Integer.parseInt(time.group(1)) + ":" + time.group(2));
            }
            // A written date's digits are date parts, not figures: "Nov 8, 2026" does not state the number 8.
            for (Matcher token = NUMBER.matcher(IDENTIFIER.matcher(withoutDates(stripMarkers(text))).replaceAll(" ")); token.find(); ) {
                addNumberToken(token.group());
            }
            for (LocalDate date : datesIn(text)) {
                dates.add(date);
                dateParts.add(normalize(String.valueOf(date.getDayOfMonth())));
                dateParts.add(normalize(String.valueOf(date.getMonthValue())));
                dateParts.add(normalize(String.valueOf(date.getYear())));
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
            addableFigures.add(normalize(Long.toString(value)));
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
        if (start.startsWith("- you") || start.startsWith("you:") || text.contains("(you)") || YOUR_OWN.matcher(text).find()) {
            people.add("you");
        }
        if (text.contains(WaviPersonHandles.OUTSIDER)) people.add(OUTSIDER_KEY);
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
        Set<String> owners = new LinkedHashSet<>(listSubject(text));
        if (owners.isEmpty()) {
            Matcher about = ABOUT_FIELD.matcher(text);
            if (about.find()) owners.add(about.group(1) != null ? "P" + about.group(1) : "you");
        }
        if (owners.size() == 1 && owners.iterator().next().startsWith("P")
                && text.contains("[" + owners.iterator().next() + "] (you)")) {
            owners.add("you");
        }
        return new Line(text, numbers, people, statuses, start.startsWith("- "), periods, datesIn(text), null, null,
                Set.of(), Map.of(), people.size() > owners.size() && people.containsAll(owners) ? owners : null);
    }

    /** A result line that gives a figure as the user's own ("7 are your own"), not a group the user belongs to. */
    private static final Pattern YOUR_OWN = Pattern.compile("\\d[^.;|]*\\byour own\\b(?! and your\\b)");

    /** A listed record's own "about" field ("- I-983 | about [P2] | assigned to [P3]"): the person it is about. */
    private static final Pattern ABOUT_FIELD = Pattern.compile(
            "^\\s*(?:[-*\u2022]|\\d{1,3}[.)])\\s+(?:[^|\\n]*\\|\\s*)?about\\s+(?:\\[P(\\d{1,4})\\]|you\\b)");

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
            if (subject.contains(WaviPersonHandles.OUTSIDER)) people.add(OUTSIDER_KEY);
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
        Map<LocalDate, Set<String>> days = new java.util.LinkedHashMap<>();
        row.dayFigures().forEach((day, values) -> {
            Set<String> forms = new LinkedHashSet<>();
            for (BigDecimal value : values) forms.add(normalize(value.toPlainString()));
            days.put(day, forms);
        });
        return new Line(String.join(" | ", fields), numbers, people, statuses, true, periods, dates,
                row.module() == null ? null : row.module().name(), row.category(), row.actions(), days);
    }

    /**
     * A typed row together with its rendered record: the row's figures, status, period and dates stay authoritative;
     * the record's other people (waiting on, asked by, reviewer, "you") and its other dates are added, so a sentence
     * about the record is checked against the whole record. The row's subject stays its owner: the others are named
     * in a role on it, and the record's values are not theirs (see {@link #attribution}).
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
        return new Line(base.text(), base.numbers(), people, statuses, true, periods, dates, base.module(),
                base.category(), base.actions(), base.dayFigures(), base.people());
    }

    /**
     * "you" named in one of the record's own fields (requested by you, reviewed by you, for you). That the record waits
     * on the user is not one of them: it is the record's action ({@link WaviToolResult.Row#actions}), and it does not
     * make another person's figures and dates the user's.
     */
    private static final Pattern YOU_ON_RECORD = Pattern.compile("(?i)\\b(?:by|for) you\\b");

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
    /**
     * A form's or plan's name with a number in it: letters and a number, sometimes letters after it ("I-983", "I983",
     * "W-4", "H-1B", "I-129F"), a number and its letters ("1099-NEC") or a section ("401(k)"). A plural "s" is not
     * part of the name ("W-2s"). Kept in capitals without the hyphen ("W4"), so "w-4" and "W4" are the same name.
     */
    private static final Pattern IDENTIFIER = Pattern.compile(
            "\\b(?:[A-Z]{1,3}-?\\d{1,4}[A-Z]{0,2}|\\d{4}-[A-Z]{1,4})(?=s?\\b)|\\b\\d{3}\\([a-z]\\)");
    /** The same names in any case, as people type them ("my w-4") and as an answer may repeat them. */
    private static final Pattern ANY_CASE_IDENTIFIER = Pattern.compile(IDENTIFIER.pattern(), Pattern.CASE_INSENSITIVE);

    static String identifierKey(String name) {
        return name.replace("-", "").toUpperCase(Locale.ROOT);
    }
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
        // The results of the calculations the answer writes out correctly: its own figures, wherever it repeats them.
        Set<String> workedOut = new HashSet<>();
        for (String sentence : sentences(answer)) {
            String figures = figuresOf(sentence, evidence);
            for (Calculation written : calculations(figures)) if (written.right()) workedOut.add(written.result());
            for (Matcher token = NUMBER.matcher(figures); token.find(); ) {
                String value = token.group();
                // The user's own figure, said to be theirs ("the 40 you mentioned"), is an operand of a comparison with
                // the records ("8 h short of the 40 you mentioned"); it never becomes a record figure itself.
                boolean users = !recordNumber(value, evidence) && echoed(value, evidence)
                        && USER_ATTRIBUTION.matcher(sentence).find();
                if (!recordNumber(value, evidence) && !users || calendarPart(figures, token.start(), token.end(), evidence)) continue;
                try {
                    quoted.add(new java.math.BigDecimal(value.replace(',', '.')));
                } catch (NumberFormatException notPlain) {
                    // a time or a range: supported, but not an operand
                }
            }
        }
        // A total may add only figures that count in full: a timesheet record's own hours that Hours Overview counts
        // only in part (it says so on the record) are quoted as that record's hours, never added up with the others.
        Set<String> notAddable = evidence.notAddable();
        List<java.math.BigDecimal> addends = quoted.stream()
                .filter(figure -> !notAddable.contains(normalize(figure.toPlainString()))).toList();
        // Pass 2, unit by unit and CLAUSE by clause: every figure, date and status is bound to the person (handle) and
        // status of its own clause, so two people's values swapped inside one sentence ("[P1]: 8 h; [P2]: 40 h") are
        // caught. A clause without a handle continues the previous clause's subject ("[P1] logged 40 h, all approved").
        // A list is read under its heading ("Waiting for your approval:", "[P2]'s timesheets:"): the people, record kind
        // and step the heading states apply to every row listed under it that does not state its own.
        String heading = null;
        List<String> units = recordUnits(answer);
        for (int at = 0; at < units.size(); at++) {
            String unit = units.get(at);
            boolean listRow = LIST_ROW.matcher(unit).find();
            if (!listRow) heading = isHeading(unit) && !isQuestion(unit) ? unit : null;
            String under = listRow ? heading : null;
            Set<String> unitPeople = WaviPersonHandles.handlesIn(unit);
            if (under != null && unitPeople.isEmpty()) unitPeople = WaviPersonHandles.handlesIn(under);
            RecordKind headingKind = under == null ? RecordKind.NONE : recordKind(under);
            // A row that states its own step ("for you to prepare") has that one, not its heading's.
            Set<String> headingClaim = under == null || NEGATION.matcher(under).find() || statesStep(unit) ? null
                    : claimedActions(under);
            Set<String> listedItems = evidence.incomplete ? Set.of() : itemsListed(units, at);
            Set<String> unitStatuses = recordStatusesIn(unit, evidence);
            boolean question = isQuestion(unit);
            // Everyone the unit names (and a list row's heading): a record whose own person is named there is the one
            // meant, so a clause naming someone in a role on it ("approved by [P3] on Nov 9") is not taking its values.
            Set<String> recordContext = namedIn(unit);
            if (under != null) recordContext.addAll(namedIn(under));
            Set<String> carriedPeople = null;
            Set<String> carriedStatuses = Set.of();
            List<String> groupOnly = new ArrayList<>();
            boolean ownFigure = false;
            for (String clause : clauses(unit)) {
                int found = problems.size();
                Set<String> own = subjects(clause);
                Set<String> ownStatuses = recordStatusesIn(clause, evidence);
                Set<String> people;
                Set<String> statuses;
                if (!own.isEmpty()) {
                    people = own;
                    statuses = ownStatuses;
                    carriedPeople = own;
                    carriedStatuses = ownStatuses;
                } else if (carriedPeople != null) {
                    people = carriedPeople;
                    statuses = ownStatuses.isEmpty() ? carriedStatuses : ownStatuses;
                } else {
                    people = unitPeople;
                    statuses = ownStatuses.isEmpty() ? unitStatuses : ownStatuses;
                }
                // A mismatch in a clause that itself names the person or the status is a definite misattribution; one
                // that rests on context the clause only inherits is left to the evidence review (ASSOCIATION).
                Kind mismatch = !own.isEmpty() || !ownStatuses.isEmpty() ? Kind.MISATTRIBUTED : Kind.ASSOCIATION;
                boolean negated = NEGATION.matcher(clause).find();
                List<Set<LocalDate>> clauseDates = dateTokens(clause);
                boolean otherStatus = own.size() == 1 && !ownStatuses.isEmpty() && !negated && !isQuestion(unit)
                        && !POSSIBLE.matcher(clause).find()
                        && otherStatusInPeriod(own.iterator().next(), ownStatuses, clauseDates, evidence);
                // The module and category the clause names ("timesheet", "employment verification"): a value stated
                // for them must come from a record of that module and category.
                RecordKind kind = recordKind(clause);
                if (kind.isEmpty()) kind = headingKind;
                // A single day the clause states inside a record's period: its figures must be that day's own entries.
                Set<LocalDate> days = negated || question ? Set.of() : dayReferences(clause, clauseDates, people, evidence);
                List<Problem> echoes = new ArrayList<>();
                for (Set<LocalDate> readings : clauseDates) {
                    String shown = readings.iterator().next().toString();
                    if (readings.stream().anyMatch(evidence.dates::contains)) {
                        Attribution attached = attribution(readings.stream().map(LocalDate::toString).toList(), true,
                                people, statuses, List.of(), evidence, false, false, kind, recordContext);
                        if (attached != Attribution.OWN) {
                            problems.add(new Problem(attached == Attribution.ROLE ? Kind.ASSOCIATION : mismatch, shown, null,
                                    otherStatus));
                        }
                    } else if (readings.stream().anyMatch(evidence.echoDates::contains)) {
                        // The user's date is supported where a record of the clause's person covers it ("covering Dec 3").
                        if (!coveredByRecord(readings, people, evidence)) echoes.add(new Problem(Kind.DATE, shown));
                    } else {
                        problems.add(new Problem(Kind.DATE, shown));
                    }
                }
                String figures = figuresOf(clause, evidence);
                List<Calculation> calculations = calculations(figures);
                // The people the whole sentence names: a figure over exactly that group is theirs ("3 timesheets from 2
                // people: [P1] and [P2]").
                Set<String> sentencePeople = new LinkedHashSet<>(people);
                sentencePeople.addAll(unitPeople);
                for (Matcher token = NUMBER.matcher(figures); token.find(); ) {
                    String value = token.group();
                    boolean percent = PERCENT_AFTER.matcher(figures).region(token.end(), figures.length()).lookingAt();
                    // Part of a date the evidence states, written as a date ("Nov 2 to Nov 8, 2026"): supported, and like
                    // any date part it belongs to no line's figures, also when the records state the same number for
                    // something else. Used as a count or amount it is checked as one.
                    if (!percent && calendarPart(figures, token.start(), token.end(), evidence)) continue;
                    // A time a result states, written on the 12-hour clock ("5 PM" for 17:00): the same time.
                    if (!percent && clockTime(figures, token.start(), token.end(), evidence)) continue;
                    // A supported number of hours written as hours and minutes ("37 hours 30 minutes" for 37.5 h).
                    if (!percent && inSupportedDuration(figures, token.start(), token.end(), quoted, addends, workedOut, evidence)) continue;
                    // The days or weeks between two dates the sentence writes, or between one of them and today when the
                    // sentence counts from or to today ("7 days until the cutoff on Dec 10"): a date calculation.
                    if (!percent && dateSpan(value, figures, token.end(), unit, evidence)) continue;
                    // A figure of a calculation the answer writes out is an operand, not the figure of whoever the
                    // sentence names ("160 - 124 = 36 hours in favour of [P2]"). Only a wrong result, or a count of the
                    // answer's own ("4 x 2 + 5 x 1"), is left to the evidence review.
                    Calculation calculation = calculations.stream().filter(written -> written.start() <= token.start()
                            && token.end() <= written.end()).findFirst().orElse(null);
                    if (calculation != null) {
                        boolean stated = recordNumber(value, evidence) || workedOut.contains(normalize(value))
                                || echoed(value, evidence) && USER_ATTRIBUTION.matcher(unit).find();
                        if (calculation.right() && stated) continue;
                        if (stated || normalize(value).length() <= 3 && DECIMAL.matcher(value).matches()
                                && new BigDecimal(value).compareTo(BigDecimal.valueOf(evidence.maxRows)) <= 0) {
                            problems.add(new Problem(Kind.ASSOCIATION, value));
                            continue;
                        }
                    }
                    // A figure said of one day inside a record's period must be that day's own entry, never a share of
                    // the period's total. A clock time ("submitted on Nov 4 at 17:00") is no amount.
                    boolean dayFigure = !days.isEmpty() && !percent && value.indexOf(':') < 0 && !calendarPart(figures, token.start(), token.end(), evidence);
                    if (recordNumber(value, evidence)) {
                        List<String> forms = List.of(normalize(value), normalize(value.replace(',', '.')));
                        // The status written beside the figure itself ("80 h approved", "approved hours: 40") names its
                        // metric: the fact must be that status's figure, not a total over several statuses.
                        // The whole of "9 of your 12 were approved": the status is said of the part (9), not of the 12.
                        boolean whole = PART_OF.matcher(figures.substring(Math.max(0, token.start() - 48), token.start())).find();
                        Set<String> figureStatus = negated || question || whole ? Set.of()
                                : figureStatuses(figures, token.start(), token.end(), evidence);
                        // A status that stands in another part of the clause, beside a figure the records give it to, is
                        // not said of this one ("160 h (approved 112 h, awaiting review 48 h)" for 160 and 48).
                        Set<String> said = whole || !ownStatuses.isEmpty() && statusesIn(fieldAround(figures, token.start())).isEmpty()
                                && statusOfAnotherFigure(figures, token.start(), token.end(), people, ownStatuses, clauseDates,
                                        kind, evidence) ? Set.of() : statuses;
                        Attribution attached = attribution(forms, false, people, said, clauseDates, evidence,
                                false, false, kind, recordContext);
                        if (attached == Attribution.NONE && !dayFigure && onlyOfAnotherKind(forms, kind, evidence)
                                && calculatedWithin(unit, value, percent, evidence)) {
                            // "3 timesheets and 2 profile changes, 1 more timesheet than changes": the sentence's own
                            // calculation, which happens to equal a figure the records give for something else.
                            continue;
                        }
                        if (attached == Attribution.NONE && mismatch == Kind.MISATTRIBUTED && !ownStatuses.isEmpty()
                                && statusOfAnotherFigure(figures, token.start(), token.end(), people, ownStatuses, clauseDates,
                                        kind, evidence)
                                && attribution(forms, false, people, Set.of(), clauseDates, evidence, false, false, kind,
                                        recordContext) != Attribution.NONE) {
                            // The clause's status stands beside another of its figures ("73 h, without the 35 h on a
                            // rejected timesheet"), and this figure is the person's own: whether the status is meant
                            // for it too is a question of meaning for the evidence review, not a definite mismatch.
                            problems.add(new Problem(Kind.ASSOCIATION, value));
                        } else if (attached != Attribution.OWN) {
                            boolean meant = attached == Attribution.ROLE || listedItems.contains(value);
                            problems.add(new Problem(meant ? Kind.ASSOCIATION : mismatch, value, null, !meant && own.size() == 1
                                    && !negated && !question && onlyOthersFigure(own.iterator().next(), value, quoted, evidence)));
                        } else if (!negated && !question && yoursIsAnotherFigure(clause, forms, evidence)) {
                            // "12 are assigned to you" where the records give 12 for everyone and another figure as the
                            // user's: which one is meant is a question of meaning for the evidence review.
                            problems.add(new Problem(Kind.ASSOCIATION, value));
                        } else if (figureStatus.size() == 1
                                && !associated(forms, false, people, figureStatus, clauseDates, evidence, false, true, kind)) {
                            problems.add(new Problem(Kind.MISATTRIBUTED, value));
                        } else if (figureStatus.size() == 1 && !people.isEmpty()
                                && statedOtherwise(forms, people, figureStatus, clauseDates, kind, evidence)) {
                            // Only a line without any status states it ("highest [P3] 160 h"), while the person's own
                            // line gives it as a total or under another status: not that status's figure.
                            problems.add(new Problem(Kind.ASSOCIATION, value));
                        } else if (!negated && !question && (statusOfOnlyFigure(figures, value, people, ownStatuses, figureStatus,
                                clauseDates, kind, evidence) || rejectedUnsaid(forms, under, unit, evidence)
                                || countsOtherItems(unit, value) || oneReasonOfSeveral(forms, evidence))) {
                            problems.add(new Problem(Kind.ASSOCIATION, value));
                        } else if (dayFigure && !statedForDay(forms, days, people, evidence)) {
                            problems.add(new Problem(Kind.UNSTATED_DETAIL, value));
                        } else if (!people.isEmpty()) {
                            if (associated(forms, false, sentencePeople, said, clauseDates, evidence, true, false, kind)) ownFigure = true;
                            else if (!own.isEmpty()) groupOnly.add(value);
                        }
                    } else if (calculatedForPeople(value, unitPeople, evidence)) {
                        if (dayFigure) problems.add(new Problem(Kind.UNSTATED_DETAIL, value));
                        else if (evidence.incomplete) problems.add(new Problem(Kind.INCOMPLETE, value));
                    } else if (!percent && workedOut.contains(normalize(value))) {
                        // The result of a calculation the answer writes out, repeated.
                        if (dayFigure) problems.add(new Problem(Kind.UNSTATED_DETAIL, value));
                    } else if (calculatedFromQuoted(value, quoted, addends, percent)) {
                        // A calculation is never one day's entry, and stated as ONE person's figure it must be calculated
                        // with that person's own figures: a group total divided among people is no one's record, while
                        // their figure compared with another ("8 h above the average", "40% of the total") is theirs.
                        if (dayFigure) {
                            problems.add(new Problem(Kind.UNSTATED_DETAIL, value));
                        } else if (own.size() == 1 && unitPeople.size() <= 1 && !negated && !question
                                && !calculatedWithOwn(value, quotedFor(own.iterator().next(), quoted, evidence), quoted, percent)) {
                            problems.add(new Problem(Kind.UNSTATED_DETAIL, value));
                        }
                        // Rows of an incomplete list are not all the records: no total, average or share over them.
                        else if (evidence.incomplete) problems.add(new Problem(Kind.INCOMPLETE, value));
                    } else if (evidence.echoNumbers.contains(normalize(value))
                            || evidence.echoNumbers.contains(normalize(value.replace(',', '.')))) {
                        echoes.add(new Problem(Kind.NUMBER, value));
                    } else {
                        // A count of the items the answer itself lists is its own, and in a long answer too many figures
                        // could add up to a total to work out which: both are checked by the evidence review.
                        boolean undecided = !percent && addends.size() > MAX_QUOTED_ADDENDS;
                        // A total that adds up only with hours a summary states as not counted is right as what the
                        // records hold or what does not count ("180 h, but 107 h of them do not count"), and wrong as
                        // hours logged ("you logged 64 h": 40 h rejected and 24 h counted): a question of meaning.
                        boolean gross = !percent && !undecided && !evidence.statedUncounted.isEmpty()
                                && calculatedFromQuoted(value, quoted, withStatedUncounted(addends, quoted, evidence), false);
                        problems.add(new Problem(listedItems.contains(value) || undecided || gross ? Kind.ASSOCIATION : Kind.NUMBER, value));
                    }
                }
                // A kind of record said of a named person ("[P2]'s offer letter is for a Data Analyst"): theirs when a
                // cited record of that kind is about them. One who is only named in a role on such records (who prepares
                // or requested them), with the person a record is about not named, is a question of meaning for the
                // evidence review, like a value attached to them.
                if (!negated && !question && !own.isEmpty() && !kind.categories().isEmpty()
                        && roleOnly(own, kind, recordContext, evidence)) {
                    String whose = String.join("/", own.stream().map(person -> person.startsWith("P") ? "[" + person + "]" : person).toList());
                    problems.add(new Problem(Kind.ASSOCIATION, whose + " " + String.join("/", kind.categories())));
                }
                // The user's own figure or date is their claim, never evidence: it may be repeated only to deny or
                // question it, or attributed to them ("the 999 hours you mentioned"); a record value elsewhere in the
                // sentence does not make it a fact.
                if (!echoes.isEmpty() && !question && !negated && !USER_ATTRIBUTION.matcher(clause).find()) problems.addAll(echoes);
                // What the clause says the user may or must do on a record: checked against the actions the record's
                // module decided for this user.
                if (!question) {
                    Problem action = actionClaim(clause, people, statuses, clauseDates, negated, kind, evidence, headingClaim);
                    if (action != null) problems.add(action);
                }
                // A status said of a named person must be a status of that person's records ("[P2] approved" when every
                // record of [P2] is rejected is a misattribution, with or without a figure).
                if (!negated && !question && !own.isEmpty() && !ownStatuses.isEmpty()) {
                    List<String> disagree = new ArrayList<>();
                    for (String person : own) {
                        Set<String> theirs = statusesOf(person, evidence);
                        if (!theirs.isEmpty() && !statusAgrees(ownStatuses, theirs)) disagree.add(person);
                    }
                    // A clause listing several people may give a status to one of them only ("[P1], [P2] and [P3]
                    // (inactive)"): when it is the status of some of them, whom it is said of is a question of meaning.
                    // A status none of them has is a misattribution.
                    Kind whose = disagree.size() < own.size() ? Kind.ASSOCIATION : Kind.MISATTRIBUTED;
                    for (String person : disagree) {
                        problems.add(new Problem(whose, "[" + person + "] " + String.join("/", ownStatuses), null, otherStatus));
                    }
                }
                // The statement each finding is in, so a correction changes that one and keeps the rest.
                for (int index = found; index < problems.size(); index++) {
                    Problem problem = problems.get(index);
                    problems.set(index, new Problem(problem.kind(), problem.token(), quoted(clause), problem.settled()));
                }
            }
            // A sentence that names people but states no figure of theirs, only a figure over a larger group ("[P3]
            // logged 80 h" when 80 h is the team's): whose figure it is, is a question of meaning for the evidence review,
            // not a definite misattribution. Beside a figure of theirs ("40 of the 118.5 hours") the group figure is context.
            if (!ownFigure) groupOnly.forEach(value -> problems.add(new Problem(Kind.ASSOCIATION, value)));
        }
        if (!evidence.capitalNounLanguage && capitalSignalUsable(withoutHandles(answer))) {
            problems.addAll(unknownNames(withoutHandles(answer), evidence));
        }
        problems.addAll(reasonsLeftOut(answer, evidence));
        return dedupe(problems);
    }

    /**
     * The reasons a result gives for hours that do not count and the answer leaves out beside another one ("64 h fall
     * outside the month" when 44 h were also rejected). Whether the question needs them all is a question of meaning, so
     * they are left to the evidence review.
     */
    private static List<Problem> reasonsLeftOut(String answer, Evidence evidence) {
        List<Problem> found = new ArrayList<>();
        Set<String> given = numbersIn(answer);
        for (Line line : evidence.lines) {
            List<String> reasons = reasonsNotCounted(line);
            if (reasons.stream().noneMatch(reason -> statusesIn(reason).isEmpty() && states(given, reason))) continue;
            for (String reason : reasons) {
                if (!states(given, reason)) found.add(new Problem(Kind.ASSOCIATION, "left out: " + reason));
            }
        }
        return found;
    }

    /** Whether an answer names none of these records: no person, day or kind of any of them. */
    static boolean namesNone(String answer, List<WaviToolResult.Row> records) {
        Set<String> people = WaviPersonHandles.handlesIn(answer);
        Set<String> kinds = recordKind(answer).categories();
        Set<LocalDate> days = new HashSet<>();
        dateTokens(answer).forEach(days::addAll);
        return records.stream().map(WaviAnswerVerifier::typedLine).noneMatch(record ->
                record.owners().stream().anyMatch(people::contains) || record.dates().stream().anyMatch(days::contains)
                        || record.category() != null && kinds.contains(record.category()));
    }

    /** The reasons a result gives for hours that do not count, each with its hours and without its timesheets. */
    private static List<String> reasonsNotCounted(Line line) {
        int from = line.text().indexOf(WaviRecordTools.NOT_COUNTED);
        return from < 0 ? List.of() : java.util.Arrays.stream(line.text().substring(from + WaviRecordTools.NOT_COUNTED.length())
                .split(";")).map(reason -> reason.replaceAll("\\([^)]*\\)\\.?", "").strip()).toList();
    }

    private static boolean states(Set<String> figures, String reason) {
        return numbersIn(reason).stream().anyMatch(figures::contains);
    }

    /**
     * A summary line that states several people's figures side by side ("highest [P2] 48 h; lowest [P3] 36 h"), as one
     * segment per person: each figure is evidence for the person written beside it, never for the others on the line.
     * A line about one person (or none) stays whole.
     */
    static List<String> personSegments(String text) {
        if (WaviPersonHandles.handlesIn(text).size() < 2 || !text.contains(";")) return List.of(text);
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            else if (c == ';' && depth == 0) {
                parts.add(text.substring(from, i));
                from = i + 1;
            }
        }
        parts.add(text.substring(from));
        long withPeople = parts.stream().filter(part -> !WaviPersonHandles.handlesIn(part).isEmpty()).count();
        return withPeople < 2 ? List.of(text) : parts.stream().filter(part -> !part.isBlank()).map(String::strip).toList();
    }

    /** A row that names its own waiting party ("waiting on another reviewer"). */
    private static final Pattern WAITS_ON = Pattern.compile("(?i)\\b(?:a)?wait(?:s|ing)?\\s+(?:on|for)\\b");

    /** Whether a list row says what the next step on its record is, or whom it waits on. */
    private static boolean statesStep(String row) {
        return clauses(row).stream().anyMatch(clause -> claimedActions(clause) != null || WAITS_ON.matcher(clause).find());
    }

    /** The counts of what the answer itself lists here: the people a unit names, and the rows listed right under it. */
    private static Set<String> itemsListed(List<String> units, int at) {
        Set<String> counts = new HashSet<>();
        int people = WaviPersonHandles.handlesIn(units.get(at)).size();
        if (people > 1) counts.add(String.valueOf(people));
        if (LIST_ROW.matcher(units.get(at)).find()) return counts;
        int rows = 0;
        while (at + rows + 1 < units.size() && LIST_ROW.matcher(units.get(at + rows + 1)).find()) rows++;
        if (rows > 0) counts.add(String.valueOf(rows));
        return counts;
    }

    /** The user as the one a figure is for: "assigned to you", "waiting on you", "your own action", "you 3". */
    private static final Pattern YOURS = Pattern.compile("(?i)\\b(?:(?:assigned to|wait(?:s|ing) (?:on|for)) you|"
            + "your (?:own )?(?:actions?|steps?|reviews?|approvals?)|yours|you(?= \\d))\\b");

    /**
     * Whether a clause gives as the user's a figure the records state for a wider group, on a line that states another
     * figure as the user's part of it ("12 (3 assigned to you; 9 assigned to others)" for 12).
     */
    private static boolean yoursIsAnotherFigure(String clause, List<String> forms, Evidence evidence) {
        // In the figure's own part of the clause: "3 in your organization (2 assigned to you)" gives 2 as the user's.
        if (java.util.Arrays.stream(METRIC_FIELD.split(clause)).noneMatch(part -> YOURS.matcher(part).find()
                && numbersIn(part).stream().anyMatch(forms::contains))) return false;
        boolean another = false;
        for (Line line : evidence.lines) {
            if (line.module() != null || forms.stream().noneMatch(line.numbers()::contains)) continue;
            for (String field : METRIC_FIELD.split(line.text())) {
                if (!YOURS.matcher(field).find()) continue;
                Set<String> stated = numbersIn(field);
                if (forms.stream().anyMatch(stated::contains)) return false;
                another |= !stated.isEmpty();
            }
        }
        return another;
    }

    /**
     * A clause with one figure and one status ("58 h of yours were rejected"), where no record gives the figure that
     * status: the status stands too far from the figure to be surely its own, so the evidence review decides.
     */
    private static boolean statusOfOnlyFigure(String figures, String value, Set<String> people, Set<String> statuses,
                                              Set<String> figureStatus, List<Set<LocalDate>> clauseDates, RecordKind kind,
                                              Evidence evidence) {
        if (!figureStatus.isEmpty() || statuses.size() != 1 || numbersIn(figures).size() != 1) return false;
        return !associated(List.of(normalize(value), normalize(value.replace(',', '.'))), false, people, statuses, clauseDates,
                evidence, false, true, kind);
    }

    /**
     * A figure the records state only as a rejected record's, given without saying so, for someone who also has records
     * that count: rejected hours count for nothing, so "44 h" alone reads as one of the others.
     */
    private static boolean rejectedUnsaid(List<String> forms, String heading, String unit, Evidence evidence) {
        if (statusesIn(heading).contains("REJECTED") || statusesIn(unit).contains("REJECTED")) return false;
        Set<Set<String>> whose = new HashSet<>();
        for (Line line : evidence.lines) {
            if (forms.stream().noneMatch(line.numbers()::contains)) continue;
            Set<String> own = fieldStatuses(line, forms, METRIC_FIELD, false);
            if (own == null || !own.equals(Set.of("REJECTED"))) return false;
            whose.add(line.people());
        }
        return evidence.lines.stream().anyMatch(line -> whose.contains(line.people()) && !line.numbers().isEmpty()
                && line.statuses().stream().anyMatch(status -> !status.equals("REJECTED")));
    }

    /**
     * Whether the figure is one of several the records give side by side, told apart only by the reason written with each
     * ("58 h on days outside the period; 14 h on days another submission decides"): whether the answer gives it its own
     * reason is a question of meaning. A reason that is a status (rejected) is checked as one.
     */
    private static boolean oneReasonOfSeveral(List<String> forms, Evidence evidence) {
        return evidence.lines.stream().map(WaviAnswerVerifier::reasonsNotCounted)
                .map(reasons -> reasons.stream().filter(reason -> statusesIn(reason).isEmpty()).toList())
                .anyMatch(reasons -> reasons.size() > 1 && reasons.stream().anyMatch(reason -> states(Set.copyOf(forms), reason)));
    }

    /**
     * Whether the records settle that a figure is not this person's: they state it only for other people, each on a line of
     * their own, and state figures of this person too. Not when it could be the answer's own: calculated from its other
     * figures, or a count of the person's records.
     */
    private static boolean onlyOthersFigure(String person, String value, List<BigDecimal> quoted, Evidence evidence) {
        BigDecimal figure;
        try {
            figure = new BigDecimal(value.replace(',', '.'));
        } catch (NumberFormatException notPlain) {
            return false;
        }
        boolean others = false;
        boolean own = false;
        int records = 0;
        for (Line line : evidence.lines) {
            boolean theirs = line.people().contains(person);
            own |= theirs && !line.numbers().isEmpty();
            if (theirs && line.row()) records++;
            if (!line.numbers().contains(normalize(value))) continue;
            // A line naming no one states a figure over everyone its result covers: no one's own, unless that is one person.
            if (theirs || line.people().isEmpty() && evidence.population.getOrDefault(line, Set.of()).size() < 2) return false;
            others |= !line.people().isEmpty();
        }
        return others && own && figure.compareTo(BigDecimal.valueOf(records)) > 0 && !calculatedFromQuoted(value,
                quoted.stream().filter(other -> other.compareTo(figure) != 0).toList(), false);
    }

    /** A status that is not said to be there yet ("waiting to be approved", "once it is approved"). */
    private static final Pattern POSSIBLE = Pattern.compile(
            "(?i)\\b(?:be|being|if|once|until|when|unless|before|after|whether|should|would|could|can|may|must|will)\\b");

    /** Whether this person's record of exactly the period named is known, and has another status than the one claimed. */
    private static boolean otherStatusInPeriod(String person, Set<String> claimed, List<Set<LocalDate>> dates, Evidence evidence) {
        if (dates.size() != 2) return false;
        List<Line> records = evidence.lines.stream().filter(line -> line.row() && line.owners().contains(person)
                && !line.statuses().isEmpty() && line.periods().stream().anyMatch(period -> dates.getFirst().contains(period[0])
                        && dates.getLast().contains(period[1]))).toList();
        return !records.isEmpty() && records.stream().noneMatch(line -> statusAgrees(claimed, line.statuses()));
    }

    /** The part of a clause a figure stands in: up to the nearest comma, semicolon, bar or bracket on each side. */
    private static String fieldAround(String text, int at) {
        int from = 0;
        for (Matcher separator = METRIC_FIELD.matcher(text); separator.find(); ) {
            if (separator.start() >= at) return text.substring(from, separator.start());
            from = separator.end();
        }
        return text.substring(from);
    }

    /**
     * A calculation the answer writes out ("160 h counted + 64 h outside the month = 224 h", "the 32 is 13 + 7 + 12"),
     * between two positions of its text, with the result it states and whether that is what the figures come to.
     */
    record Calculation(int start, int end, String result, boolean right) {
    }

    private static final String FIGURE = "\\d+(?:[.,]\\d+)?";
    /** What may follow a figure in a calculation: its unit and a few words, and a remark in brackets. */
    private static final String REMARK = "(?:\\s*+(?!(?:is|are|x|plus|minus|times)\\b)\\p{L}[\\p{L}'\u2019-]*+){0,8}+(?:\\s*+\\([^()=]*+\\))?+";
    private static final String SIGN = "\\s*+(?:[+\u2212\u2013\u00d7*\u00f7/-]|(?:x|plus|minus|times)\\b)\\s*+";
    private static final String SIDE = "\\(*+" + FIGURE + REMARK + "\\)*+(?:" + SIGN + "\\(*+" + FIGURE + REMARK + "\\)*+)++";
    private static final Pattern CALCULATION = Pattern.compile("(" + SIDE + ")\\s*+=\\s*+(" + FIGURE + ")|(" + FIGURE + ")" + REMARK
            + "\\s*+(?:is|=)\\s*+(" + SIDE + ")");
    private static final Pattern CALCULATION_PART = Pattern.compile("(" + FIGURE + ")|[+\u2212\u2013\u00d7*\u00f7/x-]");

    static List<Calculation> calculations(String text) {
        List<Calculation> found = new ArrayList<>();
        for (Matcher written = CALCULATION.matcher(text); written.find(); ) {
            String stated = (written.group(2) != null ? written.group(2) : written.group(3)).replace(',', '.');
            BigDecimal value = workOut(written.group(1) != null ? written.group(1) : written.group(4));
            if (value == null) continue;
            if (PERCENT_AFTER.matcher(text).region(written.end(), text.length()).lookingAt()) value = value.movePointRight(2);
            BigDecimal result = new BigDecimal(stated);
            found.add(new Calculation(written.start(), written.end(), normalize(stated),
                    value.setScale(result.scale(), java.math.RoundingMode.HALF_UP).compareTo(result) == 0));
        }
        return found;
    }

    /** What "4 x 2 + 5 x 1" or "(38 h + 35 h) / 2" comes to; null when it cannot be worked out. */
    private static BigDecimal workOut(String side) {
        String text = side.replaceAll("(?<=[\\p{L}\\d]\\s{0,2})\\([^()]*\\)", " ").replaceAll("\\bplus\\b", "+")
                .replaceAll("\\bminus\\b", "-").replaceAll("\\btimes\\b", "x")
                .replaceAll("(?!x\\b)\\p{L}[\\p{L}'\u2019-]*+", " ");
        for (Matcher inner = Pattern.compile("\\(([^()]*)\\)").matcher(text); inner.find(); inner.reset(text)) {
            BigDecimal value = workOut(inner.group(1));
            if (value == null || value.signum() < 0) return null;
            text = text.substring(0, inner.start()) + value.toPlainString() + text.substring(inner.end());
        }
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal term = BigDecimal.ZERO;
        String sign = "+";
        for (Matcher part = CALCULATION_PART.matcher(text); part.find(); ) {
            if (part.group(1) == null) {
                if (!sign.isEmpty()) return null;
                sign = part.group();
                continue;
            }
            if (sign.isEmpty()) return null;
            BigDecimal value = new BigDecimal(part.group(1).replace(',', '.'));
            switch (sign) {
                case "x", "\u00d7", "*" -> term = term.multiply(value);
                case "\u00f7", "/" -> {
                    if (value.signum() == 0) return null;
                    term = term.divide(value, 10, java.math.RoundingMode.HALF_UP);
                }
                default -> {
                    total = total.add(term);
                    term = "+".equals(sign) ? value : value.negate();
                }
            }
            sign = "";
        }
        return sign.isEmpty() ? total.add(term) : null;
    }

    /** A label with its count and the people it lists ("Direct deposit authorization (2): [P1], [P2]"). */
    private static final Pattern COUNTED_LABEL = Pattern.compile("\\((\\d{1,3})\\)\\W*:(.*)", Pattern.DOTALL);

    /** Whether a label's own count differs from the number of people listed after it. */
    private static boolean countsOtherItems(String unit, String value) {
        Matcher label = COUNTED_LABEL.matcher(unit);
        if (!label.find() || !label.group(1).equals(value)) return false;
        long listed = HANDLE_TEXT.matcher(label.group(2)).results().count();
        return listed > 0 && listed != Long.parseLong(value);
    }

    private static Set<String> numbersIn(String text) {
        Set<String> numbers = new HashSet<>();
        for (Matcher token = NUMBER.matcher(withoutDates(stripMarkers(text))); token.find(); ) numbers.add(normalize(token.group()));
        return numbers;
    }

    private static final int QUOTED_CHARS = 160;

    private static String quoted(String clause) {
        String text = clause.replaceAll("\\s+", " ").strip();
        return text.length() <= QUOTED_CHARS ? text : text.substring(0, QUOTED_CHARS).strip() + "...";
    }

    /** Markdown emphasis and heading marks around a line ("**Approvals:**", "### Timesheets"). */
    private static final Pattern MARKUP = Pattern.compile("^[#*_\\s]+|[*_\\s]+$");

    /** A line that introduces a list: it ends with a colon, or it is a Markdown heading. */
    static boolean isHeading(String unit) {
        if (unit == null) return false;
        String text = unit.strip();
        if (text.contains("\n") || text.isEmpty()) return false;
        return text.startsWith("#") || MARKUP.matcher(text).replaceAll("").endsWith(":");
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

    /** Clause boundaries inside one sentence: semicolons, a comma before a space, and contrasting or joining words. */
    private static final Pattern CLAUSE_BREAK = Pattern.compile(
            // A comma inside a date ("Nov 9, 2026", "Monday, November 9") does not end a clause.
            "\\s*;\\s*|(?<!\\b(?:mon|tue|wed|thu|fri|sat|sun)[a-z]{0,6}),\\s+(?!\\d{4}\\b)|\\s+(?:and|but|while|whilst|whereas|versus|vs\\.?|against|compared (?:with|to)|than)\\s+",
            Pattern.CASE_INSENSITIVE);
    /** What is left of a clause that only lists people ("[P1]", "both [P1]"): it shares the next clause's predicate. */
    private static final Pattern ONLY_PEOPLE = Pattern.compile("(?i)^[\\s\\W]*(?:both|either|neither|only)?[\\s\\W]*$");
    static final Pattern NEGATION = Pattern.compile(
            "(?i)(?:\\b(?:not|no|never|none|neither|nor|without|cannot|instead of|rather than)\\b|n['’]t\\b)");
    private static final Pattern USER_ATTRIBUTION = Pattern.compile("(?i)\\b(?:you (?:asked|mentioned|said|wrote|typed|"
            + "stated|suggested|claimed|expected|estimated|quoted)|asked about|you(?:'re| are) asking|your (?:question|"
            + "estimate|figure|claim|number))\\b");

    /**
     * The clauses of one unit. A clause that only names people ("[P1] and [P2] are approved") is joined to the next,
     * so the shared predicate applies to every person it lists.
     */
    static List<String> clauses(String unit) {
        List<String> out = new ArrayList<>();
        String pending = "";
        // Split only at breaks outside parentheses: "8 hours (REJECTED, period ...)" keeps its qualifier with its value.
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int from = 0;
        int scanned = 0;
        Matcher breaks = CLAUSE_BREAK.matcher(unit);
        while (breaks.find()) {
            for (; scanned < breaks.start(); scanned++) {
                char c = unit.charAt(scanned);
                if (c == '(' || c == '[') depth++;
                else if ((c == ')' || c == ']') && depth > 0) depth--;
            }
            if (depth > 0) continue;
            parts.add(unit.substring(from, breaks.start()));
            from = breaks.end();
            scanned = Math.max(scanned, breaks.end());
        }
        parts.add(unit.substring(from));
        for (String part : parts) {
            if (part.isBlank()) continue;
            String rest = HANDLE_TEXT.matcher(part).replaceAll(" ");
            if (HANDLE_TEXT.matcher(part).find() && ONLY_PEOPLE.matcher(rest).matches()) {
                pending = pending + part + " ";
                continue;
            }
            out.add(pending + part);
            pending = "";
        }
        if (!pending.isBlank()) out.add(pending.strip());
        return out.isEmpty() ? List.of(unit) : out;
    }

    /** A clause about the signed-in user: it opens with "you"/"your" ("you have 7", "2. You: 40 h") or says "(you)". */
    private static final Pattern YOU_SUBJECT = Pattern.compile(
            "(?i)^[\\s\\W]*(?:\\d{1,3}[.)]\\s+)?(?:(?:and|but|while|whilst|whereas|plus|so)\\s+)?(?:you|your|yours)\\b|\\(you\\)");

    /**
     * The people a clause is about: its handles, and "you" when the user is its subject. Result lines name the user as
     * "you" or "[P1] (you)" (see {@link #line}); without this a clause about the user inherited the previous clause's
     * person, so "[P2] has 3, and you have 7" bound the user's 7 to [P2].
     */
    static Set<String> subjects(String clause) {
        Set<String> people = new LinkedHashSet<>(WaviPersonHandles.handlesIn(clause));
        if (YOU_SUBJECT.matcher(clause).find() && !USER_ATTRIBUTION.matcher(clause).find()) people.add("you");
        if (clause.contains(WaviPersonHandles.OUTSIDER)) people.add(OUTSIDER_KEY);
        return people;
    }

    /** "you" anywhere in a sentence, not only as its subject ("[P2] asked you for it"). */
    private static final Pattern MENTIONS_YOU = Pattern.compile("(?i)\\b(?:you|your|yours)\\b");

    /** Everyone a text names: its handles, the user when it mentions them, and someone outside the user's scope. */
    static Set<String> namedIn(String text) {
        Set<String> people = new LinkedHashSet<>(WaviPersonHandles.handlesIn(text));
        if (MENTIONS_YOU.matcher(text).find()) people.add("you");
        if (text.contains(WaviPersonHandles.OUTSIDER)) people.add(OUTSIDER_KEY);
        return people;
    }

    /** The person key for someone outside the user's scope, written "[another person]" in results and answers. */
    static final String OUTSIDER_KEY = "outsider";
    private static final Pattern LIST_SUBJECT = Pattern.compile("^\\s*(?:[-*•]|\\d{1,3}[.)])\\s+(?:\\[P(\\d{1,4})\\]|(you)\\b|("
            + Pattern.quote(WaviPersonHandles.OUTSIDER) + "))");

    /** The person a listed result line is about: the one it opens with ("- [P2] | ...", "- you: 40 h"), if any. */
    static Set<String> listSubject(String text) {
        Matcher matcher = LIST_SUBJECT.matcher(text);
        if (!matcher.find()) return Set.of();
        if (matcher.group(1) != null) return Set.of("P" + matcher.group(1));
        return Set.of(matcher.group(2) != null ? "you" : OUTSIDER_KEY);
    }

    /** The statuses a text names that the cited records actually carry ("pending" for SUBMITTED is a synonym, no claim). */
    private static Set<String> recordStatusesIn(String text, Evidence evidence) {
        Set<String> statuses = new LinkedHashSet<>(statusesIn(stripMarkers(text)));
        statuses.retainAll(evidence.recordStatuses());
        return statuses;
    }

    /**
     * Whether a claimed status agrees with a record's: the same status, or "submitted" said of a record that was then
     * approved or rejected (every decided timesheet was submitted first).
     */
    static boolean statusAgrees(Set<String> claimed, Set<String> actual) {
        if (actual.stream().anyMatch(claimed::contains)) return true;
        return claimed.contains("SUBMITTED") && (actual.contains("APPROVED") || actual.contains("REJECTED"));
    }

    /** Every status on the cited records that name this person. */
    private static Set<String> statusesOf(String person, Evidence evidence) {
        Set<String> statuses = new LinkedHashSet<>();
        for (Line line : evidence.lines) {
            if (line.people().contains(person)) statuses.addAll(line.statuses());
        }
        return statuses;
    }

    /** Whether a record of one of these people (or any record, with no person named) covers one of the dates. */
    private static boolean coveredByRecord(Set<LocalDate> readings, Set<String> people, Evidence evidence) {
        for (Line line : evidence.lines) {
            boolean person = people.isEmpty() || line.people().isEmpty() || line.people().stream().anyMatch(people::contains);
            if (person && readings.stream().anyMatch(day -> covers(line, day))) return true;
        }
        return false;
    }

    /**
     * A total, difference or average of the named people's own record figures, one figure per person ("[P1] and [P2]
     * worked 48 hours together"), so a correct comparison need not quote every operand.
     */
    static boolean calculatedForPeople(String token, Set<String> people, Evidence evidence) {
        if (people.size() < 2 || people.size() > 4) return false;
        BigDecimal value;
        try {
            value = new BigDecimal(token.replace(',', '.'));
        } catch (NumberFormatException notPlain) {
            return false;
        }
        List<List<BigDecimal>> perPerson = new ArrayList<>();
        for (String person : people) {
            List<BigDecimal> figures = new ArrayList<>();
            for (Line line : evidence.lines) {
                if (!line.people().contains(person) || line.people().size() > 2) continue;
                for (String number : line.numbers()) {
                    try {
                        BigDecimal figure = new BigDecimal(number);
                        if (!figures.contains(figure) && figures.size() < 8) figures.add(figure);
                    } catch (NumberFormatException ignored) {
                        // a date part or range: not an operand
                    }
                }
            }
            if (figures.isEmpty()) return false;
            perPerson.add(figures);
        }
        BigDecimal tolerance = new BigDecimal("0.01");
        List<BigDecimal> sums = new ArrayList<>(List.of(BigDecimal.ZERO));
        for (List<BigDecimal> figures : perPerson) {
            List<BigDecimal> next = new ArrayList<>();
            for (BigDecimal partial : sums) for (BigDecimal figure : figures) next.add(partial.add(figure));
            sums = next;
        }
        BigDecimal count = BigDecimal.valueOf(perPerson.size());
        for (BigDecimal sum : sums) {
            if (sum.subtract(value).abs().compareTo(tolerance) <= 0) return true;
            if (sum.divide(count, 2, java.math.RoundingMode.HALF_UP).subtract(value).abs().compareTo(tolerance) <= 0) return true;
        }
        if (perPerson.size() == 2) {
            for (BigDecimal a : perPerson.get(0)) for (BigDecimal b : perPerson.get(1)) {
                if (a.subtract(b).abs().subtract(value).abs().compareTo(tolerance) <= 0) return true;
            }
        }
        return false;
    }

    private static boolean isQuestion(String sentence) {
        String text = sentence.strip();
        return text.endsWith("?") || text.startsWith("¿");
    }

    /** A sentence's figures to check: list markers, handles, placeholders and dates removed (dates are checked as dates). */
    /** A calendar quarter or half-year named as a period ("Q4", "Q4 2026", "H2"): a period's name, not a figure. */
    private static final Pattern PERIOD_LABEL = Pattern.compile("\\b(?:Q[1-4]|H[12])\\b");

    private static String figuresOf(String sentence, Evidence evidence) {
        String stripped = PERIOD_LABEL.matcher(LIST_MARKER.matcher(stripMarkers(sentence)).replaceAll(" ")).replaceAll(" ");
        return ANY_CASE_IDENTIFIER.matcher(withoutDates(stripped))
                .replaceAll(name -> evidence.identifiers.contains(identifierKey(name.group())) ? " "
                        : Matcher.quoteReplacement(name.group()));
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
        return associated(forms, date, people, statuses, sentenceDates, evidence, false);
    }

    /**
     * @param named the clause itself names its people (not inherited from an earlier clause): a figure over a group (a
     *              line naming no one) is then theirs only when the group is exactly them - a team or organization total
     *              is not one member's figure.
     */
    private static boolean associated(List<String> forms, boolean date, Set<String> people, Set<String> statuses,
                                      List<Set<LocalDate>> sentenceDates, Evidence evidence, boolean named) {
        return associated(forms, date, people, statuses, sentenceDates, evidence, named, false);
    }

    /**
     * @param metric the statuses are the figure's own metric ("80 h approved"), not the clause's: the fact must state the
     *               figure in a field of that status (or on a record of that status). A figure with no status of its own
     *               on a line that breaks its total down by status ("80 h (approved 40 h, submitted 40 h)") is the total
     *               over all of them, a different calculation from any one status's figure.
     */
    private static boolean associated(List<String> forms, boolean date, Set<String> people, Set<String> statuses,
                                      List<Set<LocalDate>> sentenceDates, Evidence evidence, boolean named,
                                      boolean metric) {
        return associated(forms, date, people, statuses, sentenceDates, evidence, named, metric, RecordKind.NONE);
    }

    /**
     * @param kind the module and category the clause names: a record of another module or category does not support the
     *             value (a line that has none says nothing on that point)
     */
    private static boolean associated(List<String> forms, boolean date, Set<String> people, Set<String> statuses,
                                      List<Set<LocalDate>> sentenceDates, Evidence evidence, boolean named,
                                      boolean metric, RecordKind kind) {
        return attribution(forms, date, people, statuses, sentenceDates, evidence, named, metric, kind, null)
                != Attribution.NONE;
    }

    /** How a value is attached to the records that state it. */
    enum Attribution {
        /** To a record of one of the people named (or to a figure over a group that is theirs). */
        OWN,
        /**
         * Only to someone else's record that names these people in a role on it (who requested it, who prepares it,
         * its reviewer, the manager): "[P2]'s offer letter starts on 2026-09-01" when the offer letter is [P1]'s and
         * [P2] prepares it. Whether the sentence means the role ("[P2] must prepare it by 2026-12-12") or makes the
         * value theirs is a question of meaning for the evidence review.
         */
        ROLE,
        /** To no record of these people. */
        NONE
    }

    /**
     * @param context the people the record unit names besides the clause (a list row's other clauses and its
     *                heading): a record whose own person is among them is named there, so a role person in the clause
     *                does not take its values. Null: a role on the record counts like its own person.
     */
    private static Attribution attribution(List<String> forms, boolean date, Set<String> people, Set<String> statuses,
                                           List<Set<LocalDate>> sentenceDates, Evidence evidence, boolean named,
                                           boolean metric, RecordKind kind, Set<String> context) {
        if (people.isEmpty() && statuses.isEmpty() && sentenceDates.isEmpty() && kind.isEmpty()) return Attribution.OWN;
        List<Line> stating = new ArrayList<>();
        for (Line line : evidence.lines) {
            boolean states = date
                    ? forms.stream().anyMatch(form -> line.dates().contains(LocalDate.parse(form)))
                    : forms.stream().anyMatch(line.numbers()::contains);
            if (states) stating.add(line);
        }
        if (stating.isEmpty()) return Attribution.OWN;
        boolean role = false;
        for (Line line : stating) {
            boolean person = people.isEmpty() || (line.people().isEmpty() && groupFigureFor(line, people, named, forms, evidence))
                    || line.people().stream().anyMatch(people::contains);
            boolean status;
            if (metric && !date) {
                Set<String> own = fieldStatuses(line, forms, METRIC_FIELD, false);
                status = !own.isEmpty() ? statusAgrees(statuses, own)
                        : line.row() && !line.statuses().isEmpty() ? statusAgrees(statuses, line.statuses())
                        : !breakdownTotal(line, forms);
            } else {
                // A figure qualified by a status ("3 are submitted") must come from a record field with that same status;
                // a date may be an earlier step's ("submitted 2026-11-20" of a timesheet that was then rejected).
                Set<String> lineStatuses = fieldStatuses(line, forms, date);
                status = statuses.isEmpty() || lineStatuses.isEmpty()
                        || (date ? statusAgrees(statuses, lineStatuses) : lineStatuses.stream().anyMatch(statuses::contains));
            }
            boolean period = date || sentenceDates.isEmpty() || (line.periods().isEmpty() && line.dates().isEmpty())
                    || sentenceDates.stream().anyMatch(readings -> readings.stream().anyMatch(day -> covers(line, day)));
            if (!person || !status || !period || !kind.admits(line) || (!date && ofAnotherKind(line, forms, kind))) continue;
            if (context == null || people.isEmpty() || line.people().isEmpty()
                    || line.owners().stream().anyMatch(owner -> people.contains(owner) || context.contains(owner))) {
                return Attribution.OWN;
            }
            role = true;
        }
        return role ? Attribution.ROLE : Attribution.NONE;
    }

    /**
     * Whether these people appear on the cited records of the clause's categories only in a role (requested by,
     * prepares, reviewer), never as the person a record is about, and no such record's own person is named in context.
     */
    private static boolean roleOnly(Set<String> people, RecordKind kind, Set<String> context, Evidence evidence) {
        boolean role = false;
        for (Line line : evidence.lines) {
            if (line.category() == null || !kind.categories().contains(line.category())) continue;
            if (line.owners().stream().anyMatch(owner -> people.contains(owner) || context.contains(owner))) return false;
            if (line.people().stream().anyMatch(people::contains)) role = true;
        }
        return role;
    }

    /**
     * Whether a summary line states the figure for another kind of record than the clause names ("13 timesheets to
     * review; 7 pending profile change requests": 13 is not a number of profile changes). A field that names no kind has
     * its line's. A clause that names two kinds compares or adds them, and its figure need be neither's.
     */
    private static boolean ofAnotherKind(Line line, List<String> forms, RecordKind kind) {
        if (line.module() != null || kind.modules().size() != 1) return false;
        Set<String> whole = recordKind(line.text()).modules();
        boolean another = false;
        for (String field : METRIC_FIELD.split(line.text())) {
            if (numbersIn(field).stream().noneMatch(forms::contains)) continue;
            Set<String> own = recordKind(field).modules();
            if (own.isEmpty()) own = whole;
            if (own.isEmpty() || own.stream().anyMatch(kind.modules()::contains)) return false;
            another = true;
        }
        return another;
    }

    /** Whether every record that states the figure is a summary line giving it for another kind of record. */
    private static boolean onlyOfAnotherKind(List<String> forms, RecordKind kind, Evidence evidence) {
        List<Line> stating = evidence.lines.stream().filter(line -> forms.stream().anyMatch(line.numbers()::contains)).toList();
        return !stating.isEmpty() && stating.stream().allMatch(line -> ofAnotherKind(line, forms, kind));
    }

    /** Whether the figure is calculated from the other record figures of its own sentence. */
    private static boolean calculatedWithin(String sentence, String value, boolean percent, Evidence evidence) {
        List<BigDecimal> others = new ArrayList<>();
        for (String number : numbersIn(figuresOf(sentence, evidence))) {
            if (!number.equals(normalize(value)) && DECIMAL.matcher(number).matches() && recordNumber(number, evidence)) {
                others.add(new BigDecimal(number));
            }
        }
        return calculatedFromQuoted(value, others, percent);
    }

    /** The module and record categories a clause names; NONE when it names neither. */
    record RecordKind(Set<String> modules, Set<String> categories) {
        static final RecordKind NONE = new RecordKind(Set.of(), Set.of());

        boolean isEmpty() {
            return modules.isEmpty() && categories.isEmpty();
        }

        /** A record of another module or category does not support the clause; a line with none says nothing. */
        boolean admits(Line line) {
            if (line.module() != null && !modules.isEmpty() && !modules.contains(line.module())) return false;
            return line.category() == null || categories.isEmpty() || categories.contains(line.category());
        }
    }

    /**
     * Each module's name as the application words it, and the record categories it has: the domain's own types
     * (document types, profile fields), so the vocabulary is the application's, not a list of phrasings.
     */
    private static final Map<String, Set<String>> MODULE_NAMES = Map.of(
            WaviToolResult.Module.TIMESHEET.name(), Set.of("TIMESHEET"),
            WaviToolResult.Module.PROFILE_CHANGE.name(), Set.of("PROFILE_CHANGE"),
            WaviToolResult.Module.DOCUMENT_REQUEST.name(), Set.of("DOCUMENT_REQUEST"));
    private static final Set<String> CATEGORY_NAMES;

    static {
        Set<String> names = new LinkedHashSet<>();
        for (Enum<?>[] values : List.<Enum<?>[]>of(com.waypoint.enums.RequestedDocumentType.values(),
                com.waypoint.enums.ProfileChangeField.values())) {
            // A one-word name shorter than five letters ("NAME") is an ordinary word, not a category.
            for (Enum<?> value : values) if (value.name().contains("_") || value.name().length() >= 5) names.add(value.name());
        }
        CATEGORY_NAMES = Set.copyOf(names);
    }

    /** The modules and categories a clause names, matched like statuses (singular or plural, spaces for underscores). */
    static RecordKind recordKind(String clause) {
        String upper = " " + stripMarkers(clause).toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]+", " ") + " ";
        String spaced = upper.replace('_', ' ');
        Set<String> modules = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> module : MODULE_NAMES.entrySet()) {
            for (String name : module.getValue()) if (names(upper, spaced, name)) modules.add(module.getKey());
        }
        Set<String> categories = new LinkedHashSet<>();
        for (String category : CATEGORY_NAMES) if (names(upper, spaced, category)) categories.add(category);
        return modules.isEmpty() && categories.isEmpty() ? RecordKind.NONE : new RecordKind(Set.copyOf(modules), Set.copyOf(categories));
    }

    private static boolean names(String upper, String spaced, String name) {
        String words = name.replace('_', ' ');
        return upper.contains(" " + name + " ") || upper.contains(" " + name + "S ")
                || spaced.contains(" " + words + " ") || spaced.contains(" " + words + "S ");
    }

    /**
     * The single days a clause states ("on 2026-11-03", "on Tuesday") that fall inside a multi-day record period of its
     * people: a figure said of such a day is a claim about that day's own entry. A clause stating a range (two dates),
     * or a day no record period contains, makes no such claim.
     */
    private static Set<LocalDate> dayReferences(String clause, List<Set<LocalDate>> clauseDates, Set<String> people,
                                                Evidence evidence) {
        Set<LocalDate> days = new LinkedHashSet<>();
        if (clauseDates.size() == 1) {
            days.addAll(clauseDates.getFirst());
        } else if (clauseDates.isEmpty()) {
            Set<java.time.DayOfWeek> weekdays = weekdaysIn(clause);
            if (weekdays.size() != 1) return Set.of();
            java.time.DayOfWeek weekday = weekdays.iterator().next();
            for (Line line : evidence.lines) {
                if (!personAgrees(line, people)) continue;
                for (LocalDate[] period : line.periods()) {
                    if (!period[0].isBefore(period[1]) || period[0].plusDays(6).isBefore(period[1])) continue;
                    for (LocalDate day = period[0]; !day.isAfter(period[1]); day = day.plusDays(1)) {
                        if (day.getDayOfWeek() == weekday) days.add(day);
                    }
                }
            }
        }
        days.removeIf(day -> evidence.lines.stream().noneMatch(line -> personAgrees(line, people)
                && line.periods().stream().anyMatch(period -> period[0].isBefore(period[1])
                        && !day.isBefore(period[0]) && !day.isAfter(period[1]))));
        return days;
    }

    /** Day names as the calendar gives them (full and three-letter), as whole words of the clause. */
    private static Set<java.time.DayOfWeek> weekdaysIn(String clause) {
        Set<java.time.DayOfWeek> found = java.util.EnumSet.noneOf(java.time.DayOfWeek.class);
        Matcher word = WORD.matcher(clause);
        while (word.find()) {
            String lower = word.group().toLowerCase(Locale.ROOT);
            for (java.time.DayOfWeek day : java.time.DayOfWeek.values()) {
                String full = day.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH).toLowerCase(Locale.ROOT);
                if (lower.equals(full) || lower.equals(full + "s")) found.add(day);
            }
        }
        return found;
    }

    private static boolean personAgrees(Line line, Set<String> people) {
        return people.isEmpty() || line.people().isEmpty() || line.people().stream().anyMatch(people::contains);
    }

    /**
     * Whether a record states this figure for one of these days: as that day's own entry, on a result covering exactly
     * that day, or beside a date of the record itself (its start or end, when it was submitted or decided) when the
     * record has no entry for that day.
     */
    private static boolean statedForDay(List<String> forms, Set<LocalDate> days, Set<String> people, Evidence evidence) {
        for (Line line : evidence.lines) {
            if (!personAgrees(line, people)) continue;
            Set<String> entries = new HashSet<>();
            line.dayFigures().values().forEach(entries::addAll);
            for (LocalDate day : days) {
                Set<String> entry = line.dayFigures().get(day);
                if (entry != null && forms.stream().anyMatch(entry::contains)) return true;
                if (forms.stream().noneMatch(line.numbers()::contains)) continue;
                boolean onlyThatDay = line.periods().stream().anyMatch(period -> period[0].equals(day) && period[1].equals(day));
                if (onlyThatDay) return true;
                // A whole-record figure beside one of the record's own dates ("the week of Nov 2: 40 h", "submitted on
                // Nov 4"): never a day's entry figure, which only its own day supports.
                boolean recordFigure = forms.stream().anyMatch(form -> line.numbers().contains(form) && !entries.contains(form));
                boolean boundary = line.periods().stream().anyMatch(period -> period[0].equals(day) || period[1].equals(day));
                if (recordFigure && (boundary || (entry == null && line.dates().contains(day)))) return true;
            }
        }
        return false;
    }

    /**
     * The quoted figures that are one person's own: on lines about them, or on a line naming no one whose result covers
     * only them (their own count or total).
     */
    private static List<BigDecimal> quotedFor(String person, List<BigDecimal> quoted, Evidence evidence) {
        Set<String> theirs = new HashSet<>();
        for (Line line : evidence.lines) {
            boolean about = line.people().contains(person) && line.people().size() <= 2;
            Set<String> population = evidence.population.get(line);
            boolean onlyThem = line.people().isEmpty() && population != null && population.equals(Set.of(person));
            if (about || onlyThem) theirs.addAll(line.numbers());
        }
        List<BigDecimal> own = new ArrayList<>();
        for (BigDecimal value : quoted) {
            if (theirs.contains(normalize(value.toPlainString()))) own.add(value);
        }
        return own;
    }

    /**
     * Words for doing something on a record, mapped to the service actions (WaviToolResult.Row#actions) that give the
     * user that step: the action names of the modules, in words. A past form ("approved") is a record's history, not
     * something for the user to do, so only the base forms are here.
     */
    private static final Set<String> REVIEW_ACTIONS = Set.of("REVIEW", "ADMIN_APPROVAL", "I983_REVIEW");
    private static final Set<String> COMPLETE_ACTIONS = Set.of("COMPLETE", "PREPARE", "REVISE", "I983_CORRECTION");
    private static final Map<String, Set<String>> ACTION_VERBS = Map.ofEntries(
            Map.entry("review", REVIEW_ACTIONS), Map.entry("approve", REVIEW_ACTIONS), Map.entry("reject", REVIEW_ACTIONS),
            Map.entry("decide", REVIEW_ACTIONS),
            Map.entry("complete", COMPLETE_ACTIONS), Map.entry("submit", COMPLETE_ACTIONS),
            Map.entry("resubmit", COMPLETE_ACTIONS), Map.entry("finish", COMPLETE_ACTIONS),
            Map.entry("correct", Set.of("REVISE", "I983_CORRECTION", "COMPLETE")),
            Map.entry("revise", Set.of("REVISE", "I983_CORRECTION", "COMPLETE")),
            Map.entry("upload", Set.of("PROVIDE_DOCUMENT", "PREPARE")), Map.entry("provide", Set.of("PROVIDE_DOCUMENT", "PREPARE")),
            Map.entry("prepare", Set.of("PREPARE")), Map.entry("send", Set.of("SEND")));
    /** Nouns for the user's own step on a record ("awaiting your review"); "action" names any step. */
    private static final Map<String, Set<String>> ACTION_NOUNS = Map.of("review", REVIEW_ACTIONS,
            "approval", REVIEW_ACTIONS, "decision", REVIEW_ACTIONS, "reviews", REVIEW_ACTIONS,
            "approvals", REVIEW_ACTIONS, "decisions", REVIEW_ACTIONS, "action", Set.of(), "attention", Set.of());

    /**
     * The actions a clause says the user may or must take, or null when it says none: "you" with an action verb ("you
     * can approve", "you need to complete"), "your" with an action noun ("awaiting your review"), or a record waiting on
     * the user ("waiting on you"). An empty set means any action.
     */
    static Set<String> claimedActions(String clause) {
        List<String> words = new ArrayList<>();
        for (Matcher word = WORD.matcher(stripMarkers(clause)); word.find(); ) words.add(word.group().toLowerCase(Locale.ROOT));
        Set<String> claimed = null;
        for (int i = 0; i < words.size(); i++) {
            String word = words.get(i);
            // The user as the one who acts: "you" (you'll, you're) shortly before the verb ("you can approve", "you need
            // to complete"), not "HR will send you".
            if (ACTION_VERBS.containsKey(word) && userActsBefore(words, i)) claimed = merge(claimed, ACTION_VERBS.get(word));
            if (word.equals("your") && i + 1 < words.size() && ACTION_NOUNS.containsKey(words.get(i + 1))) {
                claimed = merge(claimed, ACTION_NOUNS.get(words.get(i + 1)));
            }
            if ((word.equals("waiting") || word.equals("awaiting") || word.equals("waits")) && i + 2 < words.size()
                    && (words.get(i + 1).equals("on") || words.get(i + 1).equals("for")) && words.get(i + 2).equals("you")) {
                claimed = merge(claimed, Set.of());
            }
        }
        return claimed;
    }

    private static boolean userActsBefore(List<String> words, int verb) {
        for (int j = Math.max(0, verb - 4); j < verb; j++) {
            String word = words.get(j);
            if (word.equals("you") || word.startsWith("you'") || word.startsWith("you’")) return true;
        }
        return false;
    }

    private static Set<String> merge(Set<String> claimed, Set<String> more) {
        if (claimed != null && claimed.isEmpty()) return claimed;
        if (more.isEmpty()) return Set.of();
        Set<String> all = new LinkedHashSet<>(claimed == null ? Set.of() : claimed);
        all.addAll(more);
        return all;
    }

    /**
     * A clause's claim about the user's step on a record, checked against the records whose module decided the user's
     * actions: those of the people it names (or, naming no one else, any such record it identifies by date, status or
     * module). Supported when one of them carries the claimed action; a denial ("you don't need to review [P2]'s
     * timesheet") when none of them does. Records whose actions are not decided are no evidence either way.
     */
    private static Problem actionClaim(String clause, Set<String> people, Set<String> statuses,
                                       List<Set<LocalDate>> clauseDates, boolean negated, RecordKind kind, Evidence evidence,
                                       Set<String> inherited) {
        Set<String> own = claimedActions(clause);
        // A row that states no step of its own is the step its list's heading names, unless it says itself whom it
        // waits on.
        Set<String> claimed = own != null ? own : WAITS_ON.matcher(clause).find() ? null : inherited;
        if (claimed == null) return null;
        // A step on a kind of record none of the cited records is ("you need to provide an experience letter"): nothing
        // read shows it, so the evidence review decides.
        if (!negated && !kind.categories().isEmpty() && evidence.lines.stream().anyMatch(Line::actionsKnown)
                && evidence.lines.stream().noneMatch(line -> line.category() != null
                        && kind.categories().contains(line.category()))) {
            return new Problem(Kind.ASSOCIATION, String.join("/", kind.categories()));
        }
        Set<String> others = new LinkedHashSet<>(people);
        others.remove("you");
        if (others.isEmpty() && clauseDates.isEmpty() && statuses.isEmpty() && kind.modules().isEmpty()) return null;
        if (others.isEmpty() && negated) return null;
        List<Line> records = new ArrayList<>();
        for (Line line : evidence.lines) {
            if (!line.actionsKnown() || !kind.admits(line)) continue;
            if (!others.isEmpty() && line.people().stream().noneMatch(others::contains)) continue;
            if (!statuses.isEmpty() && !line.statuses().isEmpty() && !statusAgrees(statuses, line.statuses())) continue;
            if (!clauseDates.isEmpty() && clauseDates.stream().noneMatch(readings -> readings.stream().anyMatch(day -> covers(line, day)))) continue;
            records.add(line);
        }
        if (records.isEmpty()) return null;
        java.util.function.Predicate<Line> carries = line -> claimed.isEmpty() ? !line.actions().isEmpty()
                : line.actions().stream().anyMatch(claimed::contains);
        boolean contradicted = negated ? records.stream().allMatch(carries) : records.stream().noneMatch(carries);
        if (!contradicted) return null;
        String who = others.isEmpty() ? "your record" : String.join(", ", others.stream().map(person -> "[" + person + "]").toList());
        return new Problem(Kind.ACTION, (negated ? "no " : "") + (claimed.isEmpty() ? "action" : String.join("/", claimed))
                + " for you on " + who);
    }

    /**
     * Whether a figure on a line naming no one may be said of these people. Unchanged for a clause that names no one in
     * particular or only the user ("your team logged 80 h"); for one naming people, the line's result must cover no one
     * else: "[P3] logged 80 h" is refused when 80 h is the total over [P3], [P4] and others.
     */
    private static boolean groupFigureFor(Line line, Set<String> people, boolean named, List<String> forms,
                                          Evidence evidence) {
        if (!named || people.stream().allMatch("you"::equals)) return true;
        // A count of exactly the people the clause names ("Employees: 2 ([P2], [P4])") is theirs.
        if (forms.contains(String.valueOf(people.size()))) return true;
        Set<String> covered = evidence.population.get(line);
        return covered == null || covered.isEmpty() || people.containsAll(covered);
    }

    /** The statuses that qualify a value on a record row: those in the value's own field, else the row's. */
    private static Set<String> fieldStatuses(Line line, List<String> forms, boolean date) {
        Set<String> found = fieldStatuses(line, forms, RECORD_FIELD, date);
        return found != null ? found : line.row() ? line.statuses() : Set.of();
    }

    /** Fields of a record line ("8 hours (REJECTED, period ...)": a bracket qualifies the value before it). */
    private static final Pattern RECORD_FIELD = Pattern.compile("[|;,]");
    /** Fields for a figure's own metric: a bracket is its own field, so "80 h (approved 40 h)" leaves 80 unqualified. */
    private static final Pattern METRIC_FIELD = Pattern.compile("[|;,()]");

    /**
     * The statuses of the fields of {@code line} (split at {@code separators}) that state the value; a record row's own
     * status stands in for a field that names none. Null when no field states the value.
     */
    private static Set<String> fieldStatuses(Line line, List<String> forms, Pattern separators, boolean date) {
        return fieldStatuses(line, forms, separators, date, true);
    }

    /** @param rowStatus whether a record row's status stands in for a field that names none */
    private static Set<String> fieldStatuses(Line line, List<String> forms, Pattern separators, boolean date, boolean rowStatus) {
        // The same value can stand in several fields of one line ("8 hours (REJECTED ...); 8 hours (SUBMITTED ...)"):
        // each of those fields' statuses qualifies it.
        Set<String> found = new LinkedHashSet<>();
        boolean anyField = false;
        for (String field : separators.split(line.text())) {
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
                anyField = true;
                Set<String> own = statusesIn(field);
                // A record row's status qualifies every value on it; a summary line's only the value beside it.
                found.addAll(own.isEmpty() ? (rowStatus && line.row() ? line.statuses() : Set.of()) : own);
            }
        }
        return anyField ? found : null;
    }

    /**
     * Whether the line breaks a total down by status and the value is not one of the parts: some OTHER figure on it is
     * qualified by a status of its own field ("80 h (approved 40 h, submitted 40 h)" for 80).
     */
    private static boolean breakdownTotal(Line line, List<String> forms) {
        for (String number : line.numbers()) {
            if (forms.contains(number)) continue;
            Set<String> own = fieldStatuses(line, List.of(number), METRIC_FIELD, false);
            if (own != null && !own.isEmpty()) return true;
        }
        return false;
    }

    /** How far a status word may stand from its figure to name that figure's metric ("80 h approved", "approved hours: 40"). */
    private static final int METRIC_WORDS = 3;

    /**
     * The record statuses written beside one figure of a clause: in the few words after it (up to the next figure), or
     * else in the few words before it (back to the previous figure). Empty when the figure carries no status of its own.
     */
    static Set<String> figureStatuses(String clause, int start, int end, Evidence evidence) {
        String after = clause.substring(end);
        Matcher nextFigure = Pattern.compile("\\d").matcher(after);
        if (nextFigure.find()) after = after.substring(0, nextFigure.start());
        Set<String> found = statusesIn(String.join(" ", nearWords(after, true)));
        if (found.isEmpty()) {
            String before = clause.substring(0, start);
            int previous = -1;
            for (int i = before.length() - 1; i >= 0; i--) {
                if (Character.isDigit(before.charAt(i))) {
                    previous = i;
                    break;
                }
            }
            found = statusesIn(String.join(" ", nearWords(before.substring(previous + 1), false)));
        }
        found.retainAll(evidence.recordStatuses());
        return found;
    }

    /**
     * Whether this figure carries no status of its own while the records state another figure of the same clause under
     * the clause's status: the status is then that other figure's, however the sentence words it.
     */
    private static boolean statusOfAnotherFigure(String clause, int start, int end, Set<String> people, Set<String> statuses,
                                                 List<Set<LocalDate>> clauseDates, RecordKind kind, Evidence evidence) {
        if (!figureStatuses(clause, start, end, evidence).isEmpty()) return false;
        String value = clause.substring(start, end);
        for (Matcher token = NUMBER.matcher(clause); token.find(); ) {
            String other = token.group();
            if (other.equals(value) || !recordNumber(other, evidence)) continue;
            List<String> forms = List.of(normalize(other), normalize(other.replace(',', '.')));
            if (associated(forms, false, people, statuses, clauseDates, evidence, false, true, kind)) return true;
        }
        return false;
    }

    /**
     * Whether these people's own lines state the figure, but none of them with this status: as a total broken down by
     * status, or under another status. False when no line of theirs says anything about the figure's status.
     */
    private static boolean statedOtherwise(List<String> forms, Set<String> people, Set<String> status,
                                           List<Set<LocalDate>> clauseDates, RecordKind kind, Evidence evidence) {
        boolean otherwise = false;
        for (Line line : evidence.lines) {
            if (forms.stream().noneMatch(line.numbers()::contains) || line.people().stream().noneMatch(people::contains)
                    || !kind.admits(line)) continue;
            if (!clauseDates.isEmpty() && !(line.periods().isEmpty() && line.dates().isEmpty())
                    && clauseDates.stream().noneMatch(readings -> readings.stream().anyMatch(day -> covers(line, day)))) continue;
            Set<String> own = fieldStatuses(line, forms, METRIC_FIELD, false, false);
            if (own != null && !own.isEmpty()) {
                if (statusAgrees(status, own)) return false;
                otherwise = true;
            } else if (partsHaveStatuses(line, forms)) {
                otherwise = true;
            } else if (line.row() && !line.statuses().isEmpty()) {
                if (statusAgrees(status, line.statuses())) return false;
                otherwise = true;
            }
        }
        return otherwise;
    }

    /** Whether the line, a row too, gives other figures a status in their own fields: the value is then the total. */
    private static boolean partsHaveStatuses(Line line, List<String> forms) {
        for (String number : line.numbers()) {
            if (forms.contains(number)) continue;
            Set<String> own = fieldStatuses(line, List.of(number), METRIC_FIELD, false, false);
            if (own != null && !own.isEmpty()) return true;
        }
        return false;
    }

    private static List<String> nearWords(String text, boolean first) {
        List<String> words = new ArrayList<>();
        for (Matcher word = WORD.matcher(text); word.find(); ) words.add(word.group());
        if (words.size() <= METRIC_WORDS) return words;
        return first ? words.subList(0, METRIC_WORDS) : words.subList(words.size() - METRIC_WORDS, words.size());
    }

    private static boolean covers(Line line, LocalDate day) {
        if (line.dates().contains(day)) return true;
        for (LocalDate[] period : line.periods()) {
            if (!day.isBefore(period[0]) && !day.isAfter(period[1])) return true;
        }
        return false;
    }

    /** A month's name or abbreviation in the languages answers are written in (en, es, fr, de, pt, it). */
    private static final String MONTH_WORD = "\\b(?:jan|january|enero|janvier|janeiro|januar|gennaio"
            + "|feb|february|febrero|f[ée]vrier|fevereiro|februar|febbraio"
            + "|mar|march|marzo|mars|m[äa]rz|maerz|mar[çc]o"
            + "|apr|april|abril|avril|aprile"
            + "|may|mayo|mai|maio|maggio"
            + "|jun|june|junio|juin|juni|junho|giugno"
            + "|jul|july|julio|juillet|juli|julho|luglio"
            + "|aug|august|agosto|ao[uû]t"
            + "|sep|sept|september|septiembre|setiembre|septembre|setembro|settembre"
            + "|oct|october|octubre|octobre|outubro|oktober|ottobre"
            + "|nov|november|noviembre|novembre|novembro"
            + "|dec|december|diciembre|d[ée]cembre|dezember|dezembro|dicembre)\\b\\.?";
    /** One short connecting word between a day and its month or a month and its year ("of", "de", "di", "the"). */
    private static final String CONNECTOR = "(?:\\p{L}{1,3}\\s+)?";
    private static final Pattern MONTH_BEFORE = Pattern.compile("(?iU)" + MONTH_WORD + "\\s+" + CONNECTOR + "$");
    private static final Pattern MONTH_AFTER = Pattern.compile("(?iU)^(?:st|nd|rd|th|er|º|ª|\\.)?\\s+" + CONNECTOR + MONTH_WORD);
    private static final Pattern ORDINAL_AFTER = Pattern.compile("(?i)^(?:st|nd|rd|th)\\b");
    private static final Pattern YEAR = Pattern.compile("(?:19|20)\\d{2}");
    /** A year written as one: "in 2026", "since 2025", "the 2026 calendar" - not "2026 timesheets". */
    private static final Pattern YEAR_LEAD = Pattern.compile("(?i)\\b(?:in|of|since|during|for|until|by|from|to|the|year|fy)\\s+$");
    private static final Pattern WORD_AFTER = Pattern.compile("^\\s*\\p{L}");
    private static final Pattern DAY_MONTH = Pattern.compile("\\d{1,2}/\\d{1,2}");

    /**
     * Whether the number at [start, end) of text is written as part of a date - next to a month name ("Nov 2", "2
     * November", "December 2026"), as an ordinal day ("the 15th"), as a year, or as a day/month pair ("11/15") - and
     * every part of it is a day, month or year of a date the evidence states.
     */
    private static boolean calendarPart(String text, int start, int end, Evidence evidence) {
        String token = text.substring(start, end);
        String before = text.substring(Math.max(0, start - 16), start);
        String after = text.substring(end, Math.min(text.length(), end + 20));
        boolean year = YEAR.matcher(token).matches()
                && (YEAR_LEAD.matcher(before).find() || !WORD_AFTER.matcher(after).find());
        boolean position = year || DAY_MONTH.matcher(token).matches()
                || ORDINAL_AFTER.matcher(after).find()
                || MONTH_BEFORE.matcher(before).find()
                || MONTH_AFTER.matcher(after).find();
        if (!position) return false;
        for (String part : token.split("[/-]")) {
            if (!part.isEmpty() && !evidence.dateParts.contains(normalize(part))) return false;
        }
        return true;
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
    /**
     * A figure stated for one person, calculated with their own figures: from those alone (their own sum, ratio or
     * difference), or as their figure compared with another one the answer quotes - the difference between the two or,
     * as a percentage, their share of it. Never a sum with someone else's figure, and never a group figure split
     * among people (neither operand theirs).
     */
    private static boolean calculatedWithOwn(String token, List<java.math.BigDecimal> own, List<java.math.BigDecimal> quoted,
                                             boolean percent) {
        if (calculatedFromQuoted(token, own, percent)) return true;
        java.math.BigDecimal value;
        try {
            value = new java.math.BigDecimal(token.replace(',', '.')).stripTrailingZeros();
        } catch (NumberFormatException notPlain) {
            return false;
        }
        for (java.math.BigDecimal mine : own) {
            for (java.math.BigDecimal other : quoted) {
                if (percent ? calculatedFromQuoted(token, List.of(mine, other), true)
                        : mine.subtract(other).abs().compareTo(value) == 0) return true;
            }
        }
        return false;
    }

    /** A figure the user typed. */
    private static boolean echoed(String value, Evidence evidence) {
        return evidence.echoNumbers.contains(normalize(value)) || evidence.echoNumbers.contains(normalize(value.replace(',', '.')));
    }

    /** A clock time on the 24-hour clock: "17:00", "9:30". */
    private static final Pattern CLOCK = Pattern.compile("(?<![\\d:.,])([01]?\\d|2[0-3]):([0-5]\\d)(?![\\d:])");
    /** "AM" or "PM" after a time, in any of its usual spellings ("5 PM", "5pm", "5:30 p.m."). */
    private static final Pattern MERIDIEM_AFTER = Pattern.compile("\\s?([ap])\\.?\\s?m\\.?(?!\\p{L})", Pattern.CASE_INSENSITIVE);
    private static final Pattern TWELVE_HOUR = Pattern.compile("(\\d{1,2})(?::([0-5]\\d))?");

    /** Whether the number at [start, end) is a 12-hour time ("5 PM", "5:30 p.m.") of a time the cited results state. */
    private static boolean clockTime(String text, int start, int end, Evidence evidence) {
        Matcher meridiem = MERIDIEM_AFTER.matcher(text).region(end, text.length());
        if (!meridiem.lookingAt()) return false;
        Matcher clock = TWELVE_HOUR.matcher(text.substring(start, end));
        if (!clock.matches()) return false;
        int hour = Integer.parseInt(clock.group(1));
        if (hour < 1 || hour > 12) return false;
        String minute = clock.group(2) == null ? "00" : clock.group(2);
        int onDayClock = hour % 12 + ("p".equalsIgnoreCase(meridiem.group(1)) ? 12 : 0);
        return evidence.times.contains(onDayClock + ":" + minute);
    }

    /** A number of hours written as hours and minutes: "37 hours 30 minutes", "7 h 30 min", "7h30m". */
    private static final Pattern HOURS_AND_MINUTES = Pattern.compile("(?iU)(\\d{1,4})\\s*(?:h|hrs?|hours?|horas?|stunden|"
            + "heures?)\\.?\\s*(?:(?:and|y|und|et)\\s+)?(\\d{1,2})\\s*(?:m|mins?|minutes?|minutos?|minuten)\\b");

    /**
     * Whether the number at [start, end) is part of hours written as hours and minutes whose value in hours is a figure
     * the records state, one the answer works out, or a calculation from the figures it quotes (to the minute).
     */
    private static boolean inSupportedDuration(String text, int start, int end, List<java.math.BigDecimal> quoted,
                                               List<java.math.BigDecimal> addends, Set<String> workedOut, Evidence evidence) {
        for (Matcher duration = HOURS_AND_MINUTES.matcher(text); duration.find(); ) {
            if (start < duration.start() || duration.end() < end) continue;
            int minutes = Integer.parseInt(duration.group(2));
            if (minutes >= 60) return false;
            long total = Long.parseLong(duration.group(1)) * 60 + minutes;
            List<String> candidates = new ArrayList<>(evidence.numbers);
            candidates.addAll(workedOut);
            for (String figure : candidates) {
                try {
                    if (new BigDecimal(figure).multiply(BigDecimal.valueOf(60)).setScale(0, java.math.RoundingMode.HALF_UP)
                            .compareTo(BigDecimal.valueOf(total)) == 0) {
                        return true;
                    }
                } catch (NumberFormatException | ArithmeticException notAFigure) {
                    // a time, a range or a name: not an amount of hours
                }
            }
            BigDecimal hours = BigDecimal.valueOf(total).divide(BigDecimal.valueOf(60), 2, java.math.RoundingMode.HALF_UP);
            return calculatedFromQuoted(hours.stripTrailingZeros().toPlainString(), quoted, addends, false);
        }
        return false;
    }

    /** A count of days or weeks after a number: "7 days", "a 30-day period", "2 weeks", "5 business days", "3 días". */
    private static final Pattern SPAN_UNIT_AFTER = Pattern.compile("(?iU)\\s*(?:-\\s*)?(?:(?:calendar|business|working|work)\\s+)?"
            + "(?:days?|weekdays?|weeks?|d[i\u00ed]as?(?:\\s+(?:h[a\u00e1]biles|laborables|naturales))?|semanas?|"
            + "(?:arbeits|werk|kalender)?tag(?:e|en)?|wochen?|jours?(?:\\s+(?:ouvr[e\u00e9]s|ouvrables|calendaires))?|semaines?)\\b"
            // "3 days of leave", "3 d\u00edas de vacaciones": an amount of something, not the time between two dates.
            + "(?!\\s+(?:of|de)\\b)");
    private static final Pattern WEEK_UNIT = Pattern.compile("(?iU)week|semana|woche|semaine");
    private static final Pattern BUSINESS_UNIT = Pattern.compile("(?iU)business|working|work\\s|weekday|h[a\u00e1]biles|laborables"
            + "|arbeits|werk|ouvr");
    /** The sentence counts from or to today. */
    private static final Pattern RELATIVE_TO_TODAY = Pattern.compile("(?iU)\\b(?:ago|from now|from today|today|until|till|"
            + "left|remain\\w*|away|overdue|since|elapsed|waiting|pending|outstanding|old|hace|faltan|quedan|desde|hoy|"
            + "pendiente|esperando|vor|noch|seit|heute|bis|wartet|offen|il y a|reste\\w*|depuis|aujourd|attente|attend)");

    /**
     * Whether the number before {@code end} is followed by a unit of days or weeks and equals the time between two
     * dates the sentence writes that the evidence supports - or between one of them and today, when the sentence counts
     * from or to today. Both the difference and the count of days inclusive of both ends are accepted ("30 days from
     * 2026-11-01 to 2026-11-30"); business days count Monday to Friday.
     */
    private static boolean dateSpan(String value, String text, int end, String sentence, Evidence evidence) {
        if (value.isEmpty() || value.length() > 4 || !value.chars().allMatch(Character::isDigit)) return false;
        Matcher unit = SPAN_UNIT_AFTER.matcher(text).region(end, text.length());
        if (!unit.lookingAt()) return false;
        long count = Long.parseLong(value);
        boolean weeks = WEEK_UNIT.matcher(unit.group()).find();
        boolean business = BUSINESS_UNIT.matcher(unit.group()).find();
        List<LocalDate> operands = new ArrayList<>();
        for (Set<LocalDate> readings : dateTokens(sentence)) {
            for (LocalDate date : readings) {
                if ((evidence.dates.contains(date) || evidence.echoDates.contains(date)) && !operands.contains(date)) operands.add(date);
            }
        }
        if (evidence.today != null && !operands.contains(evidence.today) && RELATIVE_TO_TODAY.matcher(sentence).find()) {
            operands.add(evidence.today);
        }
        for (int i = 0; i < operands.size(); i++) {
            for (int j = i + 1; j < operands.size(); j++) {
                LocalDate from = operands.get(i).isBefore(operands.get(j)) ? operands.get(i) : operands.get(j);
                LocalDate to = from == operands.get(i) ? operands.get(j) : operands.get(i);
                long days = java.time.temporal.ChronoUnit.DAYS.between(from, to);
                if (business) {
                    long weekdays = 0;
                    for (LocalDate day = from.plusDays(1); !day.isAfter(to); day = day.plusDays(1)) {
                        if (day.getDayOfWeek().getValue() <= 5) weekdays++;
                    }
                    if (count == weekdays || from.getDayOfWeek().getValue() <= 5 && count == weekdays + 1) return true;
                } else if (weeks) {
                    if (count * 7 == days || count * 7 == days + 1) return true;
                } else if (count == days || count == days + 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What stands before the whole in "9 of your 12", "9 out of 12", "9 de 12", "9 von 12", "9 sur 12". */
    private static final Pattern PART_OF = Pattern.compile("(?iU)\\d+(?:[.,]\\d+)?\\s*\\p{L}{0,12}\\s*(?:out\\s+of|of|de|von|sur|des)\\s+"
            + "(?:(?:the|your|all|their|his|her|its|my|our|these|those|los|las|tus|sus|mis|den|der|die|deinen|ihren|meinen|"
            + "vos|tes|ses|mes|les)\\s+)?$");

    private static boolean calculatedFromQuoted(String token, List<java.math.BigDecimal> quoted, boolean percent) {
        return calculatedFromQuoted(token, quoted, quoted, percent);
    }

    /** As above, with the figures a total may add: {@code addends} (see Evidence#notAddable). */
    private static boolean calculatedFromQuoted(String token, List<java.math.BigDecimal> quoted,
                                                List<java.math.BigDecimal> addends, boolean percent) {
        java.math.BigDecimal value;
        try {
            value = new java.math.BigDecimal(token.replace(',', '.')).stripTrailingZeros();
        } catch (NumberFormatException notPlain) {
            return false;
        }
        if (quoted.size() < 2) return false;
        if (!percent && sumOfQuoted(value, addends)) return true;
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
                // A percentage change from one figure to another: up from the smaller ("25% more") or down from the
                // larger ("20% fewer").
                if (percent && a.compareTo(b) > 0) {
                    for (java.math.BigDecimal base : List.of(a, b)) {
                        double change = (a.doubleValue() - b.doubleValue()) / base.doubleValue() * 100;
                        if (Math.abs(change - target) <= near && java.math.BigDecimal.valueOf(change)
                                .setScale(decimals, java.math.RoundingMode.HALF_UP).compareTo(written) == 0) {
                            return true;
                        }
                    }
                }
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

    /** The addends with the quoted figures that a summary states as hours not counted. */
    private static List<java.math.BigDecimal> withStatedUncounted(List<java.math.BigDecimal> addends,
                                                                 List<java.math.BigDecimal> quoted, Evidence evidence) {
        List<java.math.BigDecimal> all = new ArrayList<>(addends);
        for (java.math.BigDecimal figure : quoted) {
            if (evidence.statedUncounted.contains(normalize(figure.toPlainString())) && !all.contains(figure)) all.add(figure);
        }
        return all;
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

    /** A summary line of hours that Hours Overview does not count, in the timesheet tools' own words. */
    private static final Pattern UNCOUNTED_SUMMARY = Pattern.compile("never counts rejected hours|\\bNot counted: ");
    /** An hours figure ("40 h", "35.5 h"). */
    private static final Pattern HOURS_FIGURE = Pattern.compile("(?<![\\d.])(\\d+(?:\\.\\d+)?) h\\b");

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
    /** A sentence ends after . ! ? or a line break - but not between a day written "8." and its month ("8. November"). */
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?。])(?:(?<!(?<![\\d.])\\d{1,2}\\.)\\s+"
            + "|\\s++(?!(?iU:" + WaviAnswerVerifier.MONTH_WORD + ")))|\\n+");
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

    /** A policy excerpt's citation marker ([S1]): a reference, never a figure. */
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[S\\d{1,3}\\]");

    private static String stripMarkers(String text) {
        return CITATION_MARKER.matcher(PLACEHOLDER.matcher(HANDLE_TEXT.matcher(text).replaceAll(" ")).replaceAll(" "))
                .replaceAll(" ");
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
        // The same finding made twice counts as settled when one of them is.
        java.util.Map<Problem, Problem> once = new java.util.LinkedHashMap<>();
        for (Problem problem : problems) once.merge(problem, problem, (first, second) -> first.settled() ? first : second);
        return new ArrayList<>(once.values());
    }

    /** Kinds only, for logs (never the text). */
    static String kinds(List<Problem> problems) {
        java.util.Map<Kind, Integer> counts = new java.util.EnumMap<>(Kind.class);
        for (Problem problem : problems) counts.merge(problem.kind(), 1, Integer::sum);
        return counts.entrySet().stream().map(entry -> entry.getKey() + ":" + entry.getValue())
                .collect(java.util.stream.Collectors.joining(","));
    }
}
