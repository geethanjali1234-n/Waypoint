package com.waypoint.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** Month-year tokens are periods, not identifiers; relative periods are computed by the server. */
class WaviTemporalPrivacyTest {

    @Test
    void monthYearTokensAreKeptWhileIdentifiersAreStillRemoved() {
        assertThat(WaviRouterPrivacy.sanitize("missing timesheets for nov2026", 1000))
                .isEqualTo("missing timesheets for nov2026");
        assertThat(WaviRouterPrivacy.sanitize("hours in November-26 and 2026dec?", 1000))
                .isEqualTo("hours in November-26 and 2026dec?");
        assertThat(WaviRouterPrivacy.sanitize("timesheets of WPT-1002 and emp_a2 and nov123", 1000))
                .isEqualTo("timesheets of [id] and [id] and [id]");
        assertThat(WaviRouterPrivacy.isMonthYear("novx2026")).isFalse();
    }

    @Test
    void calendarGivesWholeWeekAndMonthRanges() {
        String sunday = WaviAgentLoop.calendar(LocalDate.of(2026, 12, 6));
        assertThat(sunday).contains("This week is 2026-11-30 to 2026-12-06")
                .contains("last week was 2026-11-23 to 2026-11-29")
                .contains("This month is 2026-12-01 to 2026-12-31")
                .contains("last month was 2026-11-01 to 2026-11-30");
        assertThat(WaviAgentLoop.calendar(LocalDate.of(2026, 1, 7)))
                .contains("This week is 2026-01-05 to 2026-01-11")
                .contains("last month was 2025-12-01 to 2025-12-31");
    }
}
