package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hours Waypoint's Timesheets page shows in Hours Overview for a range of dates, computed with the SAME rule the
 * page uses ({@code consolidatePeriodEntries} in TimesheetsPage.jsx):
 * <ul>
 *   <li>every submission or resubmission is a separate record; records are ordered by updatedAt, else submittedAt,
 *       else createdAt (oldest first);</li>
 *   <li>for each work date, the entry of the LATEST record that has one decides the day;</li>
 *   <li>if that latest entry belongs to a REJECTED record, the day falls back to the most recent APPROVED entry
 *       for that date (an approved zero counts as zero), otherwise it counts 0;</li>
 *   <li>a SUBMITTED, APPROVED or DRAFT latest entry counts as entered;</li>
 *   <li>the total is the sum of the per-day values, and worked days are the days with more than 0 hours.</li>
 *   <li>the hours count whatever the entry's type (work, leave, holiday, comp off, non-working day): the page adds
 *       {@code hoursWorked} of every entry, so a day's type is told beside the total, never left out of it.</li>
 * </ul>
 * So overlapping submissions are never added twice. Pure: callers pass only records they are authorized to see.
 */
final class TimesheetEffectiveHours {

    private TimesheetEffectiveHours() {
    }

    /**
     * One date's effective hours and the record status they come from (null status = no hours), and the type of the
     * entry that decides the date (null when none does: no entry, or a rejection with no approved entry to fall back to).
     */
    record Day(LocalDate date, BigDecimal hours, TimesheetStatus status, boolean fallbackFromRejected,
               int submissionsWithEntry, TimesheetEntryType entryType) {
    }

    /** The hours and dates of one entry type in a range. */
    record TypeShare(BigDecimal hours, List<LocalDate> dates) {
    }

    /** The effective days of a range, with totals by the status the hours come from. */
    record Result(LocalDate from, LocalDate to, List<Day> days, BigDecimal total, int workedDays,
                  Map<TimesheetStatus, BigDecimal> byStatus, int overlappingDays) {

        BigDecimal hoursOn(LocalDate date) {
            return days.stream().filter(day -> day.date().equals(date)).findFirst().map(Day::hours).orElse(BigDecimal.ZERO);
        }

        Day day(LocalDate date) {
            return days.stream().filter(day -> day.date().equals(date)).findFirst().orElse(null);
        }

        /**
         * The days by the type of the entry that decides them, with their hours, in the page's type order: a Work day
         * when it has hours, a leave, comp-off, holiday or non-working day whatever its hours (a day marked so with 0 h
         * is still that kind of day). Only days whose hours come from {@code onlyStatus}, when one is given.
         */
        Map<TimesheetEntryType, TypeShare> byType(TimesheetStatus onlyStatus) {
            Map<TimesheetEntryType, BigDecimal> hours = new java.util.EnumMap<>(TimesheetEntryType.class);
            Map<TimesheetEntryType, List<LocalDate>> dates = new java.util.EnumMap<>(TimesheetEntryType.class);
            for (Day day : days) {
                if (day.entryType() == null || (onlyStatus != null && day.status() != onlyStatus)) continue;
                if (day.entryType() == TimesheetEntryType.WORK && day.hours().signum() <= 0) continue;
                hours.merge(day.entryType(), day.hours(), BigDecimal::add);
                dates.computeIfAbsent(day.entryType(), ignored -> new ArrayList<>()).add(day.date());
            }
            Map<TimesheetEntryType, TypeShare> shares = new LinkedHashMap<>();
            hours.forEach((type, value) -> shares.put(type, new TypeShare(value, List.copyOf(dates.get(type)))));
            return shares;
        }

        /** Days with more than 0 hours (the page's "worked days"), only those whose hours come from {@code onlyStatus}. */
        int daysWithHours(TimesheetStatus onlyStatus) {
            return (int) days.stream().filter(day -> day.hours().signum() > 0
                    && (onlyStatus == null || day.status() == onlyStatus)).count();
        }
    }

    private static LocalDateTime orderKey(TimesheetResponse record) {
        return record.updatedAt() != null ? record.updatedAt() : record.submittedAt() != null ? record.submittedAt()
                : record.createdAt();
    }

    /** View Hours excludes drafts, while other consumers may explicitly include them. */
    static Result computeViewHours(List<TimesheetResponse> records, LocalDate from, LocalDate to) {
        return compute(records == null ? null : records.stream()
                .filter(record -> record != null && record.status() != TimesheetStatus.DRAFT).toList(), from, to);
    }

