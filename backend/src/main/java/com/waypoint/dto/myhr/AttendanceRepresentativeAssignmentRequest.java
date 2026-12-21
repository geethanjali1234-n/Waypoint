package com.waypoint.dto.myhr;

import jakarta.validation.constraints.NotBlank;

import java.time.LocalDate;

public record AttendanceRepresentativeAssignmentRequest(
        @NotBlank String representativeUserId,
        @NotBlank String vendorName,
        @NotBlank String campusName,
        LocalDate effectiveFrom,
        LocalDate effectiveTo) {
}
