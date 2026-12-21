package com.waypoint.service;

import com.waypoint.entity.User;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.springframework.data.mongodb.core.query.Criteria.where;

@Service
@RequiredArgsConstructor
public class OrganizationAccessService {
    private static final int SUGGESTION_LIMIT = 20;
    private static final Set<UserRole> STAFF = Set.of(UserRole.HR, UserRole.EMPLOYEE);
    private static final Set<UserRole> ADMIN = Set.of(UserRole.COMPANY_ADMIN);
    private static final Set<UserRole> MY_HR = Set.of(UserRole.COMPANY_ADMIN, UserRole.HR, UserRole.EMPLOYEE);

    private final MongoTemplate mongo;
    private final MyHrAuthenticatedUserService authentication;
    private final ReportingAssignmentRepository assignments;
    private final AuditService audit;

    public enum Permission { DIRECTORY_VIEW, DOCUMENT_VIEW, DOCUMENT_DOWNLOAD, TIMESHEET_VIEW, TIMESHEET_REVIEW,
        PAYROLL_READINESS_VIEW, PAYROLL_READINESS_SEND_REMINDERS }
    public enum Scope { ASSIGNED, SELECTED, ORGANIZATION }

    public record Grant(@NotNull Scope scope, @NotNull @Size(max = 250) Set<@NotBlank @Size(max = 100) String> employeeIds) {}
    public record Update(Long version, @NotNull @Size(max = 10) Map<@NotNull Permission, @NotNull @Valid Grant> grants) {}
    public record AccessView(Long version, Map<Permission, Grant> grants, Instant updatedAt, String updatedBy,
                             Map<String, EmployeeOption> selectedEmployees) {}
    public record EmployeeOption(String id, String name, String loginId, UserRole role) {}
    public record DirectoryEntry(String employeeId, String name, String designation, String workEmail) {}
    public record AccessScope(boolean organizationWide, Set<String> employeeIds) {
        public boolean includes(String employeeId) {
            return employeeId != null && (organizationWide || employeeIds.contains(employeeId));
        }
        public boolean empty() {
            return !organizationWide && employeeIds.isEmpty();
        }
    }

    record Key(String organizationId, String userId) {}
    @Document("myhr_organization_access")
    record Policy(@Id Key id, @Version Long version, Map<Permission, Grant> grants,
                  Instant updatedAt, String updatedBy) {}

    public AccessView get(String actorId, String userId) {
        var actor = authentication.require(actorId, ADMIN, false);
        requireTarget(actor.organizationId(), userId);
        return view(find(actor.organizationId(), userId));
    }

    public AccessView update(String actorId, String userId, Update body) {
        var actor = authentication.require(actorId, ADMIN, false);
        var target = requireTarget(actor.organizationId(), userId);
        var previous = find(actor.organizationId(), userId);
        if (!Objects.equals(body.version(), previous == null ? null : previous.version())) throw conflict();
        if (target.getAccountStatus() != AccountStatus.ACTIVE && !body.grants().isEmpty()) {
            throw new BusinessException("Only active accounts can receive additional access.");
        }

        var grants = new EnumMap<Permission, Grant>(Permission.class);
        var selectedIds = new HashSet<String>();
        body.grants().forEach((permission, grant) -> {
            var ids = Set.copyOf(grant.employeeIds());
            if (grant.scope() == Scope.SELECTED ? ids.isEmpty() : !ids.isEmpty()) {
                throw new BusinessException("Provide employee IDs only for selected-employee access.");
            }
            if (ids.contains(userId)) throw new BusinessException("You cannot include the grantee in their own delegation.");
            selectedIds.addAll(ids);
            grants.put(permission, new Grant(grant.scope(), ids));
        });
        if (!selectedIds.isEmpty() && mongo.count(Query.query(where("organizationId").is(actor.organizationId())
                .and("id").in(selectedIds).and("role").in(STAFF)), User.class) != selectedIds.size()) {
            throw new BusinessException("Select employees or HR accounts in your organization.");
        }

        var policy = new Policy(new Key(actor.organizationId(), userId), body.version(), Map.copyOf(grants),
                Instant.now(), actor.userId());
        Policy saved;
        try {
            saved = previous == null ? mongo.insert(policy) : mongo.save(policy);
        } catch (DuplicateKeyException | OptimisticLockingFailureException failure) {
            throw conflict();
        }
        audit.record(AuditEvent.builder().organizationId(actor.organizationId()).actorUserId(actor.userId())
                .actorRole(actor.role()).actionType(AuditActionType.ACCOUNT_UPDATED)
                .entityType("ORGANIZATION_ACCESS").entityId(userId).entityDisplayName(target.getLoginId())
                .description("Updated delegated My HR access").previousValue(previous == null ? Map.of() : previous.grants())
                .updatedValue(saved.grants()).build());
        return view(saved);
    }

