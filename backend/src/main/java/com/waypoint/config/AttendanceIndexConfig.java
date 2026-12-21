package com.waypoint.config;

import com.waypoint.entity.AttendanceCampus;
import com.waypoint.entity.AttendanceRepresentativeAssignment;
import com.waypoint.entity.AttendanceSession;
import com.waypoint.entity.AttendanceCorrectionAudit;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Component;

/** Explicitly creates attendance indexes because automatic Mongo index creation is disabled. */
@Component
public class AttendanceIndexConfig implements ApplicationRunner {
    private final MongoTemplate mongoTemplate;

    public AttendanceIndexConfig(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        var assignments = mongoTemplate.indexOps(AttendanceRepresentativeAssignment.class);
        assignments.ensureIndex(new Index().on("organizationId", Sort.Direction.ASC)
                .on("representativeUserId", Sort.Direction.ASC)
                .on("active", Sort.Direction.ASC)
                .on("campusName", Sort.Direction.ASC)
                .partial(PartialIndexFilter.of(Criteria.where("active").is(true)))
                .named("attendance_active_representative_campus"));
        assignments.ensureIndex(new Index().on("organizationId", Sort.Direction.ASC)
                .on("createdAt", Sort.Direction.DESC)
                .named("attendance_assignment_history"));

        var campuses = mongoTemplate.indexOps(AttendanceCampus.class);
        campuses.ensureIndex(new Index().on("organizationId", Sort.Direction.ASC)
                .on("name", Sort.Direction.ASC).unique()
                .named("attendance_campus_org_name_unique"));

        var sessions = mongoTemplate.indexOps(AttendanceSession.class);
        sessions.ensureIndex(new Index().on("organizationId", Sort.Direction.ASC).on("employeeUserId", Sort.Direction.ASC)
                .unique().partial(PartialIndexFilter.of(Criteria.where("status").is("OPEN")))
                .named("attendance_one_open_session_per_employee"));
        sessions.ensureIndex(new Index().on("organizationId", Sort.Direction.ASC).on("attendanceDate", Sort.Direction.DESC)
                .on("vendorName", Sort.Direction.ASC).on("campusName", Sort.Direction.ASC).named("attendance_reporting_scope"));
        mongoTemplate.indexOps(AttendanceCorrectionAudit.class).ensureIndex(new Index()
                .on("organizationId", Sort.Direction.ASC).on("sessionId", Sort.Direction.ASC).on("occurredAt", Sort.Direction.DESC)
                .named("attendance_correction_audit_history"));
    }
}
