package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE: the arithmetic and names a correct answer to an everyday question writes are supported, while an invented or
 * miscalculated figure is still refused. Evidence is built the way the agent loop builds it: the user's words, today,
 * the calendar facts the model was given, and the cited result.
 */
class WaviEverydayCalculationsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 3);
    private static final String PAYROLL = "Result R1 - status FOUND\nDecember 2026 payroll: covers work done in November 2026; "
            + "cutoff Thu Dec 10, 2026.";
    private static final String SUBMITTED = "Result R1 - status FOUND\n- you - Mon Nov 23, 2026 to Sun Nov 29, 2026, SUBMITTED, "
            + "submitted Mon Nov 30, 2026 at 17:00 (40 hours)";
    private static final String HOURS = "Result R1 - status FOUND\nHours Overview: 32 h (approved 32 h).";
    private static final String HALF = "Result R1 - status FOUND\nHours Overview: 37.5 h (approved 37.5 h).";
    private static final String SHARE = "Result R1 - status FOUND\nTimesheets you can see that match: 12; by status: APPROVED 9, "
            + "SUBMITTED 2, REJECTED 1.";
    private static final String TWO_WEEKS = "Result R1 - status FOUND\nHours Overview: 40 h this week; 32 h last week.";
    private static final String GUIDE = "Result R1 - status GUIDANCE\nMy Profile: update your address, phone and emergency contact.";

    private static List<WaviAnswerVerifier.Problem> verify(String question, String result, String answer) {
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addUserText(question);
        evidence.addToday(TODAY);
        evidence.addPeriods(WaviAgentLoop.calendar(TODAY));
        evidence.addWords(WaviAgentLoop.DIRECT_PROMPT);
        evidence.addWords(WaviAnswerVerifier.DOMAIN_VOCABULARY);
        evidence.addResult(result);
        return WaviAnswerVerifier.verify(answer, evidence);
    }

    @Test
    void daysBetweenADateAndTodayOrTwoDatesAreACalculation() {
        assertThat(verify("How many days until the payroll cutoff?", PAYROLL,
                "The cutoff is Thu Dec 10, 2026, 7 days from today.")).isEmpty();
        assertThat(verify("How many working days until the cutoff?", PAYROLL,
                "The cutoff is Thu Dec 10, 2026, 5 working days from today.")).isEmpty();
        assertThat(verify("How long ago did I submit last week's timesheet?", SUBMITTED,
                "You submitted it 3 days ago, on Mon Nov 30, 2026.")).isEmpty();
        assertThat(verify("How long has my timesheet been waiting?", SUBMITTED,
                "It was submitted on Mon Nov 30, 2026 and has been waiting 3 days for review.")).isEmpty();
        assertThat(verify("How long is the December payroll period?", PAYROLL,
                "The December 2026 payroll covers November 2026 work, 30 days from 2026-11-01 to 2026-11-30.")).isEmpty();
    }

    @Test
    void aWrongDayCountOrAnAmountOfDaysIsStillRefused() {
        assertThat(verify("How many days until the payroll cutoff?", PAYROLL,
                "The cutoff is Thu Dec 10, 2026, 9 days from today.")).extracting(WaviAnswerVerifier.Problem::token).contains("9");
        // "7 days of work" is an amount of something, not the time between two dates.
        assertThat(verify("When is the cutoff?", PAYROLL,
                "The cutoff is Thu Dec 10, 2026; 7 days of work remain unapproved."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("7");
    }

    @Test
    void aComparisonWithTheFigureTheUserGaveIsACalculation() {
        assertThat(verify("Did I work 40 hours last week?", HOURS,
                "No. You logged 32 h last week, 8 h short of the 40 you mentioned.")).isEmpty();
        assertThat(verify("Did I work 40 hours last week?", HOURS,
                "No. You logged 32 h last week: 40 - 32 = 8 h less than the 40 you mentioned.")).isEmpty();
        assertThat(verify("Did I work 40 hours last week?", HOURS,
                "No. You logged 32 h last week, 10 h short of the 40 you mentioned."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("10");
        // The user's figure is never a record figure.
        assertThat(verify("Did I work 40 hours last week?", HOURS, "Yes, you worked 40 hours."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("40");
    }

    @Test
    void aTimeOnTheTwelveHourClockIsTheTimeTheRecordStates() {
        assertThat(verify("What time did I submit last week's timesheet?", SUBMITTED,
                "You submitted it on Mon Nov 30, 2026 at 5 PM.")).isEmpty();
        assertThat(verify("When did I submit?", SUBMITTED,
                "You submitted it at 5:00 p.m. on Mon Nov 30, 2026.")).isEmpty();
        assertThat(verify("What time did I submit last week's timesheet?", SUBMITTED,
                "You submitted it on Mon Nov 30, 2026 at 6 PM.")).extracting(WaviAnswerVerifier.Problem::token).contains("6");
    }

    @Test
    void hoursWrittenAsHoursAndMinutesAreTheSameFigure() {
        assertThat(verify("How many hours did I log?", HALF, "You logged 37.5 h, that is 37 hours 30 minutes.")).isEmpty();
        assertThat(verify("How many hours did I log?", HALF, "You logged 37 hours 45 minutes."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("45");
    }

    @Test
    void aShareAndAPercentageChangeOfStatedFiguresAreSupported() {
        assertThat(verify("What share of my timesheets were approved?", SHARE,
                "9 of your 12 timesheets were approved (75%).")).isEmpty();
        assertThat(verify("Compare my weeks", TWO_WEEKS, "You logged 40 h this week and 32 h last week, 25% more.")).isEmpty();
        assertThat(verify("Compare my weeks", TWO_WEEKS, "You logged 32 h last week and 40 h this week; last week was 20% fewer."))
                .isEmpty();
        assertThat(verify("Compare my weeks", TWO_WEEKS, "You logged 40 h this week and 32 h last week, 30% more."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("30");
    }

    @Test
    void aFormTheUserNamesIsANameNotAFigure() {
        assertThat(verify("Where do I update my W-4?", GUIDE,
                "W-4 changes are handled by HR outside Waypoint. You can update your address on My Profile.")).isEmpty();
        assertThat(verify("where do i update my w-4", GUIDE,
                "W-4 updates are handled by HR; you can update your address on My Profile.")).isEmpty();
        assertThat(verify("Who handles my H-1B paperwork?", GUIDE,
                "H-1B paperwork is handled by HR; Waypoint shows only your document requests.")).isEmpty();
        assertThat(verify("Are my W-2s in Waypoint?", "Result R1 - status NONE\nDocument requests you can see that match: 0.",
                "Waypoint has no W-2s for you.")).isEmpty();
        // A form named by neither the user nor the records still needs support.
        assertThat(verify("How do I change my tax withholding?", GUIDE,
                "Tax withholding (Form W-4) is handled outside Waypoint; you can update your address on My Profile."))
                .extracting(WaviAnswerVerifier.Problem::token).contains("4");
    }

    @Test
    void payrollReadinessMissingDaysAreWrittenAsTheDatesOfItsRequiredPeriod() {
        String reason = "The required month is not fully covered by existing dated timesheet entries. Required dates "
                + "without submitted or approved time (2): Nov 23, Nov 24.";
        assertThat(WaviRecordTools.datedReason(reason, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30)))
                .endsWith("(2): Mon Nov 23, 2026, Tue Nov 24, 2026.");
        // A required period across the turn of the year takes each day's own year; an impossible day stays as written.
        assertThat(WaviRecordTools.datedReason("(3): Dec 31, Jan 1, Feb 30.", LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 3)))
                .isEqualTo("(3): Thu Dec 31, 2026, Fri Jan 1, 2027, Feb 30.");
        assertThat(WaviRecordTools.datedReason(null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30))).isNull();
    }
}
