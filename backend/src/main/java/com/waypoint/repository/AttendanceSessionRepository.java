package com.waypoint.repository;

import com.waypoint.entity.AttendanceSession;
import com.waypoint.enums.AttendanceSessionStatus;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface AttendanceSessionRepository extends MongoRepository<AttendanceSession, String> {
    Optional<AttendanceSession> findByIdAndOrganizationId(String id, String organizationId);
    Optional<AttendanceSession> findByOrganizationIdAndEmployeeUserIdAndStatus(String organizationId, String employeeUserId, AttendanceSessionStatus status);
}
