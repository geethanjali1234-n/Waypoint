package com.waypoint.service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The last scrub of text on its way to an external provider (tool results and replayed history). Classification
 * ({@link WaviExternalDisclosure}) decides WHICH results may go; this removes what no answer needs from those that do:
 * e-mail addresses, phone numbers, employee-ID-shaped codes, database ids, links and secrets. It works on the shapes
 * of the data (characters), not on the wording of any question, so it cannot decide what a question means.
 */
final class WaviDataMinimizer {

    static final String EMAIL = "[email removed]";
    static final String PHONE = "[phone removed]";
    static final String IDENTIFIER = "[id removed]";
    static final String LINK = "[link removed]";

    private static final char MARK = '\u0001';

    private static final Pattern EMAIL_ADDRESS = Pattern.compile("[\\w.+%-]+@[\\w-]+(?:\\.[\\w-]+)+");
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    private static final Pattern DATABASE_ID = Pattern.compile(
            "\\b[0-9a-fA-F]{24}\\b|\\b[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}\\b");
    /** Letters, a hyphen and digits, like WPT-1001: how employee codes are written. */
    private static final Pattern CODE = Pattern.compile("\\b([A-Z]{2,6})-\\d{2,}\\b");
    /**
     * Public form and standard series written in the same shape (DS-2019, ETA-9089, SS-5, AR-11, SF-50, ISO-9001):
     * names of documents, not identifiers of anyone, so they stay readable. Single-letter series (I-983, I-9, W-2, H-1B)
     * never match the code shape at all.
     */
    private static final java.util.Set<String> PUBLIC_SERIES = java.util.Set.of(
            "DS", "ETA", "SS", "AR", "CBP", "DD", "OF", "SF", "WH", "ISO", "COVID");
    /** Nine digits as 3-2-4: how Social Security and taxpayer identification numbers are written. */
    private static final Pattern NATIONAL_ID = Pattern.compile("(?<![\\w-])\\d{3}-\\d{2}-\\d{4}(?![\\w-])");
    /**
     * One to three capital letters followed by at least eight digits: how case and record numbers are written (USCIS
     * receipt numbers, A-numbers, SEVIS IDs). Form numbers are far shorter (I-983, Form 8843).
     */
    private static final Pattern CASE_NUMBER = Pattern.compile("\\b[A-Z]{1,3}\\d{8,}\\b");

    /**
     * Public form, visa and period designators by shape: one letter with a short number (I-140, W-9, O-1, L-1A, H-1B,
     * I983), a public series (DS-2019, ETA-9089, SS-5, ISO-9001), a tax form with a suffix (1099-NEC) or a fiscal period
     * (FY2026, Q4). Employee IDs never take these shapes (an organization code has at least two letters and is not a
     * public series), so every sanitizer keeps them as words.
     */
    private static final Pattern PUBLIC_DESIGNATOR = Pattern.compile("(?i)(?:[A-Z]-?\\d{1,4}[A-Z]?"
            + "|(?:" + "DS|ETA|SS|AR|CBP|DD|OF|SF|WH|ISO|COVID" + ")-\\d{1,5}[A-Z]?|\\d{3,4}-[A-Z]{2,4}"
            + "|(?:FY|CY)\\d{2,4}|Q[1-4](?:-?\\d{2,4})?)");

    static boolean publicDesignator(String token) {
        return token != null && PUBLIC_DESIGNATOR.matcher(token).matches();
    }

    /** Whether a code-shaped match identifies someone, rather than naming a public form or standard. */
    private static boolean identifierCode(Matcher code) {
        return !PUBLIC_SERIES.contains(code.group(1));
    }

    private static boolean anyIdentifierCode(String text) {
        for (Matcher code = CODE.matcher(text); code.find(); ) if (identifierCode(code)) return true;
        return false;
    }

