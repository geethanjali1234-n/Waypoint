package com.waypoint.service;

import com.waypoint.dto.myhr.AttendanceManualTapOutRequest;
import com.waypoint.dto.myhr.AttendanceTapInRequest;
import com.waypoint.entity.*;
import com.waypoint.enums.*;
import com.waypoint.exception.BusinessException;
import com.waypoint.repository.*;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AttendanceSessionServiceTest {
    @Mock AttendanceSessionRepository sessions; @Mock AttendanceCorrectionAuditRepository audits;
    @Mock AttendanceRepresentativeAssignmentService assignments; @Mock AttendanceCampusRepository campuses;
    @Mock AttendanceInsightPermissionService insightPermissions;
    @Mock EmployeeProfileRepository profiles; @Mock UserRepository users; @Mock MyHrAuthenticatedUserService auth;
    @Mock org.springframework.data.mongodb.core.MongoTemplate mongo;
    AttendanceSessionService service;
    @BeforeEach void setUp(){ service=new AttendanceSessionService(sessions,audits,assignments,insightPermissions,campuses,profiles,users,auth,mongo); }

    @Test void tapInRequiresRepresentativeAssignment(){
        when(auth.require(eq("rep"), anySet(), eq(false))).thenReturn(actor("rep", UserRole.EMPLOYEE));
        when(assignments.requireActiveAssignment("rep","org")).thenThrow(new BusinessException("not assigned"));
        assertThatThrownBy(() -> service.tapIn("rep", new AttendanceTapInRequest("emp","TCS","Austin"))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(sessions);
    }

    @Test void duplicateOpenSessionIsConvertedToBusinessError(){
        when(auth.require(eq("rep"), anySet(), eq(false))).thenReturn(actor("rep", UserRole.EMPLOYEE));
        when(assignments.requireActiveAssignment("rep","org")).thenReturn(AttendanceRepresentativeAssignment.builder().vendorName("TCS").campusName("Austin").build());
        when(users.findById("emp")).thenReturn(Optional.of(User.builder().id("emp").organizationId("org").role(UserRole.EMPLOYEE).build()));
        when(profiles.findByUserId("emp")).thenReturn(Optional.of(EmployeeProfile.builder().userId("emp").employeeId("E1").name("Employee").build()));
        when(campuses.findByOrganizationIdAndNameIgnoreCase("org","Austin")).thenReturn(Optional.of(AttendanceCampus.builder().name("Austin").active(true).build()));
        when(sessions.save(any())).thenThrow(new org.springframework.dao.DuplicateKeyException("duplicate"));
        assertThatThrownBy(() -> service.tapIn("rep", new AttendanceTapInRequest("emp","TCS","Austin"))).isInstanceOf(BusinessException.class).hasMessageContaining("open");
    }

    @Test void manualTapOutPersistsCorrectionAudit(){
        when(auth.require(eq("hr"), anySet(), eq(false))).thenReturn(actor("hr", UserRole.HR));
        Instant in=Instant.parse("2026-12-07T14:00:00Z"); AttendanceSession s=AttendanceSession.builder().id("s1").organizationId("org").employeeUserId("emp").tapInAt(in).status(AttendanceSessionStatus.OPEN).build();
        when(sessions.findByIdAndOrganizationId("s1","org")).thenReturn(Optional.of(s)); when(mongo.findAndModify(any(), any(), eq(AttendanceSession.class))).thenReturn(s);
        service.tapOut("hr","s1",true,new AttendanceManualTapOutRequest(Instant.parse("2026-12-07T15:00:00Z"),"Forgot to tap out"));
        verify(audits).save(any(AttendanceCorrectionAudit.class));
    }

    private AuthenticatedMyHrUser actor(String id, UserRole role){return new AuthenticatedMyHrUser(id,"login","mail",role,"org",AccountStatus.ACTIVE,false);}
}
