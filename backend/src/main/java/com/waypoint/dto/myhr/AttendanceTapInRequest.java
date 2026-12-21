package com.waypoint.dto.myhr;
import jakarta.validation.constraints.NotBlank;
public record AttendanceTapInRequest(@NotBlank String employeeUserId, @NotBlank String vendorName, @NotBlank String campusName) { }
