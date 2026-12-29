package com.waypoint.entity;
import lombok.*; import org.springframework.data.annotation.Id; import org.springframework.data.mongodb.core.mapping.Document; import java.time.LocalDateTime;
@Data @Builder @NoArgsConstructor @AllArgsConstructor @Document(collection="employee_biometric_enrollment_audit")
public class EmployeeBiometricEnrollmentAudit { @Id private String id; private String organizationId; private String employeeUserId; private String actorUserId; private String action; private String previousStatus; private String newStatus; private String policyVersion; private LocalDateTime timestamp; }
