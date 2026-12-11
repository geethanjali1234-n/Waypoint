package com.waypoint.service;

import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.NoOpDbRefResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.waypoint.service.OrganizationAccessService.Permission.*;
import static com.waypoint.service.OrganizationAccessService.Scope.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrganizationAccessServiceTest {
    @Mock MongoTemplate mongo;
    @Mock MyHrAuthenticatedUserService authentication;
    @Mock ReportingAssignmentRepository assignments;
    @Mock AuditService audit;
    @InjectMocks OrganizationAccessService service;

    @Test
    void mapsTenantKeyVersionAndGrantsToMongo() throws Exception {
        var context = new MongoMappingContext();
        var converter = new MappingMongoConverter(NoOpDbRefResolver.INSTANCE, context);
        context.setSimpleTypeHolder(converter.getCustomConversions().getSimpleTypeHolder());
        context.afterPropertiesSet();
        converter.afterPropertiesSet();
        var key = new OrganizationAccessService.Key("org", "staff");
        var grants = Map.of(DOCUMENT_VIEW, new OrganizationAccessService.Grant(SELECTED, Set.of("emp")));
        var policy = new OrganizationAccessService.Policy(key, 2L, grants, Instant.now(), "admin");
        var bson = new org.bson.Document();
        converter.write(policy, bson);

        assertThat(bson.get("_id", org.bson.Document.class))
                .containsEntry("organizationId", "org").containsEntry("userId", "staff");
        assertThat(converter.read(OrganizationAccessService.Policy.class, bson).grants()).isEqualTo(grants);
        assertThat(converter.read(OrganizationAccessService.Policy.class, bson).version()).isEqualTo(2L);
    }

    @Test
    void checksTenantScopedGrantsAfreshForEveryRequest() {
        var actor = mock(MyHrAuthenticatedUserService.AuthenticatedMyHrUser.class);
        when(actor.userId()).thenReturn("staff");
        when(actor.organizationId()).thenReturn("org");
        when(actor.role()).thenReturn(UserRole.EMPLOYEE);
        var key = new OrganizationAccessService.Key("org", "staff");
        when(mongo.findById(key, OrganizationAccessService.Policy.class)).thenReturn(
                new OrganizationAccessService.Policy(key, 1L, Map.of(
                        DOCUMENT_VIEW, new OrganizationAccessService.Grant(SELECTED, Set.of("emp"))),
                        Instant.now(), "admin"),
                new OrganizationAccessService.Policy(key, 2L, Map.of(), Instant.now(), "admin"));

        assertThat(service.scope(actor, DOCUMENT_VIEW).employeeIds()).containsExactly("emp");
        assertThat(service.scope(actor, DOCUMENT_VIEW).empty()).isTrue();
        verify(mongo, times(2)).findById(key, OrganizationAccessService.Policy.class);
    }

    @Test
    void keepsDocumentPreviewAndDownloadSeparate() {
        var actor = mock(MyHrAuthenticatedUserService.AuthenticatedMyHrUser.class);
        when(actor.userId()).thenReturn("hr");
        when(actor.organizationId()).thenReturn("org");
        when(actor.role()).thenReturn(UserRole.HR);
        var key = new OrganizationAccessService.Key("org", "hr");
        when(mongo.findById(key, OrganizationAccessService.Policy.class)).thenReturn(
                new OrganizationAccessService.Policy(key, 1L, Map.of(
                        DOCUMENT_VIEW, new OrganizationAccessService.Grant(ORGANIZATION, Set.of()),
                        DOCUMENT_DOWNLOAD, new OrganizationAccessService.Grant(SELECTED, Set.of("emp"))),
                        Instant.now(), "admin"));

        assertThat(service.scope(actor, DOCUMENT_VIEW).includes("other")).isTrue();
        assertThat(service.scope(actor, DOCUMENT_DOWNLOAD).includes("other")).isFalse();
        assertThat(service.scope(actor, DOCUMENT_DOWNLOAD).includes("emp")).isTrue();
    }

    @Test
    void rejectsGrantToAccountOutsideAdminOrganization() {
        authorizeAdmin();
        assertThatThrownBy(() -> service.update("admin", "foreign",
                new OrganizationAccessService.Update(null, Map.of())))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(mongo).findOne(argThat(query -> "org".equals(query.getQueryObject().get("organizationId"))
                && "foreign".equals(query.getQueryObject().get("id"))), eq(User.class));
        verifyNoInteractions(audit);
    }

    @Test
    void rejectsForeignSelectedEmployees() {
        authorizeAdmin();
        when(mongo.findOne(any(Query.class), eq(User.class)))
                .thenReturn(User.builder().accountStatus(AccountStatus.ACTIVE).build());
        assertThatThrownBy(() -> service.update("admin", "staff", new OrganizationAccessService.Update(null, Map.of(
                TIMESHEET_VIEW, new OrganizationAccessService.Grant(SELECTED, Set.of("foreign"))))))
                .isInstanceOf(BusinessException.class);
        verify(mongo).count(argThat(query -> "org".equals(query.getQueryObject().get("organizationId"))), eq(User.class));
        verifyNoInteractions(audit);
    }

    @Test
    void rejectsStaleChanges() {
        authorizeAdmin();
        when(mongo.findOne(any(Query.class), eq(User.class))).thenReturn(User.builder().build());
        var key = new OrganizationAccessService.Key("org", "staff");
        when(mongo.findById(key, OrganizationAccessService.Policy.class))
                .thenReturn(new OrganizationAccessService.Policy(key, 2L, Map.of(), Instant.now(), "admin"));
        assertThatThrownBy(() -> service.update("admin", "staff", new OrganizationAccessService.Update(1L, Map.of())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        verifyNoInteractions(audit);
    }

    @Test
    void suggestsActiveEmployeesByPartialNameAndScopesEveryLookupToTheOrganization() {
        authorizeAdmin();
        var match = User.builder().id("emp").loginId("EMP013").role(UserRole.EMPLOYEE).build();
        when(mongo.find(any(Query.class), eq(User.class))).thenReturn(List.of(), List.of(match));
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenReturn(List.of(
                EmployeeProfile.builder().userId("emp").firstName("Ana").lastName("Garcia").build(),
                EmployeeProfile.builder().userId("former").firstName("Anabel").lastName("Garrison").build()));

        assertThat(service.candidates("admin", "An Gar", "grantee"))
                .containsExactly(new OrganizationAccessService.EmployeeOption("emp", "Ana Garcia", "EMP013", UserRole.EMPLOYEE));
        var query = ArgumentCaptor.forClass(Query.class);
        verify(mongo, times(2)).find(query.capture(), eq(User.class));
        assertThat(query.getAllValues()).allSatisfy(value -> assertThat(value.getQueryObject())
                .containsEntry("organizationId", "org").containsEntry("accountStatus", AccountStatus.ACTIVE));
        assertThat(query.getAllValues().getFirst().getLimit()).isEqualTo(20);
        assertThat(query.getAllValues().getFirst().getQueryObject().get("id").toString()).contains("grantee");
        verify(mongo).find(query.capture(), eq(EmployeeProfile.class));
        assertThat(query.getValue().getQueryObject()).containsEntry("organizationId", "org");
        assertThat(query.getValue().getQueryObject().toString()).contains("firstName", "lastName", "An", "Gar");
        assertThat(query.getValue().getLimit()).isEqualTo(100);
    }

    @Test
    void suggestsMatchingLoginIdsWithProfileNames() {
        authorizeAdmin();
        var match = User.builder().id("emp").loginId("EMP013").role(UserRole.EMPLOYEE).build();
        when(mongo.find(any(Query.class), eq(User.class))).thenReturn(List.of(match));
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenReturn(
                List.of(EmployeeProfile.builder().userId("emp").name("Ana Garcia").build()), List.of());

        assertThat(service.candidates("admin", "EMP01", "grantee"))
                .containsExactly(new OrganizationAccessService.EmployeeOption("emp", "Ana Garcia", "EMP013", UserRole.EMPLOYEE));
    }

    @Test
    void resolvesPreviouslySelectedNamesWhenAdminReopensTheGrant() {
        authorizeAdmin();
        when(mongo.findOne(any(Query.class), eq(User.class))).thenReturn(User.builder().build());
        var key = new OrganizationAccessService.Key("org", "staff");
        when(mongo.findById(key, OrganizationAccessService.Policy.class)).thenReturn(
                new OrganizationAccessService.Policy(key, 2L, Map.of(
                        DIRECTORY_VIEW, new OrganizationAccessService.Grant(SELECTED, Set.of("emp"))), Instant.now(), "admin"));
        when(mongo.find(any(Query.class), eq(User.class))).thenReturn(
                List.of(User.builder().id("emp").loginId("EMP013").role(UserRole.EMPLOYEE).build()));
        when(mongo.find(any(Query.class), eq(EmployeeProfile.class))).thenReturn(
                List.of(EmployeeProfile.builder().userId("emp").name("Ana Garcia").build()));

        assertThat(service.get("admin", "staff").selectedEmployees().get("emp").name()).isEqualTo("Ana Garcia");
    }

    private void authorizeAdmin() {
        var actor = mock(MyHrAuthenticatedUserService.AuthenticatedMyHrUser.class);
        when(actor.organizationId()).thenReturn("org");
        when(authentication.require("admin", Set.of(UserRole.COMPANY_ADMIN), false)).thenReturn(actor);
    }
}
