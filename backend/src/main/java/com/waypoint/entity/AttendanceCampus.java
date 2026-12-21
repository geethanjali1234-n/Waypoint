package com.waypoint.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "attendance_campuses")
@CompoundIndex(name = "organization_campus_name_unique", def = "{'organizationId': 1, 'name': 1}", unique = true)
public class AttendanceCampus {
    @Id
    private String id;
    @Indexed
    private String organizationId;
    private String name;
    @Builder.Default
    private String timezone = "UTC";
    private boolean active;
    private String createdByUserId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
