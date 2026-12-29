package com.waypoint.entity;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.*;

@Data @Builder @NoArgsConstructor @AllArgsConstructor
@Document(collection = "attendance_insight_permissions")
public class AttendanceInsightPermission {
    @Id private String id;
    private String organizationId;
    private String employeeUserId;
    private String vendorName;
    private String campusName;
    private Boolean active;
    private LocalDate effectiveFrom;
    private LocalDate effectiveTo;
    private String assignedByUserId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