    public Set<Permission> capabilities(String actorId) {
        var actor = authentication.require(actorId, MY_HR, false);
        var policy = find(actor.organizationId(), actor.userId());
        return policy == null ? Set.of() : Set.copyOf(policy.grants().keySet());
    }

    public List<EmployeeOption> candidates(String actorId, String search, String excludeUserId) {
        var actor = authentication.require(actorId, ADMIN, false);
        String term = search.strip();
        if (term.length() < 2) return List.of();

        String organizationId = actor.organizationId();
        var loginQuery = Query.query(activeStaff(organizationId).and("id").ne(excludeUserId)
                .and("loginId").regex("^" + Pattern.quote(term), "i"))
                .with(Sort.by("loginId", "id")).limit(SUGGESTION_LIMIT);
        var loginMatches = staffOptions(organizationId, staffUsers(loginQuery));

        var nameTokens = new ArrayList<Criteria>();
        for (String token : term.split("(?U)\\s+")) {
            String word = "(?:^|[\\s\\p{P}])" + Pattern.quote(token);
            nameTokens.add(new Criteria().orOperator(where("firstName").regex(word, "i"),
                    where("lastName").regex(word, "i"), where("name").regex(word, "i")));
        }
        var profileQuery = Query.query(where("organizationId").is(organizationId)
                .and("userId").ne(excludeUserId).andOperator(nameTokens.toArray(Criteria[]::new)))
                .with(Sort.by("firstName", "lastName", "name", "userId")).limit(SUGGESTION_LIMIT * 5);
        var profiles = profiles(profileQuery);
        if (profiles.isEmpty()) return List.copyOf(loginMatches.values());

        var matchingUsers = staffUsers(Query.query(activeStaff(organizationId).and("id").in(profiles.keySet())));
        var usersById = new LinkedHashMap<String, User>();
        matchingUsers.forEach(user -> usersById.put(user.getId(), user));
        for (var profile : profiles.values()) {
            var user = usersById.get(profile.getUserId());
            if (user != null) loginMatches.putIfAbsent(user.getId(), employeeOption(user, profile));
        }
        return loginMatches.values().stream().limit(SUGGESTION_LIMIT).toList();
    }

    private static Criteria activeStaff(String organizationId) {
        return staff(organizationId).and("accountStatus").is(AccountStatus.ACTIVE);
    }

    private static Criteria staff(String organizationId) {
        return where("organizationId").is(organizationId).and("role").in(STAFF);
    }

    private List<User> staffUsers(Query query) {
        query.fields().include("id").include("loginId").include("role");
        return mongo.find(query, User.class);
    }

    Map<String, EmployeeOption> employeeOptions(String organizationId, Set<String> userIds) {
        if (userIds.isEmpty()) return Map.of();
        return staffOptions(organizationId, staffUsers(Query.query(staff(organizationId).and("id").in(userIds))));
    }

    private Map<String, EmployeeOption> staffOptions(String organizationId, List<User> users) {
        var options = new LinkedHashMap<String, EmployeeOption>();
        if (users.isEmpty()) return options;
        var ids = users.stream().map(User::getId).toList();
        var profiles = profiles(Query.query(where("organizationId").is(organizationId).and("userId").in(ids)));
        users.forEach(user -> options.put(user.getId(), employeeOption(user, profiles.get(user.getId()))));
        return options;
    }

