package com.waypoint.dto.myhr;

import java.time.LocalDateTime;

public record AttendanceCampusResponse(String id, String name, String timezone, boolean active,
                                       String createdByUserId, LocalDateTime createdAt, LocalDateTime updatedAt) {
}
