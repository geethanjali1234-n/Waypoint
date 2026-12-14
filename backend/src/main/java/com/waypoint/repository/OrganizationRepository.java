package com.waypoint.repository;

import com.waypoint.entity.Organization;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import java.time.LocalDateTime;
import java.util.Optional;

public interface OrganizationRepository extends MongoRepository<Organization, String> {

    @Query("{ '_id': ?0, 'organizationCode': ?1 }")
    @Update("{ '$set': { 'organizationCode': ?2, 'organizationName': ?3, 'organizationEmail': ?4, 'adminName': ?5, 'updatedAt': ?6 } }")
    long updateAdminProfile(String id, String previousCode, String code, String name, String email,
                            String adminName, LocalDateTime updatedAt);

    Optional<Organization> findByOrganizationCode(String organizationCode);

    Optional<Organization> findByOrganizationEmail(String organizationEmail);

    Page<Organization> findByOrganizationNameContainingIgnoreCaseOrOrganizationCodeContainingIgnoreCaseOrOrganizationEmailContainingIgnoreCase(
            String organizationName, String organizationCode, String organizationEmail, Pageable pageable);
}
