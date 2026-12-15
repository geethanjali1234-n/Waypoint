package com.waypoint.repository;

import com.waypoint.entity.EmployeeProfile;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import java.time.LocalDateTime;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface EmployeeProfileRepository extends MongoRepository<EmployeeProfile, String> {

    @Query("{ 'userId': ?0, 'organizationId': ?1, 'personalEmail': ?2 }")
    @Update("{ '$set': { 'personalEmail': ?3, 'updatedAt': ?4 } }")
    long correctPersonalEmail(String userId, String organizationId, String previousEmail, String email, LocalDateTime now);

    Optional<EmployeeProfile> findByUserId(String userId);

    Optional<EmployeeProfile> findByOrganizationIdAndEmployeeId(String organizationId, String employeeId);

    List<EmployeeProfile> findByOrganizationId(String organizationId);

    /** Batch lookup so list endpoints resolve N employee profiles in one query instead of N. */
    List<EmployeeProfile> findByUserIdIn(Collection<String> userIds);
}
