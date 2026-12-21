package com.waypoint.repository;

import com.waypoint.entity.AttendanceCampus;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface AttendanceCampusRepository extends MongoRepository<AttendanceCampus, String> {
    List<AttendanceCampus> findByOrganizationIdOrderByNameAsc(String organizationId);
    List<AttendanceCampus> findByOrganizationIdAndActiveTrueOrderByNameAsc(String organizationId);
    Optional<AttendanceCampus> findByOrganizationIdAndNameIgnoreCase(String organizationId, String name);
    Optional<AttendanceCampus> findByIdAndOrganizationId(String id, String organizationId);
}
