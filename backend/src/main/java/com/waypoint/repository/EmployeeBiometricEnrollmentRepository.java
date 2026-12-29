package com.waypoint.repository;
import com.waypoint.entity.EmployeeBiometricEnrollment;
import org.springframework.data.mongodb.repository.MongoRepository;
import java.util.*;
public interface EmployeeBiometricEnrollmentRepository extends MongoRepository<EmployeeBiometricEnrollment,String> {
    List<EmployeeBiometricEnrollment> findByOrganizationIdOrderByCreatedAtDesc(String organizationId);
    List<EmployeeBiometricEnrollment> findByOrganizationIdAndEmployeeUserIdOrderByCreatedAtDesc(String organizationId, String employeeUserId);
}
