package com.waypoint.dto.myhr;
import java.time.*;
public record AttendanceInsightPermissionResponse(String id,String employeeUserId,String vendorName,String campusName,Boolean active,LocalDate effectiveFrom,LocalDate effectiveTo,String assignedByUserId,LocalDateTime createdAt,LocalDateTime updatedAt) {}
