package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimesheetEffectiveHoursParityTest {
    @Test
    void viewHoursExcludesNewerDraftAndFallsBackFromRejectedToApproved() {
        LocalDate day = LocalDate.of(2026, 11, 10);
        TimesheetResponse approved = sheet(day, TimesheetStatus.APPROVED, 8, 1);
        TimesheetResponse rejected = sheet(day, TimesheetStatus.REJECTED, 7, 2);
        TimesheetResponse draft = sheet(day, TimesheetStatus.DRAFT, 12, 3);

        var result = TimesheetEffectiveHours.computeViewHours(List.of(approved, rejected, draft), day, day);

        assertThat(result.total()).isEqualByComparingTo("8");
        assertThat(result.day(day).status()).isEqualTo(TimesheetStatus.APPROVED);
        assertThat(result.day(day).fallbackFromRejected()).isTrue();
    }

    private TimesheetResponse sheet(LocalDate day, TimesheetStatus status, int hours, int order) {
        TimesheetResponse result = mock(TimesheetResponse.class);
        when(result.status()).thenReturn(status);
        when(result.updatedAt()).thenReturn(LocalDateTime.of(2026, 11, order, 12, 0));
        when(result.entries()).thenReturn(List.of(new TimesheetEntryResponse(day, "Tuesday", BigDecimal.valueOf(hours), "")));
        return result;
    }
}
