package com.waypoint.service;

import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.User;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.UserRole;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.service.OrganizationAccessService.EmployeeOption;
import com.waypoint.service.OrganizationAccessService.Grant;
import com.waypoint.service.OrganizationAccessService.Key;
import com.waypoint.service.OrganizationAccessService.Permission;
import com.waypoint.service.OrganizationAccessService.Policy;
import com.waypoint.service.OrganizationAccessService.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Wavy's own read-only view of the delegated access grants. {@link OrganizationAccessService} stays the authority: who a
 * grant covers comes from its {@code scope}. Nothing here writes, and no other module uses it.
 */
@Service
@RequiredArgsConstructor
public class WavyAccessReader {
    private static final Set<UserRole> STAFF = Set.of(UserRole.HR, UserRole.EMPLOYEE);
    private static final Set<UserRole> ADMIN = Set.of(UserRole.COMPANY_ADMIN);
    private static final Set<UserRole> MY_HR = Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);

    private final MongoTemplate mongo;
    private final MyHrAuthenticatedUserService authentication;
    private final ReportingAssignmentRepository assignments;
    private final OrganizationAccessService access;

    public record PolicySummary(String userId, String name, String loginId, UserRole role,
                                Map<Permission, Grant> grants, Map<String, EmployeeOption> selectedEmployees,
                                Instant updatedAt, String updatedBy, String updatedByName) {}

    /**
     * Authoritative read-only listing of every account in the organization that currently holds additional
     * organization access grants and their exact scopes. Available to Company Admin only.
     */
    public List<PolicySummary> listPoliciesForAdmin(String actorId) {
        var actor = authentication.require(actorId, ADMIN, false);
        var policies = mongo.find(Query.query(where("_id.organizationId").is(actor.organizationId())), Policy.class)
                .stream()
                .filter(policy -> policy != null && policy.id() != null && policy.id().userId() != null
                        && policy.grants() != null && !policy.grants().isEmpty())
                .toList();
        if (policies.isEmpty()) return List.of();
        var granteeIds = policies.stream().map(policy -> policy.id().userId()).collect(Collectors.toSet());
        var selectedIds = policies.stream()
                .flatMap(policy -> policy.grants().values().stream())
                .filter(Objects::nonNull)
                .flatMap(grant -> grant.employeeIds() == null ? java.util.stream.Stream.empty() : grant.employeeIds().stream())
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        var allStaffIds = new HashSet<String>(granteeIds);
        allStaffIds.addAll(selectedIds);
        var staffMap = access.employeeOptions(actor.organizationId(), allStaffIds);
        var updatedByIds = policies.stream().map(Policy::updatedBy).filter(Objects::nonNull).collect(Collectors.toSet());
        var updatedByNames = displayNames(actor.organizationId(), updatedByIds);
        return policies.stream()
                .map(policy -> {
                    String userId = policy.id().userId();
                    var grantee = staffMap.get(userId);
                    var selected = new LinkedHashMap<String, EmployeeOption>();
                    policy.grants().values().stream().filter(Objects::nonNull)
                            .flatMap(grant -> grant.employeeIds() == null
                                    ? java.util.stream.Stream.<String>empty() : grant.employeeIds().stream())
                            .forEach(empId -> {
                                var opt = staffMap.get(empId);
                                if (opt != null) selected.put(empId, opt);
                            });
                    return new PolicySummary(userId,
                            grantee == null ? null : grantee.name(),
                            grantee == null ? null : grantee.loginId(),
                            grantee == null ? null : grantee.role(),
                            Map.copyOf(policy.grants()),
                            Map.copyOf(selected),
                            policy.updatedAt(),
                            policy.updatedBy(),
                            policy.updatedBy() == null ? null : updatedByNames.get(policy.updatedBy()));
                })
                .sorted(java.util.Comparator
                        .comparing((PolicySummary summary) -> summary.name() == null ? "" : summary.name(),
                                String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(PolicySummary::userId))
                .toList();
    }

    /**
     * The signed-in user's own current effective additional organization access grants and scopes.
     */
    public PolicySummary ownAccess(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        if (!STAFF.contains(actor.role())) {
            return new PolicySummary(actor.userId(), null, null, actor.role(), Map.of(), Map.of(), null, null, null);
        }
        var policy = find(actor.organizationId(), actor.userId());
        if (policy == null || policy.grants() == null || policy.grants().isEmpty()) {
            return new PolicySummary(actor.userId(), null, null, actor.role(), Map.of(), Map.of(), null, null, null);
        }
        var selectedIds = policy.grants().values().stream().filter(Objects::nonNull)
                .flatMap(grant -> grant.employeeIds() == null
                        ? java.util.stream.Stream.<String>empty() : grant.employeeIds().stream())
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        var selected = access.employeeOptions(actor.organizationId(), selectedIds);
        String updatedByName = policy.updatedBy() == null ? null
                : displayNames(actor.organizationId(), Set.of(policy.updatedBy())).get(policy.updatedBy());
        return new PolicySummary(actor.userId(), null, null, actor.role(),
                Map.copyOf(policy.grants()), Map.copyOf(selected),
                policy.updatedAt(), policy.updatedBy(), updatedByName);
    }

    /**
     * Deterministic fingerprint of the actor's current effective delegated grants and scopes. Any grant addition,
     * modification (upgrade/downgrade or scope change), or revocation produces a different set so conversation
     * replay never carries stale permission conclusions across turns.
     */
    public Set<String> accessFingerprint(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        if (!STAFF.contains(actor.role())) return Set.of();
        var policy = find(actor.organizationId(), actor.userId());
        if (policy == null || policy.grants() == null || policy.grants().isEmpty()) {
            return Set.of("grant:NONE");
        }
        var keys = new HashSet<String>();
        Set<String> direct = null;
        for (var entry : policy.grants().entrySet()) {
            var permission = entry.getKey();
            var grant = entry.getValue();
            if (permission == null || grant == null || grant.scope() == null) continue;
            keys.add("grant:" + permission.name() + ":" + grant.scope().name());
            if (grant.scope() == Scope.SELECTED && grant.employeeIds() != null) {
                for (String empId : grant.employeeIds()) {
                    if (empId != null && !actor.userId().equals(empId)) {
                        keys.add("grant:" + permission.name() + ":SELECTED:" + empId);
                    }
                }
            } else if (grant.scope() == Scope.ASSIGNED) {
                if (direct == null) {
                    direct = assignments
                            .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                                    actor.organizationId(), actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                            .stream().filter(assignment -> actor.organizationId().equals(assignment.getOrganizationId()))
                            .map(assignment -> assignment.getEmployeeUserId()).filter(Objects::nonNull)
                            .collect(Collectors.toSet());
                }
                for (String empId : direct) {
                    if (!actor.userId().equals(empId)) {
                        keys.add("grant:" + permission.name() + ":ASSIGNED:" + empId);
                    }
                }
            }
        }
        return keys.isEmpty() ? Set.of("grant:NONE") : Set.copyOf(keys);
    }

    private Map<String, String> displayNames(String organizationId, Set<String> userIds) {
        if (userIds.isEmpty()) return Map.of();
        var query = Query.query(where("organizationId").is(organizationId).and("id").in(userIds));
        query.fields().include("id").include("loginId").include("role");
        var users = mongo.find(query, User.class);
        if (users.isEmpty()) return Map.of();
        var profileQuery = Query.query(where("organizationId").is(organizationId).and("userId").in(userIds));
        var profiles = mongo.find(profileQuery, EmployeeProfile.class).stream()
                .collect(Collectors.toMap(EmployeeProfile::getUserId, profile -> profile, (first, second) -> first));
        var names = new LinkedHashMap<String, String>();
        users.forEach(user -> names.put(user.getId(), DocumentRequestService.displayName(user, profiles.get(user.getId()))));
        return names;
    }

    public record DelegatedDirectoryRecord(String userId, String employeeId, String name, String designation, String workEmail) {}

    public List<DelegatedDirectoryRecord> delegatedDirectoryAll(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        var scope = access.scope(actor, Permission.DIRECTORY_VIEW);
        if (scope.empty()) return List.of();
        var criteria = where("organizationId").is(actor.organizationId());
        if (!scope.organizationWide()) criteria = criteria.and("userId").in(scope.employeeIds());
        var query = Query.query(criteria).with(Sort.by("employeeId", "id"));
        query.fields().include("userId").include("employeeId").include("name").include("firstName").include("lastName")
                .include("designation").include("workEmail");
        return mongo.find(query, EmployeeProfile.class).stream().map(profile -> new DelegatedDirectoryRecord(
                profile.getUserId(), profile.getEmployeeId(),
                profile.getName() == null || profile.getName().isBlank()
                        ? java.util.stream.Stream.of(profile.getFirstName(), profile.getLastName())
                                .filter(Objects::nonNull).collect(Collectors.joining(" ")) : profile.getName(),
                profile.getDesignation(), profile.getWorkEmail())).toList();
    }

    /** Everyone any of the user's grants covers, so Wavy can recognise their names. */
    public List<EmployeeOption> delegatedHandlePeople(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        var scope = access.scope(actor, Set.of(
                Permission.DIRECTORY_VIEW, Permission.DOCUMENT_VIEW, Permission.DOCUMENT_DOWNLOAD,
                Permission.TIMESHEET_VIEW, Permission.TIMESHEET_REVIEW, Permission.PAYROLL_READINESS_VIEW));
        if (scope.empty()) return List.of();
        if (!scope.organizationWide()) {
            return List.copyOf(access.employeeOptions(actor.organizationId(), scope.employeeIds()).values());
        }
        var ids = mongo.find(Query.query(where("organizationId").is(actor.organizationId())
                        .and("role").in(STAFF).and("id").ne(actor.userId())), User.class).stream()
                .map(User::getId).toList();
        if (ids.isEmpty()) return List.of();
        var people = access.employeeOptions(actor.organizationId(), Set.copyOf(ids));
        return ids.stream().map(people::get).filter(Objects::nonNull).toList();
    }

    private Policy find(String organizationId, String userId) {
        return mongo.findById(new Key(organizationId, userId), Policy.class);
    }
}
