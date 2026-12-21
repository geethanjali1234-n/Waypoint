package com.waypoint.service;

import com.waypoint.dto.myhr.*;
import com.waypoint.entity.*;
import com.waypoint.enums.*;
import com.waypoint.exception.*;
import com.waypoint.repository.*;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.*;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor
public class AttendanceSessionService {
    private static final Set<UserRole> MANAGERS = Set.of(UserRole.HR, UserRole.COMPANY_ADMIN);
    private final AttendanceSessionRepository sessionRepository;
    private final AttendanceCorrectionAuditRepository correctionAuditRepository;
    private final AttendanceRepresentativeAssignmentService assignmentService;
    private final AttendanceCampusRepository campusRepository;
    private final EmployeeProfileRepository employeeProfileRepository;
    private final UserRepository userRepository;
    private final MyHrAuthenticatedUserService authenticatedUserService;
    private final MongoTemplate mongoTemplate;
    @Value("${waypoint.attendance.overdue-minutes:720}") private long overdueMinutes;

    public List<AttendanceEmployeeLookupResponse> lookup(String actorId, String query) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorId, Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false);
        assignmentService.requireActiveAssignment(actorId, actor.organizationId());
        String needle = query == null ? "" : query.trim().toLowerCase();
        return userRepository.findByOrganizationIdAndRoleIn(actor.organizationId(), List.of(UserRole.EMPLOYEE)).stream()
                .map(user -> employeeProfileRepository.findByUserId(user.getId()).map(p -> new AttendanceEmployeeLookupResponse(user.getId(), p.getEmployeeId(), displayName(p), p.getDesignation())).orElse(null))
                .filter(Objects::nonNull).filter(x -> needle.isBlank() || (x.name() + " " + x.employeeId()).toLowerCase().contains(needle)).limit(25).toList();
    }

    public AttendanceSessionResponse tapIn(String actorId, AttendanceTapInRequest request) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorId, Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false);
        AttendanceRepresentativeAssignment assignment = assignmentService.requireActiveAssignment(actorId, actor.organizationId());
        if (!assignment.getVendorName().equalsIgnoreCase(request.vendorName().trim()) || !assignment.getCampusName().equalsIgnoreCase(request.campusName().trim())) throw new ForbiddenException("Representative is not authorized for this vendor and campus");
        User employee = userRepository.findById(request.employeeUserId()).orElseThrow(() -> new ResourceNotFoundException("Employee not found"));
        if (!actor.organizationId().equals(employee.getOrganizationId()) || employee.getRole() != UserRole.EMPLOYEE) throw new ForbiddenException("Employee is not available in this organization");
        EmployeeProfile profile = employeeProfileRepository.findByUserId(employee.getId()).orElseThrow(() -> new ResourceNotFoundException("Employee profile not found"));
        AttendanceCampus campus = campusRepository.findByOrganizationIdAndNameIgnoreCase(actor.organizationId(), request.campusName().trim()).filter(AttendanceCampus::isActive).orElseThrow(() -> new BusinessException("Campus is not active for this organization"));
        Instant now = Instant.now();
        ZoneId campusZone = zone(campus.getTimezone());
        AttendanceSession session = AttendanceSession.builder().organizationId(actor.organizationId()).employeeUserId(employee.getId()).employeeId(profile.getEmployeeId()).vendorName(assignment.getVendorName()).campusName(campus.getName()).representativeUserId(actorId).attendanceDate(LocalDate.now(campusZone)).tapInAt(now).status(AttendanceSessionStatus.OPEN).identificationMethod(AttendanceIdentificationMethod.MANUAL).campusTimezone(campusZone.getId()).createdAt(now).updatedAt(now).build();
        try { return response(sessionRepository.save(session)); } catch (DuplicateKeyException ex) { throw new BusinessException("Employee already has an open attendance session"); }
    }

    public AttendanceSessionResponse tapOut(String actorId, String id, boolean manual, AttendanceManualTapOutRequest correction) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorId, Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false);
        AttendanceSession session = sessionRepository.findByIdAndOrganizationId(id, actor.organizationId()).orElseThrow(() -> new ResourceNotFoundException("Attendance session not found"));
        if (session.getStatus() != AttendanceSessionStatus.OPEN && session.getStatus() != AttendanceSessionStatus.OVERDUE) throw new BusinessException("Attendance session is already closed");
        if (actor.role() == UserRole.EMPLOYEE) assignmentService.requireActiveAssignment(actorId, actor.organizationId());
        Instant tapOut = manual ? correction.tapOutAt() : Instant.now();
        if (tapOut == null || tapOut.isAfter(Instant.now())) throw new BusinessException("Tap-out must not be in the future");
        if (tapOut.isBefore(session.getTapInAt())) throw new BusinessException("Tap-out must be after tap-in");
        if (manual && (correction.reason() == null || correction.reason().isBlank())) throw new BusinessException("Correction reason is required");
        AttendanceSessionStatus oldStatus = session.getStatus(); Instant oldTapOut = session.getTapOutAt();
        session.setTapOutAt(tapOut); session.setDurationMinutes(Duration.between(session.getTapInAt(), tapOut).toMinutes()); session.setStatus(manual ? AttendanceSessionStatus.MANUALLY_CLOSED : AttendanceSessionStatus.COMPLETED); session.setUpdatedAt(Instant.now());
        AttendanceSessionResponse result = response(sessionRepository.save(session));
        if (manual) correctionAuditRepository.save(AttendanceCorrectionAudit.builder().organizationId(actor.organizationId()).sessionId(id).actorUserId(actorId).originalTapOutAt(oldTapOut).newTapOutAt(tapOut).originalStatus(oldStatus.name()).newStatus(session.getStatus().name()).reason(correction.reason().trim()).occurredAt(Instant.now()).build());
        return result;
    }

    public AttendanceSessionPageResponse list(String actorId, LocalDate from, LocalDate to, String vendor, String campus, String employee, AttendanceSessionStatus status, int page, int size) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorId, MANAGERS, false); Criteria c = Criteria.where("organizationId").is(actor.organizationId());
        if (from != null || to != null) c.and("attendanceDate").gte(from == null ? LocalDate.MIN : from).lte(to == null ? LocalDate.MAX : to);
        if (vendor != null && !vendor.isBlank()) c.and("vendorName").is(vendor.trim()); if (campus != null && !campus.isBlank()) c.and("campusName").is(campus.trim()); if (employee != null && !employee.isBlank()) c.and("employeeUserId").is(employee.trim()); if (status != null) c.and("status").is(status);
        int safeSize = Math.min(Math.max(1, size), 100); Query q = new Query(c).with(PageRequest.of(Math.max(0, page), safeSize, Sort.by(Sort.Direction.DESC, "tapInAt"))); long total = mongoTemplate.count(Query.of(q).limit(-1).skip(-1), AttendanceSession.class);
        return new AttendanceSessionPageResponse(mongoTemplate.find(q, AttendanceSession.class).stream().map(this::response).toList(), total, page, safeSize);
    }

    public AttendanceSummaryResponse summary(String actorId, LocalDate from, LocalDate to) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorId, MANAGERS, false); LocalDate start = from == null ? LocalDate.now(ZoneOffset.UTC) : from; LocalDate end = to == null ? start : to;
        List<AttendanceSession> sessions = mongoTemplate.find(new Query(Criteria.where("organizationId").is(actor.organizationId()).and("attendanceDate").gte(start).lte(end)), AttendanceSession.class);
        long total = sessions.size(); long missing = sessions.stream().filter(s -> s.getStatus() == AttendanceSessionStatus.OPEN || s.getStatus() == AttendanceSessionStatus.OVERDUE || isOverdue(s)).count(); long current = sessions.stream().filter(s -> s.getStatus() == AttendanceSessionStatus.OPEN && !isOverdue(s)).map(AttendanceSession::getEmployeeUserId).distinct().count(); double avg = sessions.stream().filter(s -> s.getDurationMinutes() != null && s.getStatus() != AttendanceSessionStatus.OPEN && s.getStatus() != AttendanceSessionStatus.OVERDUE).mapToLong(AttendanceSession::getDurationMinutes).average().orElse(0);
        return new AttendanceSummaryResponse(current, total, missing, avg);
    }
    private String displayName(EmployeeProfile p) { return p.getName() != null ? p.getName() : ((p.getFirstName() == null ? "" : p.getFirstName()) + " " + (p.getLastName() == null ? "" : p.getLastName())).trim(); }
    private boolean isOverdue(AttendanceSession s) { return s.getStatus() == AttendanceSessionStatus.OPEN && s.getTapInAt() != null && Duration.between(s.getTapInAt(), Instant.now()).toMinutes() >= overdueMinutes; }
    private ZoneId zone(String value) { try { return ZoneId.of(value == null || value.isBlank() ? "UTC" : value); } catch (DateTimeException ex) { throw new BusinessException("Campus timezone is invalid"); } }
    private AttendanceSessionResponse response(AttendanceSession s) { return new AttendanceSessionResponse(s.getId(),s.getEmployeeUserId(),s.getEmployeeId(),s.getVendorName(),s.getCampusName(),s.getRepresentativeUserId(),s.getAttendanceDate(),s.getTapInAt(),s.getTapOutAt(),s.getDurationMinutes(),s.getStatus(),s.getIdentificationMethod()); }
}
