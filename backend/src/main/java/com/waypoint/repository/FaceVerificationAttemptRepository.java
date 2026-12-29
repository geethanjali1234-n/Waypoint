package com.waypoint.repository;
import com.waypoint.entity.FaceVerificationAttempt; import org.springframework.data.mongodb.repository.MongoRepository; import java.util.*; import java.time.Instant;
public interface FaceVerificationAttemptRepository extends MongoRepository<FaceVerificationAttempt,String> { Optional<FaceVerificationAttempt> findByIdAndOrganizationId(String id,String organizationId); long countByRepresentativeUserIdAndCreatedAtAfter(String representativeUserId,Instant after); }
