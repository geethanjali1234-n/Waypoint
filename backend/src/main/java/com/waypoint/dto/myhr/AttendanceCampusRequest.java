package com.waypoint.dto.myhr;

import jakarta.validation.constraints.NotBlank;

public record AttendanceCampusRequest(@NotBlank String name, String timezone) {
}
