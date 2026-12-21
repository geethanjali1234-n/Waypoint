package com.waypoint.entity;

import com.waypoint.enums.AttendanceIdentificationMethod;
import com.waypoint.enums.AttendanceSessionStatus;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.*;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.*;

@Data @Builder @NoArgsConstructor @AllArgsConstructor
@Document(collection = "attendance_sessions")
@CompoundIndexes({
        @CompoundIndex(name = "attendance_employee_day", def = "{'organizationId':1,'employeeUserId':1,'attendanceDate':-1}"),
        @CompoundIndex(name = "attendance_report_scope", def = "{'organizationId':1,'attendanceDate':-1,'vendorName':1,'campusName':1}"),
        @CompoundIndex(name = "attendance_open_employee_unique", def = "{'organizationId':1,'employeeUserId':1}", unique = true, partialFilter = "{'status':'OPEN'}")
})
public class AttendanceSession {
    @Id private String id;
    @Indexed private String organizationId;
    @Indexed private String employeeUserId;
    private String employeeId;
    private String vendorName;
    private String campusName;
    private String representativeUserId;
    private LocalDate attendanceDate;
    private Instant tapInAt;
    private Instant tapOutAt;
    private Long durationMinutes;
    @Indexed private AttendanceSessionStatus status;
    private AttendanceIdentificationMethod identificationMethod;
    private String campusTimezone;
    private Instant createdAt;
    private Instant updatedAt;
}