    static Result compute(List<TimesheetResponse> records, LocalDate from, LocalDate to) {
        List<Day> days = new ArrayList<>();
        Map<TimesheetStatus, BigDecimal> byStatus = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        int worked = 0;
        int overlapping = 0;
        for (Decided decided : decide(records, from, to)) {
            if (decided.submissionsWithEntry() > 1) overlapping++;
            days.add(new Day(decided.date(), decided.hours(), decided.status(), decided.fallbackFromRejected(),
                    decided.submissionsWithEntry(), decided.entryType()));
            total = total.add(decided.hours());
            if (decided.hours().signum() > 0) {
                worked++;
                byStatus.merge(decided.status(), decided.hours(), BigDecimal::add);
            }
        }
        return new Result(from, to, List.copyOf(days), total, worked, byStatus, overlapping);
    }

    /**
     * How many of the range's Hours Overview hours each record supplies: for every day, the record whose entry decides
     * it by the rule above (the latest one, or the approved one a rejection falls back to). Drafts are excluded, as in
     * the view, and supply 0. The parts add up to the Hours Overview total exactly. Keyed by the caller's own records.
     */
    static Map<TimesheetResponse, BigDecimal> viewContributions(List<TimesheetResponse> records, LocalDate from, LocalDate to) {
        Map<TimesheetResponse, BigDecimal> counted = new java.util.IdentityHashMap<>();
        List<TimesheetResponse> view = records == null ? List.of() : records.stream()
                .filter(record -> record != null && record.status() != TimesheetStatus.DRAFT).toList();
        for (TimesheetResponse record : records == null ? List.<TimesheetResponse>of() : records) {
            if (record != null) counted.put(record, BigDecimal.ZERO);
        }
        for (Decided decided : decide(view, from, to)) {
            if (decided.source() != null && decided.hours().signum() > 0) {
                counted.merge(decided.source(), decided.hours(), BigDecimal::add);
            }
        }
        return counted;
    }

    /** One day as the rule decides it, with the record its hours come from (null when it counts none). */
    private record Decided(LocalDate date, BigDecimal hours, TimesheetStatus status, boolean fallbackFromRejected,
                           int submissionsWithEntry, TimesheetResponse source, TimesheetEntryType entryType) {
    }

    /** An entry, its type as the page reads it: no type is Work ({@code normalizeEntryType} in TimesheetsPage.jsx). */
    private record Entered(BigDecimal hours, TimesheetStatus status, TimesheetResponse record, TimesheetEntryType entryType) {
    }

    private static List<Decided> decide(List<TimesheetResponse> records, LocalDate from, LocalDate to) {
        List<TimesheetResponse> chronological = (records == null ? List.<TimesheetResponse>of() : records).stream()
                .filter(record -> record != null && record.entries() != null)
                .sorted(Comparator.comparing(TimesheetEffectiveHours::orderKey, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
        Map<LocalDate, List<Entered>> byDate = new LinkedHashMap<>();
        for (TimesheetResponse record : chronological) {
            for (TimesheetEntryResponse entry : record.entries()) {
                if (entry == null || entry.workDate() == null || entry.workDate().isBefore(from) || entry.workDate().isAfter(to)) continue;
                BigDecimal hours = entry.hoursWorked() == null ? BigDecimal.ZERO : entry.hoursWorked();
                byDate.computeIfAbsent(entry.workDate(), ignored -> new ArrayList<>())
                        .add(new Entered(hours, record.status(), record,
                                entry.entryType() == null ? TimesheetEntryType.WORK : entry.entryType()));
            }
        }
        List<Decided> days = new ArrayList<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            List<Entered> history = byDate.getOrDefault(date, List.of());
            if (history.isEmpty()) {
                days.add(new Decided(date, BigDecimal.ZERO, null, false, 0, null, null));
                continue;
            }
            Entered latest = history.getLast();
            if (latest.status() != TimesheetStatus.REJECTED) {
                days.add(new Decided(date, latest.hours(), latest.status(), false, history.size(), latest.record(),
                        latest.entryType()));
                continue;
            }
            Entered approved = null;
            for (int index = history.size() - 1; index >= 0; index--) {
                Entered item = history.get(index);
                if (item.status() == TimesheetStatus.APPROVED) {
                    approved = item;
                    break;
                }
            }
            days.add(approved == null
                    ? new Decided(date, BigDecimal.ZERO, TimesheetStatus.REJECTED, false, history.size(), null, null)
                    : new Decided(date, approved.hours(), TimesheetStatus.APPROVED, true, history.size(), approved.record(),
                            approved.entryType()));
        }
        return days;
    }
}
