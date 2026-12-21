package com.waypoint.dto.myhr;

import java.time.LocalDate;
import java.time.LocalDateTime;

public record AttendanceRepresentativeAssignmentResponse(
        String id,
        String representativeUserId,
        String representativeName,
        String employeeId,
        String vendorName,
        String campusName,
        boolean active,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        String assignedByUserId,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
