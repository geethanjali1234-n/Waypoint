package com.waypoint.service;

import com.waypoint.entity.AttendanceInsightPermission;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.repository.AttendanceInsightPermissionRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.LocalDate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AttendanceInsightPermissionServiceTest {
    @Mock AttendanceInsightPermissionRepository repo;
    @Mock UserRepository users;
    @Mock MyHrAuthenticatedUserService auth;

    AttendanceInsightPermissionService service;

    @BeforeEach void setUp() { service = new AttendanceInsightPermissionService(repo, users, auth); }

    @Test void hrCanGrantListAndRevokePermission() {
        when(auth.require(eq("hr"), anySet(), eq(false))).thenReturn(actor("hr", UserRole.HR));
        when(users.findById("emp")).thenReturn(Optional.of(com.waypoint.entity.User.builder().id("emp").organizationId("org").role(UserRole.EMPLOYEE).build()));
        when(repo.save(any())).thenAnswer(i -> { var p = i.getArgument(0, AttendanceInsightPermission.class); p.setId("p1"); return p; });
        var granted = service.grant("hr", new com.waypoint.dto.myhr.AttendanceInsightPermissionRequest("emp", "TCS", "Austin", LocalDate.now(), null));
        assertThat(granted.employeeUserId()).isEqualTo("emp");
        when(repo.findByOrganizationIdOrderByCreatedAtDesc("org")).thenReturn(List.of(AttendanceInsightPermission.builder().id("p1").organizationId("org").employeeUserId("emp").vendorName("TCS").campusName("Austin").active(true).build()));
        assertThat(service.list("hr")).hasSize(1);
        when(repo.findByIdAndOrganizationId("p1", "org")).thenAnswer(i -> Optional.of(AttendanceInsightPermission.builder().id("p1").organizationId("org").active(true).build()));
        assertThat(service.revoke("hr", "p1").active()).isFalse();
        verify(repo, atLeast(2)).save(any(AttendanceInsightPermission.class));
    }

    @Test void normalEmployeeCannotManagePermissions() {
        when(auth.require(eq("emp"), anySet(), eq(false))).thenThrow(new ForbiddenException("forbidden"));
        assertThatThrownBy(() -> service.list("emp")).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> service.grant("emp", new com.waypoint.dto.myhr.AttendanceInsightPermissionRequest("x", "TCS", "Austin", null, null))).isInstanceOf(ForbiddenException.class);
    }

    @Test void employeeGetsOnlyActiveCurrentMatchingScope() {
        when(auth.require(eq("emp"), anySet(), eq(false))).thenReturn(actor("emp", UserRole.EMPLOYEE));
        var permission = AttendanceInsightPermission.builder().employeeUserId("emp").organizationId("org").vendorName("TCS").campusName("Austin").active(true).effectiveFrom(LocalDate.now().minusDays(1)).effectiveTo(LocalDate.now().plusDays(1)).build();
        when(repo.findByEmployeeUserIdAndOrganizationIdAndActiveTrue("emp", "org")).thenReturn(List.of(permission));
        assertThat(service.allowed("emp", "org", "TCS", "Austin")).isTrue();
        assertThat(service.allowed("emp", "org", "Other", "Austin")).isFalse();
        assertThat(service.allowed("emp", "org", "TCS", "Dallas")).isFalse();
    }

    @Test void expiredRevokedAndRepresentativeWithoutPermissionAreDenied() {
        when(auth.require(eq("rep"), anySet(), eq(false))).thenReturn(actor("rep", UserRole.EMPLOYEE));
        when(repo.findByEmployeeUserIdAndOrganizationIdAndActiveTrue("rep", "org")).thenReturn(List.of(
                AttendanceInsightPermission.builder().active(true).vendorName("TCS").campusName("Austin").effectiveTo(LocalDate.now().minusDays(1)).build()));
        assertThat(service.allowed("rep", "org", "TCS", "Austin")).isFalse();
        when(repo.findByEmployeeUserIdAndOrganizationIdAndActiveTrue("rep", "org")).thenReturn(List.of());
        assertThat(service.allowed("rep", "org", "TCS", "Austin")).isFalse();
    }

    @Test void organizationIsolationAndHrGlobalAccessAreEnforced() {
        when(auth.require(eq("emp"), anySet(), eq(false))).thenReturn(actor("emp", UserRole.EMPLOYEE));
        assertThat(service.allowed("emp", "other-org", "TCS", "Austin")).isFalse();
        when(auth.require(eq("hr"), anySet(), eq(false))).thenReturn(actor("hr", UserRole.HR));
        assertThat(service.allowed("hr", "org", "Any vendor", "Any campus")).isTrue();
    }

    private AuthenticatedMyHrUser actor(String id, UserRole role) { return new AuthenticatedMyHrUser(id, "login", "mail", role, "org", AccountStatus.ACTIVE, false); }
}
