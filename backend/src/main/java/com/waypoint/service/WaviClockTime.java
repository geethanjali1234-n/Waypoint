package com.waypoint.service;

import java.util.Locale;

/**
 * Clock times in a message ("4:03 PM", "16:03:00", "4pm"), read character by character - temporal parsing, not a
 * phrase pattern. Used so a time of day is never mistaken for a name ("PM") and so a question that compares times
 * within a day is recognised as needing time-of-day precision.
 */
final class WaviClockTime {

    private WaviClockTime() {
    }

    /** The first clock time in the message as typed (with its AM/PM marker), or null. */
    static String find(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] tokens = raw.strip().split("\\s+");
        for (int index = 0; index < tokens.length; index++) {
            String token = trim(tokens[index]);
            String next = index + 1 < tokens.length ? trim(tokens[index + 1]) : "";
            boolean marked = isMeridiem(next);
            if (isClock(token) || (marked && isHour(token))) return marked ? token + " " + next : token;
        }
        return null;
    }

    /** Whether tokens[index] is the AM/PM of a clock time ("4:03 PM"), so it is part of a time, never a name. */
    static boolean isMarker(String[] tokens, int index) {
        if (tokens == null || index <= 0 || index >= tokens.length || !isMeridiem(trim(tokens[index]))) return false;
        String previous = trim(tokens[index - 1]);
        return isClock(previous) || isHour(previous);
    }

    /** "4:03", "16:03:00", "4:03pm", "4pm": hours and minutes (and seconds) with an optional AM/PM suffix. */
    static boolean isClock(String token) {
        String value = trim(token).toLowerCase(Locale.ROOT);
        String body = stripMeridiem(value);
        if (!body.equals(value) && isHour(body)) return true;
        String[] parts = body.split(":", -1);
        if (parts.length < 2 || parts.length > 3) return false;
        if (!number(parts[0], 1, 2, 0, 23)) return false;
        for (int part = 1; part < parts.length; part++) {
            if (!number(parts[part], 2, 2, 0, 59)) return false;
        }
        return true;
    }

    private static boolean isHour(String token) {
        return number(trim(token), 1, 2, 1, 12);
    }

    private static boolean isMeridiem(String token) {
        String letters = token.toLowerCase(Locale.ROOT).replace(".", "");
        return letters.equals("am") || letters.equals("pm");
    }

    private static String stripMeridiem(String value) {
        String compact = value.replace(".", "");
        if (compact.endsWith("am") || compact.endsWith("pm")) return compact.substring(0, compact.length() - 2);
        return value;
    }

    private static boolean number(String text, int minDigits, int maxDigits, int min, int max) {
        if (text.length() < minDigits || text.length() > maxDigits) return false;
        for (int i = 0; i < text.length(); i++) if (!Character.isDigit(text.charAt(i))) return false;
        int value = Integer.parseInt(text);
        return value >= min && value <= max;
    }

    /** The token without surrounding punctuation ("PM." -> "PM", "16:03:00?" -> "16:03:00"). */
    private static String trim(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && !Character.isLetterOrDigit(token.charAt(start))) start++;
        while (end > start && !Character.isLetterOrDigit(token.charAt(end - 1))) end--;
        return token.substring(start, end);
    }
}
