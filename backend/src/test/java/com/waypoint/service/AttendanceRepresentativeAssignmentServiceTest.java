package com.waypoint.service;

import com.waypoint.dto.myhr.AttendanceRepresentativeAssignmentRequest;
import com.waypoint.entity.AttendanceRepresentativeAssignment;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.repository.AttendanceRepresentativeAssignmentRepository;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AttendanceRepresentativeAssignmentServiceTest {
    @Mock AttendanceRepresentativeAssignmentRepository assignmentRepository;
    @Mock UserRepository userRepository;
    @Mock EmployeeProfileRepository employeeProfileRepository;
    @Mock AttendanceCampusService campusService;
    @Mock MyHrAuthenticatedUserService authenticatedUserService;

    private AttendanceRepresentativeAssignmentService service;

    @BeforeEach
    void setUp() {
        service = new AttendanceRepresentativeAssignmentService(assignmentRepository, userRepository,
                employeeProfileRepository, campusService, authenticatedUserService);
    }

    @Test
    void onlyHrAndAdminCanCreateAssignments() {
        when(authenticatedUserService.require(eq("employee-1"), anySet(), eq(false)))
                .thenThrow(new com.waypoint.exception.ForbiddenException("no"));

        assertThatThrownBy(() -> service.create("employee-1",
                new AttendanceRepresentativeAssignmentRequest("rep-1", "TCS", "Austin", null, null)))
                .isInstanceOf(com.waypoint.exception.ForbiddenException.class);
        verify(userRepository, never()).findById(any());
    }

    @Test
    void rejectsCrossOrganizationRepresentative() {
        actor("admin-1", UserRole.COMPANY_ADMIN);
        when(userRepository.findById("rep-1")).thenReturn(Optional.of(user("rep-1", "org-2")));

        assertThatThrownBy(() -> service.create("admin-1",
                new AttendanceRepresentativeAssignmentRequest("rep-1", "TCS", "Austin", null, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("your organization");
    }

    @Test
    void rejectsOverlappingAssignmentForSameRepresentativeAndCampus() {
        actor("admin-1", UserRole.HR);
        when(userRepository.findById("rep-1")).thenReturn(Optional.of(user("rep-1", "org-1")));
        when(employeeProfileRepository.findByUserId("rep-1")).thenReturn(Optional.of(EmployeeProfile.builder().userId("rep-1").employeeId("E1").name("Rep One").build()));
        AttendanceRepresentativeAssignment existing = AttendanceRepresentativeAssignment.builder()
                .representativeUserId("rep-1").organizationId("org-1").campusName("Austin")
                .vendorName("Wipro").active(true).effectiveFrom(LocalDate.of(2026, 12, 1)).effectiveTo(null).build();
        when(assignmentRepository.findByRepresentativeUserIdAndOrganizationIdAndActiveTrueAndCampusNameIgnoreCase("rep-1", "org-1", "Austin"))
                .thenReturn(List.of(existing));

        assertThatThrownBy(() -> service.create("admin-1",
                new AttendanceRepresentativeAssignmentRequest("rep-1", "TCS", "Austin", LocalDate.of(2026, 12, 7), null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("overlapping");
        verify(assignmentRepository, never()).save(any());
    }

    @Test
    void deactivationPreservesAssignmentAndMarksItInactive() {
        actor("admin-1", UserRole.COMPANY_ADMIN);
        AttendanceRepresentativeAssignment assignment = AttendanceRepresentativeAssignment.builder()
                .id("assignment-1").organizationId("org-1").representativeUserId("rep-1")
                .vendorName("TCS").campusName("Austin").active(true).effectiveFrom(LocalDate.now()).build();
        when(assignmentRepository.findByIdAndOrganizationId("assignment-1", "org-1")).thenReturn(Optional.of(assignment));
        when(assignmentRepository.save(assignment)).thenReturn(assignment);
        when(userRepository.findById("rep-1")).thenReturn(Optional.of(user("rep-1", "org-1")));
        when(employeeProfileRepository.findByUserId("rep-1")).thenReturn(Optional.of(EmployeeProfile.builder().userId("rep-1").name("Rep One").build()));

        service.deactivate("admin-1", "assignment-1");

        assertThat(assignment.getActive()).isFalse();
        assertThat(assignment.getId()).isEqualTo("assignment-1");
        verify(assignmentRepository).save(assignment);
    }

    @Test
    void consoleContextRequiresAnActiveEffectiveAssignment() {
        when(authenticatedUserService.require(eq("rep-1"), anySet(), eq(false)))
                .thenReturn(new AuthenticatedMyHrUser("rep-1", "REP1", "rep@test", UserRole.EMPLOYEE, "org-1", AccountStatus.ACTIVE, false));
        when(assignmentRepository.findByRepresentativeUserIdAndOrganizationIdAndActiveTrue("rep-1", "org-1"))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.requireActiveAssignment("rep-1", "org-1"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("not assigned");
    }

    private void actor(String userId, UserRole role) {
        when(authenticatedUserService.require(eq(userId), anySet(), eq(false)))
                .thenReturn(new AuthenticatedMyHrUser(userId, "ACTOR", "actor@test", role, "org-1", AccountStatus.ACTIVE, false));
    }

    private User user(String id, String organizationId) {
        return User.builder().id(id).loginId(id).email(id + "@test").organizationId(organizationId)
                .role(UserRole.EMPLOYEE).accountStatus(AccountStatus.ACTIVE).build();
    }
}