    private Map<String, EmployeeProfile> profiles(Query query) {
        query.fields().include("userId").include("name").include("firstName").include("lastName");
        var profiles = new LinkedHashMap<String, EmployeeProfile>();
        mongo.find(query, EmployeeProfile.class).forEach(profile -> profiles.put(profile.getUserId(), profile));
        return profiles;
    }

    private static EmployeeOption employeeOption(User user, EmployeeProfile profile) {
        return new EmployeeOption(user.getId(), DocumentRequestService.displayName(user, profile), user.getLoginId(), user.getRole());
    }

    public AccessScope scope(AuthenticatedMyHrUser actor, Permission permission) {
        return scope(actor, Set.of(permission));
    }

    public boolean hasPermission(AuthenticatedMyHrUser actor, Permission permission) {
        return scope(actor, permission).organizationWide() || !scope(actor, permission).empty();
    }

    public java.util.List<DirectoryEntry> directory(String actorId, int page) {
        var actor = authentication.require(actorId, MY_HR, false);
        var access = scope(actor, Permission.DIRECTORY_VIEW);
        if (access.empty()) return java.util.List.of();
        var criteria = where("organizationId").is(actor.organizationId());
        if (!access.organizationWide()) criteria = criteria.and("userId").in(access.employeeIds());
        var query = Query.query(criteria).with(org.springframework.data.domain.Sort.by("employeeId", "id"))
                .skip((long) page * 25).limit(25);
        query.fields().include("employeeId").include("name").include("firstName").include("lastName")
                .include("designation").include("workEmail");
        return mongo.find(query, EmployeeProfile.class).stream().map(profile -> new DirectoryEntry(
                profile.getEmployeeId(), profile.getName() == null || profile.getName().isBlank()
                ? java.util.stream.Stream.of(profile.getFirstName(), profile.getLastName())
                        .filter(Objects::nonNull).collect(Collectors.joining(" ")) : profile.getName(),
                profile.getDesignation(), profile.getWorkEmail())).toList();
    }

    public AccessScope scope(AuthenticatedMyHrUser actor, Set<Permission> permissions) {
        if (!STAFF.contains(actor.role())) return new AccessScope(false, Set.of());
        var policy = find(actor.organizationId(), actor.userId());
        if (policy == null) return new AccessScope(false, Set.of());
        var ids = new HashSet<String>();
        Set<String> direct = null;
        for (var permission : permissions) {
            var grant = policy.grants().get(permission);
            if (grant == null) continue;
            switch (grant.scope()) {
                case ORGANIZATION -> { return new AccessScope(true, Set.of()); }
                case SELECTED -> ids.addAll(grant.employeeIds());
                case ASSIGNED -> {
                    if (direct == null) direct = assignments
                            .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                                    actor.organizationId(), actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                            .stream().filter(assignment -> actor.organizationId().equals(assignment.getOrganizationId()))
                            .map(assignment -> assignment.getEmployeeUserId()).filter(Objects::nonNull)
                            .collect(Collectors.toSet());
                    ids.addAll(direct);
                }
            }
        }
        ids.remove(actor.userId());
        return new AccessScope(false, Set.copyOf(ids));
    }

    private User requireTarget(String organizationId, String userId) {
        var target = mongo.findOne(Query.query(where("id").is(userId)
                .and("organizationId").is(organizationId).and("role").in(STAFF)), User.class);
        if (target == null) throw new ResourceNotFoundException("Employee account not found");
        return target;
    }

    private Policy find(String organizationId, String userId) {
        return mongo.findById(new Key(organizationId, userId), Policy.class);
    }

    private AccessView view(Policy policy) {
        if (policy == null) return new AccessView(null, Map.of(), null, null, Map.of());
        var selected = policy.grants().values().stream().flatMap(grant -> grant.employeeIds().stream()).collect(Collectors.toSet());
        return new AccessView(policy.version(), policy.grants(), policy.updatedAt(), policy.updatedBy(),
                employeeOptions(policy.id().organizationId(), selected));
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Access changed. Reload it before saving.");
    }
}
