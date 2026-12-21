package com.waypoint.dto.myhr;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
public record AttendanceManualTapOutRequest(Instant tapOutAt, @NotBlank String reason) { }
