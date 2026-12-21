package com.waypoint.service;

import com.waypoint.dto.myhr.AttendanceCampusRequest;
import com.waypoint.dto.myhr.AttendanceCampusResponse;
import com.waypoint.entity.AttendanceCampus;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.AttendanceCampusRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import com.waypoint.enums.UserRole;

@Service
@RequiredArgsConstructor
public class AttendanceCampusService {
    private static final Set<UserRole> MANAGER_ROLES = Set.of(UserRole.HR, UserRole.COMPANY_ADMIN);
    private final AttendanceCampusRepository repository;
    private final MyHrAuthenticatedUserService authenticatedUserService;

    public List<AttendanceCampusResponse> list(String actorUserId, boolean activeOnly) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        return (activeOnly ? repository.findByOrganizationIdAndActiveTrueOrderByNameAsc(actor.organizationId())
                : repository.findByOrganizationIdOrderByNameAsc(actor.organizationId())).stream().map(this::toResponse).toList();
    }

    public AttendanceCampusResponse create(String actorUserId, AttendanceCampusRequest request) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        String name = normalize(request.name());
        if (repository.findByOrganizationIdAndNameIgnoreCase(actor.organizationId(), name).isPresent()) {
            throw new BusinessException("Campus already exists in this organization");
        }
        LocalDateTime now = LocalDateTime.now();
        try {
            return toResponse(repository.save(AttendanceCampus.builder().organizationId(actor.organizationId()).name(name)
                    .timezone(request.timezone() == null || request.timezone().isBlank() ? "UTC" : request.timezone().trim())
                    .active(true).createdByUserId(actor.userId()).createdAt(now).updatedAt(now).build()));
        } catch (DuplicateKeyException ex) {
            throw new BusinessException("Campus already exists in this organization");
        }
    }

    public AttendanceCampusResponse deactivate(String actorUserId, String campusId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        AttendanceCampus campus = repository.findByIdAndOrganizationId(campusId, actor.organizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Campus not found"));
        campus.setActive(false);
        campus.setUpdatedAt(LocalDateTime.now());
        return toResponse(repository.save(campus));
    }

    public void requireActiveCampus(String organizationId, String name) {
        if (repository.findByOrganizationIdAndNameIgnoreCase(organizationId, normalize(name))
                .filter(AttendanceCampus::isActive).isEmpty()) {
            throw new BusinessException("Campus is not active for this organization");
        }
    }

    private AuthenticatedMyHrUser requireManager(String userId) {
        return authenticatedUserService.require(userId, MANAGER_ROLES, false);
    }
    private String normalize(String value) { return value == null ? "" : value.trim(); }
    private AttendanceCampusResponse toResponse(AttendanceCampus campus) { return new AttendanceCampusResponse(
            campus.getId(), campus.getName(), campus.getTimezone(), campus.isActive(), campus.getCreatedByUserId(), campus.getCreatedAt(), campus.getUpdatedAt()); }
}
