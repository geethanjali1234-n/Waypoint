package com.waypoint.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Remaining gaps (review 2026-12-15): business designators survive the router's sanitization path while personal
 * identifiers still do not; the team scope argument and compensation ordering are offered to Sonnet.
 */
class WaviGapClosureTest {

    @Test
    void routerSanitizationKeepsBusinessTerminology() {
        String kept = WaviRouterPrivacy.sanitize(
                "Status of the I-140, DS-2019, ETA-9089, 1099-NEC, L-1A and FY2026 Q3 filings?", 500);
        assertThat(kept).contains("I-140", "DS-2019", "ETA-9089", "1099-NEC", "L-1A", "FY2026", "Q3");
    }

    @Test
    void routerSanitizationStillRemovesPersonalIdentifiers() {
        String cleaned = WaviRouterPrivacy.sanitize(
                "Hours for WPT-1002, mail ravi@example.invalid, SSN 123-45-6789, account 4111111111111111", 500);
        assertThat(cleaned).doesNotContain("WPT-1002", "ravi@example.invalid", "123-45-6789", "4111111111111111");
    }

    @Test
    void publicDesignatorsAreRecognisedAndEmployeeIdsAreNot() {
        assertThat(WaviDataMinimizer.publicDesignator("I-140")).isTrue();
        assertThat(WaviDataMinimizer.publicDesignator("DS-2019")).isTrue();
        assertThat(WaviDataMinimizer.publicDesignator("FY2026")).isTrue();
        assertThat(WaviDataMinimizer.publicDesignator("WPT-1002")).isFalse();
        assertThat(WaviDataMinimizer.publicDesignator("123-45-6789")).isFalse();
    }
}
