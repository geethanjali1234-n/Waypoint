package com.waypoint.repository;
import com.waypoint.entity.EmployeeBiometricEnrollmentAudit; import org.springframework.data.mongodb.repository.MongoRepository; import java.util.*;
public interface EmployeeBiometricEnrollmentAuditRepository extends MongoRepository<EmployeeBiometricEnrollmentAudit,String> { List<EmployeeBiometricEnrollmentAudit> findByOrganizationIdAndEmployeeUserIdOrderByTimestampDesc(String organizationId,String employeeUserId); }
