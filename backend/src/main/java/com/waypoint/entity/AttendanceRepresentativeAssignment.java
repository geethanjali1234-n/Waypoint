package com.waypoint.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "attendance_representative_assignments")
@CompoundIndex(name = "representative_assignment_scope", def = "{'organizationId': 1, 'representativeUserId': 1, 'active': 1}")
@CompoundIndex(name = "representative_vendor_campus_scope", def = "{'organizationId': 1, 'vendorName': 1, 'campusName': 1, 'active': 1}")
public class AttendanceRepresentativeAssignment {

    @Id
    private String id;

    @Indexed
    private String organizationId;

    @Indexed
    private String representativeUserId;

    private String vendorName;
    private String campusName;
    private Boolean active;
    private LocalDate effectiveFrom;
    private LocalDate effectiveTo;
    private String assignedByUserId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
