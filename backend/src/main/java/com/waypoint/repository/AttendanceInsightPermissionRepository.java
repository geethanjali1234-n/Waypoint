package com.waypoint.repository;
import com.waypoint.entity.AttendanceInsightPermission;
import org.springframework.data.mongodb.repository.MongoRepository;
import java.util.*;
public interface AttendanceInsightPermissionRepository extends MongoRepository<AttendanceInsightPermission,String> {
    List<AttendanceInsightPermission> findByOrganizationIdOrderByCreatedAtDesc(String organizationId);
    List<AttendanceInsightPermission> findByEmployeeUserIdAndOrganizationIdAndActiveTrue(String employeeUserId, String organizationId);
    Optional<AttendanceInsightPermission> findByIdAndOrganizationId(String id, String organizationId);
}
