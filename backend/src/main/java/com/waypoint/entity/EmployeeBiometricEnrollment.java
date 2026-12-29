package com.waypoint.entity;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.LocalDateTime;

@Data @Builder @NoArgsConstructor @AllArgsConstructor
@Document(collection = "employee_biometric_enrollments")
public class EmployeeBiometricEnrollment {
    @Id private String id;
    private String organizationId;
    private String employeeUserId;
    private String enrollmentStatus;
    private String consentStatus;
    private String consentPolicyVersion;
    private LocalDateTime consentTimestamp;
    private String consentRecordedBy;
    private String enrollmentRequestedBy;
    private String enrollmentApprovedBy;
    private LocalDateTime enrollmentCreatedAt;
    private LocalDateTime enrollmentUpdatedAt;
    private LocalDateTime revokedAt;
    private String retentionPolicyReference;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
