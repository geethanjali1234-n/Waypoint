package com.waypoint.service;

import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentRequest;
import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentResponse;
import com.waypoint.entity.AttendanceRepresentativeAssignment;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.AttendanceRepresentativeAssignmentRepository;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AttendanceRepresentativeAssignmentService {

    private static final java.util.Set<UserRole> MANAGER_ROLES =
            java.util.Set.of(UserRole.HR, UserRole.COMPANY_ADMIN);

    private final AttendanceRepresentativeAssignmentRepository assignmentRepository;
    private final UserRepository userRepository;
    private final EmployeeProfileRepository employeeProfileRepository;
    private final AttendanceCampusService campusService;
    private final MyHrAuthenticatedUserService authenticatedUserService;

    public List<AttendanceRepresentativeAssignmentResponse> list(String actorUserId, boolean activeOnly) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        List<AttendanceRepresentativeAssignment> assignments = activeOnly
                ? assignmentRepository.findByOrganizationIdAndActiveTrueOrderByCreatedAtDesc(actor.organizationId())
                : assignmentRepository.findByOrganizationIdOrderByCreatedAtDesc(actor.organizationId());
        return assignments.stream().map(this::toResponse).toList();
    }

    public List<AttendanceRepresentativeAssignmentResponse> mine(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, java.util.Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false);
        return assignmentRepository.findByRepresentativeUserIdAndOrganizationIdAndActiveTrue(
                        actor.userId(), actor.organizationId()).stream().filter(this::isCurrentlyEffective)
                .map(this::toResponse).toList();
    }

    public AttendanceRepresentativeAssignmentResponse create(
            String actorUserId, AttendanceRepresentativeAssignmentRequest request) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        User representative = userRepository.findById(request.representativeUserId())
                .orElseThrow(() -> new ResourceNotFoundException("Representative employee not found"));
        if (!actor.organizationId().equals(representative.getOrganizationId())) {
            throw new BusinessException("Representative must belong to your organization");
        }
        if (representative.getRole() != UserRole.EMPLOYEE || representative.getAccountStatus() != AccountStatus.ACTIVE) {
            throw new BusinessException("Only an active employee account can be assigned as a representative");
        }
        employeeProfileRepository.findByUserId(representative.getId())
                .orElseThrow(() -> new BusinessException("Representative must have an employee profile"));
        LocalDate from = request.effectiveFrom() == null ? LocalDate.now() : request.effectiveFrom();
        if (request.effectiveTo() != null && request.effectiveTo().isBefore(from)) {
            throw new BusinessException("Effective end date cannot be before effective start date");
        }
        String campusName = request.campusName().trim();
        String vendorName = request.vendorName().trim();
        if (vendorName.isBlank()) throw new BusinessException("Vendor is required");
        campusService.requireActiveCampus(actor.organizationId(), campusName);
        boolean overlaps = assignmentRepository
                .findByRepresentativeUserIdAndOrganizationIdAndActiveTrueAndCampusNameIgnoreCase(
                        representative.getId(), actor.organizationId(), campusName)
                .stream().anyMatch(existing -> rangesOverlap(from, request.effectiveTo(),
                        existing.getEffectiveFrom(), existing.getEffectiveTo()));
        if (overlaps) throw new BusinessException("Representative already has an overlapping assignment for this campus");
        LocalDateTime now = LocalDateTime.now();
        AttendanceRepresentativeAssignment assignment = AttendanceRepresentativeAssignment.builder()
                .organizationId(actor.organizationId())
                .representativeUserId(representative.getId())
                .vendorName(vendorName)
                .campusName(campusName)
                .active(true)
                .effectiveFrom(from)
                .effectiveTo(request.effectiveTo())
                .assignedByUserId(actor.userId())
                .createdAt(now)
                .updatedAt(now)
                .build();
        return toResponse(assignmentRepository.save(assignment));
    }

    public AttendanceRepresentativeAssignmentResponse deactivate(String actorUserId, String assignmentId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        AttendanceRepresentativeAssignment assignment = assignmentRepository
                .findByIdAndOrganizationId(assignmentId, actor.organizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Representative assignment not found"));
        assignment.setActive(false);
        assignment.setUpdatedAt(LocalDateTime.now());
        return toResponse(assignmentRepository.save(assignment));
    }

    public AttendanceRepresentativeAssignment requireActiveAssignment(String actorUserId, String organizationId) {
        if (!organizationId.equals(authenticatedUserService.require(
                actorUserId, java.util.Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false).organizationId())) {
            throw new BusinessException("Representative assignment is not available for this organization");
        }
        return activeAssignments(actorUserId, organizationId).stream().findFirst()
                .orElseThrow(() -> new BusinessException("You are not assigned as an active attendance representative"));
    }

    public AttendanceRepresentativeAssignment requireActiveAssignment(String actorUserId, String organizationId, String vendorName, String campusName) {
        if (!organizationId.equals(authenticatedUserService.require(actorUserId,
                java.util.Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false).organizationId())) {
            throw new BusinessException("Representative assignment is not available for this organization");
        }
        return activeAssignments(actorUserId, organizationId).stream()
                .filter(a -> a.getVendorName().equalsIgnoreCase(vendorName == null ? "" : vendorName.trim())
                        && a.getCampusName().equalsIgnoreCase(campusName == null ? "" : campusName.trim()))
                .findFirst().orElseThrow(() -> new com.waypoint.exception.ForbiddenException("Representative is not authorized for this vendor and campus"));
    }

    public List<AttendanceRepresentativeAssignment> mineEntities(String actorUserId, String organizationId) {
        return activeAssignments(actorUserId, organizationId);
    }

    private List<AttendanceRepresentativeAssignment> activeAssignments(String actorUserId, String organizationId) {
        return assignmentRepository.findByRepresentativeUserIdAndOrganizationIdAndActiveTrue(actorUserId, organizationId)
                .stream().filter(this::isCurrentlyEffective).toList();
    }

    public String organizationIdFor(String actorUserId) {
        return authenticatedUserService.require(actorUserId,
                java.util.Set.of(UserRole.EMPLOYEE, UserRole.HR, UserRole.COMPANY_ADMIN), false).organizationId();
    }

    public AttendanceRepresentativeAssignmentResponse toResponseForAuthorizedUser(
            AttendanceRepresentativeAssignment assignment) {
        return toResponse(assignment);
    }

    private AuthenticatedMyHrUser requireManager(String actorUserId) {
        return authenticatedUserService.require(actorUserId, MANAGER_ROLES, false);
    }

    private boolean isCurrentlyEffective(AttendanceRepresentativeAssignment assignment) {
        LocalDate today = LocalDate.now();
        return !Boolean.FALSE.equals(assignment.getActive())
                && (assignment.getEffectiveFrom() == null || !today.isBefore(assignment.getEffectiveFrom()))
                && (assignment.getEffectiveTo() == null || !today.isAfter(assignment.getEffectiveTo()));
    }

    private boolean rangesOverlap(LocalDate startA, LocalDate endA, LocalDate startB, LocalDate endB) {
        LocalDate effectiveEndA = endA == null ? LocalDate.MAX : endA;
        LocalDate effectiveEndB = endB == null ? LocalDate.MAX : endB;
        return !startA.isAfter(effectiveEndB) && !startB.isAfter(effectiveEndA);
    }

    private AttendanceRepresentativeAssignmentResponse toResponse(AttendanceRepresentativeAssignment assignment) {
        User user = userRepository.findById(assignment.getRepresentativeUserId()).orElse(null);
        EmployeeProfile profile = employeeProfileRepository.findByUserId(assignment.getRepresentativeUserId()).orElse(null);
        String name = profile == null ? user == null ? null : user.getLoginId()
                : (profile.getName() != null ? profile.getName() : (profile.getFirstName() + " " + profile.getLastName()).trim());
        return new AttendanceRepresentativeAssignmentResponse(assignment.getId(), assignment.getRepresentativeUserId(),
                name, profile == null ? null : profile.getEmployeeId(), assignment.getVendorName(), assignment.getCampusName(),
                isCurrentlyEffective(assignment), assignment.getEffectiveFrom(), assignment.getEffectiveTo(),
                assignment.getAssignedByUserId(), assignment.getCreatedAt(), assignment.getUpdatedAt());
    }
}
