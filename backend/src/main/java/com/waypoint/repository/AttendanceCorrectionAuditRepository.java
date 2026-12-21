package com.waypoint.repository;

import com.waypoint.entity.AttendanceCorrectionAudit;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface AttendanceCorrectionAuditRepository extends MongoRepository<AttendanceCorrectionAudit, String> { }
