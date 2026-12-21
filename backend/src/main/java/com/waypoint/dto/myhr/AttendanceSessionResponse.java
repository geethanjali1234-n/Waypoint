package com.waypoint.dto.myhr;
import com.waypoint.enums.*;
import java.time.*;
public record AttendanceSessionResponse(String id,String employeeUserId,String employeeId,String vendorName,String campusName,String representativeUserId,LocalDate attendanceDate,Instant tapInAt,Instant tapOutAt,Long durationMinutes,AttendanceSessionStatus status,AttendanceIdentificationMethod identificationMethod) { }
