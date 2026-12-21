package com.waypoint.repository;

import com.waypoint.entity.AttendanceRepresentativeAssignment;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface AttendanceRepresentativeAssignmentRepository
        extends MongoRepository<AttendanceRepresentativeAssignment, String> {

    List<AttendanceRepresentativeAssignment> findByOrganizationIdOrderByCreatedAtDesc(String organizationId);

    List<AttendanceRepresentativeAssignment> findByOrganizationIdAndActiveTrueOrderByCreatedAtDesc(String organizationId);

    List<AttendanceRepresentativeAssignment> findByRepresentativeUserIdAndOrganizationIdAndActiveTrue(
            String representativeUserId, String organizationId);

    List<AttendanceRepresentativeAssignment> findByRepresentativeUserIdAndOrganizationIdAndActiveTrueAndCampusNameIgnoreCase(
            String representativeUserId, String organizationId, String campusName);

    Optional<AttendanceRepresentativeAssignment> findByIdAndOrganizationId(
            String id, String organizationId);
}
