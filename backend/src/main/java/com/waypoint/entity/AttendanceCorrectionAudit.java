package com.waypoint.entity;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Data @Builder @NoArgsConstructor @AllArgsConstructor
@Document(collection = "attendance_correction_audits")
@CompoundIndex(name = "attendance_correction_event_time", def = "{'organizationId':1,'sessionId':1,'occurredAt':-1}")
public class AttendanceCorrectionAudit {
    @Id private String id;
    private String organizationId;
    private String sessionId;
    private String actorUserId;
    private Instant originalTapOutAt;
    private Instant newTapOutAt;
    private String originalStatus;
    private String newStatus;
    private String reason;
    private Instant occurredAt;
}