    private static String replaceIdentifierCodes(String text, java.util.function.Function<String, String> token) {
        Matcher matcher = CODE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(identifierCode(matcher) ? token.apply(matcher.group())
                    : matcher.group()));
        }
        matcher.appendTail(out);
        return out.toString();
    }
    private static final Pattern PHONE_CANDIDATE = Pattern.compile("(?<![\\w])\\+?\\(?\\d[\\d ().-]{7,}\\d(?![\\w])");
    /** Dates and times are answer content, and look like numbers with separators. */
    private static final Pattern DATE_TIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}(?::\\d{2})?)?"
            // A date typed day or month first ("12-01-2026 - 12-15-2026"), standing alone: never the tail of a longer number.
            + "|(?<![\\w+().-])(?:(?<![\\d)] )|(?<=[-.](?:19|20)\\d{2} ))(?:0?[1-9]|[12]\\d|3[01])([-.])(?:0?[1-9]|[12]\\d|3[01])\\1(?:19|20)\\d{2}(?![\\w-]|\\.\\d| ?\\d+\\b(?![-.]\\d))");
    private static final Pattern SECRET = Pattern.compile("(?i)\\b(password|passcode|otp|token|secret|api[-_ ]?key)\\b\\s*[:=]?\\s*\\S+");

    private WaviDataMinimizer() {
    }

    /** A long mixed letter-and-digit token: how opaque ids, keyed digests and keys look. */
    private static final Pattern OPAQUE_TOKEN = Pattern.compile("(?<![\\w-])(?=[A-Za-z0-9_-]*\\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{20,}(?![\\w-])");

    /**
     * The first sensitive SHAPE found in text that is about to leave Waypoint, or null. This is the detector the
     * outbound guard runs over the finished request, independent of the scrubbing that was meant to prevent it:
     * if anything above it is ever changed to forget a field, the request is not sent.
     */
    static String sensitiveShape(String text) {
        if (text == null || text.isEmpty()) return null;
        if (text.indexOf(PRIVATE_OPEN) >= 0 || text.indexOf(PRIVATE_CLOSE) >= 0) return "PRIVATE_VALUE";
        if (EMAIL_ADDRESS.matcher(text).find()) return "EMAIL";
        if (URL.matcher(text).find()) return "LINK";
        if (DATABASE_ID.matcher(text).find()) return "DATABASE_ID";
        if (anyIdentifierCode(text)) return "EMPLOYEE_CODE";
        if (NATIONAL_ID.matcher(text).find()) return "NATIONAL_ID";
        if (CASE_NUMBER.matcher(text).find()) return "CASE_NUMBER";
        if (OPAQUE_TOKEN.matcher(text).find()) return "OPAQUE_TOKEN";
        String withoutDates = DATE_TIME.matcher(text).replaceAll(" ");
        Matcher phones = PHONE_CANDIDATE.matcher(withoutDates);
        while (phones.find()) {
            String candidate = phones.group();
            long digits = candidate.chars().filter(Character::isDigit).count();
            if (candidate.startsWith("+") || digits >= 10) return "PHONE";
        }
        return null;
    }

    /** A value Waypoint fills into the answer after the model has written it: [[V1]], [[V2]], ... */
    static final Pattern VALUE_PLACEHOLDER = Pattern.compile("\\[\\[V\\d{1,4}\\]\\]");

    /**
     * Marks a value a record tool knows to be private (an identifier, a contact detail, a requested profile value)
     * whatever its shape: {@link #withValuePlaceholders} always replaces it with a placeholder, {@link #minimize} removes
     * it if it ever got that far, and {@link #sensitiveShape} reports it, so a marked value can never be sent.
     */
    static final char PRIVATE_OPEN = '\u0002';
    static final char PRIVATE_CLOSE = '\u0003';
    private static final Pattern PRIVATE_VALUE = Pattern.compile(PRIVATE_OPEN + "([^" + PRIVATE_OPEN + PRIVATE_CLOSE + "]*)"
            + PRIVATE_CLOSE);

    static String privateValue(Object value) {
        String text = value == null ? null : String.valueOf(value).strip();
        if (text == null || text.isEmpty()) return null;
        return PRIVATE_OPEN + text.replace(String.valueOf(PRIVATE_OPEN), "").replace(String.valueOf(PRIVATE_CLOSE), "")
                + PRIVATE_CLOSE;
    }

    /** Remembered values shorter than this are not re-marked (a short value could be an ordinary figure or word). */
    static final int MIN_REMEMBERED_VALUE = 4;

    /**
     * Marks every occurrence of the given values (longest first, whole words only) as private, outside spans that are
     * already marked: values Waypoint filled into earlier answers, so replayed history repeats them only as placeholders.
     */
    static String markValues(String text, java.util.Collection<String> values) {
        if (text == null || text.isEmpty() || values == null || values.isEmpty()) return text;
        List<String> ordered = values.stream().filter(java.util.Objects::nonNull).map(String::strip)
                .filter(value -> value.length() >= MIN_REMEMBERED_VALUE).distinct()
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList();
        if (ordered.isEmpty()) return text;
        Pattern any = Pattern.compile(String.join("|", ordered.stream()
                .map(value -> "(?<![\\p{L}\\p{N}])" + Pattern.quote(value) + "(?![\\p{L}\\p{N}])").toList()));
        StringBuilder out = new StringBuilder();
        Matcher marked = PRIVATE_VALUE.matcher(text);
        int cursor = 0;
        while (marked.find()) {
            out.append(markEach(any, text.substring(cursor, marked.start()))).append(marked.group());
            cursor = marked.end();
        }
        return out.append(markEach(any, text.substring(cursor))).toString();
    }

    private static String markEach(Pattern any, String segment) {
        return any.matcher(segment).replaceAll(match -> Matcher.quoteReplacement(privateValue(match.group())));
    }

    /** The text as the user may see it: private-value markers removed, values kept; person references as their names. */
    static String unmark(String text) {
        if (text == null) return null;
        String named = PERSON.matcher(text).replaceAll(match -> Matcher.quoteReplacement(match.group(2)));
        return PRIVATE_VALUE.matcher(named).replaceAll(match -> Matcher.quoteReplacement(match.group(1)));
    }

    /**
     * A person on a record, by the account the service record names: who the record belongs to (or who acts on it) is
     * carried as that account id, never inferred from the name. The user sees the name ({@link #unmark}); the agent
     * resolves the account against the user's current scope ({@link #resolvePeople}): the user themselves, a handle for
     * someone they may see, or no one. The id itself never reaches the model ({@link #minimize}).
     */
    static final char PERSON_OPEN = '\u0004';
    static final char PERSON_SEPARATOR = '\u001F';
    static final char PERSON_CLOSE = '\u0005';
    private static final Pattern PERSON = Pattern.compile(PERSON_OPEN + "([^" + PERSON_OPEN + PERSON_SEPARATOR + PERSON_CLOSE
            + "]*)" + PERSON_SEPARATOR + "([^" + PERSON_OPEN + PERSON_SEPARATOR + PERSON_CLOSE + "]*)" + PERSON_CLOSE);

    /** A person reference for {@code userId}, shown as {@code name}; just the name when the record names no account. */
    static String person(String userId, String name) {
        String shown = name == null ? "" : strip(name.strip());
        if (userId == null || userId.isBlank()) return shown;
        return PERSON_OPEN + strip(userId.strip()) + PERSON_SEPARATOR + shown + PERSON_CLOSE;
    }

    private static String strip(String text) {
        return text.replace(String.valueOf(PERSON_OPEN), "").replace(String.valueOf(PERSON_SEPARATOR), "")
                .replace(String.valueOf(PERSON_CLOSE), "").replace(String.valueOf(PRIVATE_OPEN), "")
                .replace(String.valueOf(PRIVATE_CLOSE), "");
    }

    /** The text with each person reference shown as its name (private-value markers left as they are). */
    static String named(String text) {
        return resolvePeople(text, (userId, name) -> name);
    }

    /** Each person reference replaced by what {@code resolve} gives for its (account id, name). */
    static String resolvePeople(String text, java.util.function.BiFunction<String, String, String> resolve) {
        if (text == null || text.indexOf(PERSON_OPEN) < 0) return text;
        return PERSON.matcher(text).replaceAll(match -> Matcher.quoteReplacement(resolve.apply(match.group(1), match.group(2))));
    }

    /**
     * Replaces each e-mail address, phone number and employee-ID-shaped code with a placeholder ([[V1]], ...) that the
     * model may place in its sentence; {@code vault} keeps placeholder -> value and the same value always gets the same
     * placeholder. The values never leave Waypoint: {@link #fillValuePlaceholders} puts them back into the answer.
     */
    static String withValuePlaceholders(String text, java.util.Map<String, String> vault) {
        return withValuePlaceholders(text, vault, (context, value) -> {
            for (java.util.Map.Entry<String, String> entry : vault.entrySet()) {
                if (entry.getValue().equals(value)) return entry.getKey();
            }
            return "[[V" + (vault.size() + 1) + "]]";
        });
    }

    /**
     * As above, with the reference issued by {@code issue(context, value)}: the context is the record line's subject
     * and the field label in front of a marked value ("- Name | work email VALUE" gives "Name" and "work email"), so a
     * conversation-wide issuer can give one (subject, field, value) the same reference in every turn and never give it
     * to anything else. {@code vault} receives placeholder -> value for every reference used in THIS text.
     */
    static String withValuePlaceholders(String text, java.util.Map<String, String> vault,
                                        java.util.function.BiFunction<String, String, String> issue) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        java.util.function.BiFunction<String, String, String> placed = (context, value) -> {
            String placeholder = issue.apply(context, value);
            vault.put(placeholder, value);
            return placeholder;
        };
        java.util.function.Function<String, String> token = value -> placed.apply("", value);
        // Values a record tool marked as private, whatever they look like, first.
        Matcher marked = PRIVATE_VALUE.matcher(text);
        StringBuilder unmarked = new StringBuilder();
        while (marked.find()) {
            marked.appendReplacement(unmarked, Matcher.quoteReplacement(
                    placed.apply(valueContext(text, marked.start()), marked.group(1))));
        }
        marked.appendTail(unmarked);
        String result = replaceEach(EMAIL_ADDRESS, unmarked.toString(), token);
        result = replaceIdentifierCodes(result, token);
        result = replaceEach(NATIONAL_ID, result, token);
        result = replaceEach(CASE_NUMBER, result, token);
        // Dates and times are answer content: set them aside so they are never read as phone numbers.
        List<String> kept = new ArrayList<>();
        Matcher dates = DATE_TIME.matcher(result);
        StringBuilder withoutDates = new StringBuilder();
        while (dates.find()) {
            kept.add(dates.group());
            dates.appendReplacement(withoutDates, Matcher.quoteReplacement(MARK + String.valueOf(kept.size() - 1) + MARK));
        }
        dates.appendTail(withoutDates);
        Matcher phones = PHONE_CANDIDATE.matcher(withoutDates);
        StringBuilder out = new StringBuilder();
        while (phones.find()) {
            String candidate = phones.group();
            long digits = candidate.chars().filter(Character::isDigit).count();
            boolean phone = (candidate.startsWith("+") || digits >= 10) && candidate.indexOf(MARK) < 0;
            phones.appendReplacement(out, Matcher.quoteReplacement(phone ? token.apply(candidate) : candidate));
        }
        phones.appendTail(out);
        String restored = out.toString();
        for (int index = 0; index < kept.size(); index++) {
            restored = restored.replace(MARK + String.valueOf(index) + MARK, kept.get(index));
        }
        return restored;
    }

    /**
     * Where a marked value sits: the subject of its record line (the text after "- " up to the first " |", " (" or
     * ":"), and its field label (the words between the previous "|" and the value). Server-side only, a key.
     */
    static String valueContext(String text, int at) {
        int lineStart = at == 0 ? 0 : text.lastIndexOf('\n', at - 1) + 1;
        int lineEnd = text.indexOf('\n', at);
        String line = unmark(text.substring(lineStart, lineEnd < 0 ? text.length() : lineEnd)).stripLeading();
        String before = unmark(text.substring(lineStart, at));
        String subject = "";
        if (line.startsWith("- ")) {
            String rest = line.substring(2);
            int end = rest.length();
            for (String stop : List.of(" |", " (", ":")) {
                int found = rest.indexOf(stop);
                if (found >= 0 && found < end) end = found;
            }
            subject = rest.substring(0, end).strip().toLowerCase(java.util.Locale.ROOT);
        }
        int bar = before.lastIndexOf('|');
        String label = (bar >= 0 ? before.substring(bar + 1) : before).strip().toLowerCase(java.util.Locale.ROOT);
        return subject + " / " + label;
    }

    /** Puts the values back: each placeholder the vault issued becomes its value; anything else is left as written. */
    static String fillValuePlaceholders(String text, java.util.Map<String, String> vault) {
        if (text == null || vault.isEmpty()) return text;
        Matcher matcher = VALUE_PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = vault.get(matcher.group());
            matcher.appendReplacement(out, Matcher.quoteReplacement(value == null ? matcher.group() : value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String replaceEach(Pattern pattern, String text, java.util.function.Function<String, String> token) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) matcher.appendReplacement(out, Matcher.quoteReplacement(token.apply(matcher.group())));
        matcher.appendTail(out);
        return out.toString();
    }

    static String minimize(String text) {
        if (text == null || text.isEmpty()) return "";
        // A person reference that was not resolved to "you" or a handle is no one the model may be told about: its
        // account id never leaves, and neither does the name.
        String result = PERSON.matcher(text).replaceAll(Matcher.quoteReplacement(WaviPersonHandles.OUTSIDER));
        result = result.replace(String.valueOf(PERSON_OPEN), "").replace(String.valueOf(PERSON_SEPARATOR), "")
                .replace(String.valueOf(PERSON_CLOSE), "");
        // A private value that did not become a placeholder is removed entirely, never sent.
        result = PRIVATE_VALUE.matcher(result).replaceAll(Matcher.quoteReplacement(IDENTIFIER));
        result = result.replace(String.valueOf(PRIVATE_OPEN), "").replace(String.valueOf(PRIVATE_CLOSE), "");
        result = EMAIL_ADDRESS.matcher(result).replaceAll(EMAIL);
        result = URL.matcher(result).replaceAll(LINK);
        result = DATABASE_ID.matcher(result).replaceAll(IDENTIFIER);
        result = replaceIdentifierCodes(result, code -> IDENTIFIER);
        result = NATIONAL_ID.matcher(result).replaceAll(IDENTIFIER);
        result = CASE_NUMBER.matcher(result).replaceAll(IDENTIFIER);
        // sensitiveShape refuses a request holding an opaque token; removing it here, like every other shape it checks,
        // keeps one such token (a reference code, a pasted key) from declining the whole question.
        result = OPAQUE_TOKEN.matcher(result).replaceAll(IDENTIFIER);
        result = SECRET.matcher(result).replaceAll("$1 [removed]");
        // Set dates and times aside, scrub phone numbers, put them back.
        List<String> kept = new ArrayList<>();
        Matcher dates = DATE_TIME.matcher(result);
        StringBuilder withoutDates = new StringBuilder();
        while (dates.find()) {
            kept.add(dates.group());
            dates.appendReplacement(withoutDates, Matcher.quoteReplacement(MARK + String.valueOf(kept.size() - 1) + MARK));
        }
        dates.appendTail(withoutDates);
        Matcher phones = PHONE_CANDIDATE.matcher(withoutDates);
        StringBuilder out = new StringBuilder();
        while (phones.find()) {
            String candidate = phones.group();
            long digits = candidate.chars().filter(Character::isDigit).count();
            boolean phone = (candidate.startsWith("+") || digits >= 10) && candidate.indexOf(MARK) < 0;
            phones.appendReplacement(out, Matcher.quoteReplacement(phone ? PHONE : candidate));
        }
        phones.appendTail(out);
        String restored = out.toString();
        for (int index = 0; index < kept.size(); index++) {
            restored = restored.replace(MARK + String.valueOf(index) + MARK, kept.get(index));
        }
        return restored;
    }
}
