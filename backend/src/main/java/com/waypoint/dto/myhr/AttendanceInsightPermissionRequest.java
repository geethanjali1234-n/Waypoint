package com.waypoint.dto.myhr;
import java.time.LocalDate;
public record AttendanceInsightPermissionRequest(String employeeUserId,String vendorName,String campusName,LocalDate effectiveFrom,LocalDate effectiveTo) {}
