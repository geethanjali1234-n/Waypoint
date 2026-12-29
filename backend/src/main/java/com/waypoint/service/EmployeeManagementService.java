package com.waypoint.service;

import com.waypoint.dto.myhr.ChangeReportingManagerRequest;
import com.waypoint.dto.myhr.EligibleReportingManagerResponse;
import com.waypoint.dto.myhr.EmployeeDetailResponse;
import com.waypoint.dto.myhr.EmployeeDirectReportItem;
import com.waypoint.dto.myhr.EmployeeSummaryResponse;
import com.waypoint.dto.myhr.LoginEmailStatus;
import com.waypoint.dto.myhr.MyHrOwnProfileResponse;
import com.waypoint.dto.myhr.ReportingAssignmentHistoryItem;
import com.waypoint.dto.myhr.ReportingManagerRef;
import com.waypoint.dto.myhr.UpdateEmployeeProfileRequest;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.Organization;
import com.waypoint.entity.OrganizationSettings;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.NotificationType;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.exception.ForbiddenException;
import com.waypoint.exception.ResourceNotFoundException;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.OrganizationRepository;
import com.waypoint.repository.OrganizationSettingsRepository;
import com.waypoint.repository.ReportingAssignmentRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import com.waypoint.security.MyHrAuthenticatedUserService.AuthenticatedMyHrUser;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class EmployeeManagementService {

    private static final Logger log = LoggerFactory.getLogger(EmployeeManagementService.class);
    private static final Set<UserRole> MANAGER_ROLES = Set.of(UserRole.HR, UserRole.COMPANY_ADMIN);
    // Package-visible: the organization's Authorized Signature is the Company
    // Admin's own Profile signature (AuthorizedSignatureService).
    static final String USER_SIGNATURE_SUBDIRECTORY = "user-signatures";
    private static final Set<UserRole> SELF_SERVICE_ROLES =
            Set.of(UserRole.COMPANY_ADMIN, UserRole.EMPLOYEE, UserRole.HR);

    private final UserRepository userRepository;
    private final EmployeeProfileRepository employeeProfileRepository;
    private final OrganizationRepository organizationRepository;
    private final ReportingAssignmentRepository reportingAssignmentRepository;
    private final ReportingAssignmentService reportingAssignmentService;
    private final MyHrAuthenticatedUserService authenticatedUserService;
    private final AuditService auditService;
    private final InAppNotificationService inAppNotificationService;
    private final FileStorageService fileStorageService;
    private final OrganizationSettingsRepository organizationSettingsRepository;

    public List<EmployeeSummaryResponse> list(String actorUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);

        List<User> people = actor.role() == UserRole.HR
                ? directReportUsers(actor)
                : userRepository.findByOrganizationIdAndRoleIn(
                        actor.organizationId(), List.of(UserRole.HR, UserRole.EMPLOYEE));
        return summaries(people);
    }

    /**
     * Read-only: for exactly the people {@link #list} returns to this actor, the user ID of their active primary
     * reporting manager. Lets a manager shown by a fallback display name (a login ID) be tied to the verified person.
     */
    public Map<String, String> activeManagerUserIds(String actorUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        List<User> people = actor.role() == UserRole.HR
                ? directReportUsers(actor)
                : userRepository.findByOrganizationIdAndRoleIn(
                        actor.organizationId(), List.of(UserRole.HR, UserRole.EMPLOYEE));
        Map<String, String> managers = new java.util.LinkedHashMap<>();
        activeAssignmentsFor(userIds(people)).forEach((employee, assignment) -> {
            if (employee != null && assignment != null && assignment.getReportingManagerUserId() != null) {
                managers.put(employee, assignment.getReportingManagerUserId());
            }
        });
        return managers;
    }

    /**
     * Only the people whose active primary reporting assignment, in the caller's own organization, names the caller as
     * manager. For HR this equals {@link #list}; for a Company Admin it is their direct reports, not the organization.
     */
    public List<EmployeeSummaryResponse> listDirectReports(String actorUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        return summaries(directReportUsers(actor).stream()
                .filter(user -> user != null && actor.organizationId().equals(user.getOrganizationId()))
                .toList());
    }

    private List<EmployeeSummaryResponse> summaries(List<User> people) {
        Map<String, EmployeeProfile> profiles = profilesByUserId(userIds(people));

        Map<String, ReportingAssignment> activeByEmployee = activeAssignmentsFor(userIds(people));
        Map<String, String> managerNames = namesByUserId(activeByEmployee.values().stream()
                .map(ReportingAssignment::getReportingManagerUserId)
                .collect(Collectors.toSet()));

        return people.stream()
                .map(user -> {
                    EmployeeProfile profile = profiles.get(user.getId());
                    ReportingAssignment active = activeByEmployee.get(user.getId());
                    String managerName = active == null ? null
                            : managerNames.get(active.getReportingManagerUserId());
                    return new EmployeeSummaryResponse(
                            user.getId(),
                            profile == null ? null : profile.getEmployeeId(),
                            displayName(user, profile),
                            personType(user),
                            profile == null ? null : profile.getWorkEmail(),
                            profile == null ? user.getEmail() : profile.getPersonalEmail(),
                            profile == null ? null : profile.getDesignation(),
                            profile == null ? null : profile.getEmploymentType(),
                            profile == null ? null : profile.getStartDate(),
                            managerName,
                            user.getAccountStatus(),
                            LoginEmailStatus.of(user));
                })
                .sorted(Comparator.comparing(
                        EmployeeSummaryResponse::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    public EmployeeDetailResponse getDetail(String actorUserId, String employeeUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        User target = assertCanManage(actor, employeeUserId);
        return buildDetail(actor, target);
    }

    /**
     * Self-service equivalent of {@link #getDetail} for a user viewing their own
     * record - available to COMPANY_ADMIN, HR and EMPLOYEE alike. Company Admin
     * has no EmployeeProfile, so the response falls back to User + Organization
     * fields only (see {@link MyHrOwnProfileResponse}).
     */
    /**
     * Whether the authenticated user is the only Company Admin account in their own organization. The organization's
     * recorded admin name and phone describe that account only when no other admin could be meant.
     */
    /**
     * When the Waypoint account of an HR or Employee user in the caller's scope was created - Company Admin: their own
     * organization; HR: their direct reports - read-only. Accounts are created ACTIVE, so with no later status change
     * this is also when the account became active. Null when no creation time is recorded.
     */
    public LocalDateTime accountCreatedAt(String actorUserId, String employeeUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        return assertCanManage(actor, employeeUserId).getCreatedAt();
    }

    /**
     * The work e-mail on the authenticated user's OWN employee profile (the value HR and Company Admin see for them on
     * the Employees page); null when there is no profile or none is recorded. Read-only; for the user's own Wavi answers.
     */
    public String ownWorkEmail(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        EmployeeProfile profile = employeeProfileRepository.findByUserId(actor.userId()).orElse(null);
        return profile == null ? null : profile.getWorkEmail();
    }

    public boolean isSoleCompanyAdmin(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        if (actor.role() != UserRole.COMPANY_ADMIN) return false;
        List<User> admins = userRepository.findByOrganizationIdAndRoleIn(actor.organizationId(), List.of(UserRole.COMPANY_ADMIN));
        return admins != null && admins.size() == 1 && actor.userId().equals(admins.get(0).getId())
                && actor.organizationId().equals(admins.get(0).getOrganizationId());
    }

    /**
     * Server-side only, for Wavi's masking: the profile names of everyone in the caller's own organization, so names
     * the caller may not see can be replaced before any text leaves the process. Never returned to a client or a model.
     */
    public List<String> organizationNamesForMasking(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        return employeeProfileRepository.findByOrganizationId(actor.organizationId()).stream()
                .map(EmployeeProfile::getName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
    }

    public MyHrOwnProfileResponse getOwnDetail(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        User target = userRepository.findById(actor.userId())
                .orElseThrow(() -> new ResourceNotFoundException("Employee not found"));
        EmployeeProfile profile = employeeProfileRepository.findByUserId(target.getId()).orElse(null);
        Organization organization = organizationRepository.findById(actor.organizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Organization not found"));

        ReportingAssignment activeAssignment = reportingAssignmentRepository
                .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(
                        target.getId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                .orElse(null);
        ReportingManagerRef reportingManager = null;
        if (activeAssignment != null && actor.organizationId().equals(activeAssignment.getOrganizationId())) {
            String managerUserId = activeAssignment.getReportingManagerUserId();
            User managerUser = userRepository.findById(managerUserId).orElse(null);
            // An invalid or cross-organization assignment must not expose another organization's identity.
            if (managerUser != null && !actor.organizationId().equals(managerUser.getOrganizationId())) {
                throw new ForbiddenException("Reporting manager assignment is not available for your organization");
            }
            EmployeeProfile managerProfile = managerUser == null ? null
                    : employeeProfileRepository.findByUserId(managerUserId).orElse(null);
            reportingManager = new ReportingManagerRef(
                    managerUserId,
                    managerProfile == null ? null : managerProfile.getEmployeeId(),
                    managerUser == null ? null : managerFormatter().fullName(managerUser, managerProfile),
                    managerUser == null ? null : NotificationActorFormatter.designation(managerUser.getRole()),
                    activeAssignment.getEffectiveFrom(),
                    null);
        }

        return new MyHrOwnProfileResponse(
                target.getId(), target.getLoginId(), profile == null ? null : profile.getEmployeeId(),
                target.getRole(), target.getAccountStatus(),
                profile == null ? null : profile.getFirstName(),
                profile == null ? null : profile.getLastName(),
                profile == null ? null : profile.getName(),
                target.getEmail(), profile == null ? null : profile.getPersonalEmail(),
                profile == null ? null : profile.getPhoneNumber(),
                profile == null ? null : profile.getDesignation(),
                profile == null ? null : profile.getEmploymentType(),
                profile == null ? null : profile.getStartDate(),
                profile == null ? null : profile.getStreetAddress(),
                profile == null ? null : profile.getCity(),
                profile == null ? null : profile.getState(),
                profile == null ? null : profile.getZipCode(),
                organization.getId(), organization.getOrganizationName(), organization.getOrganizationCode(),
                organization.getOrganizationEmail(),
                organizationAddress(organization), organization.getPhoneNumber(), organization.getWebsite(),
                organization.getEinNumber(), organization.getEVerifyNumber(),
                organization.getAdminName(), organization.getAdminEmail(), organization.getAdminPhoneNumber(),
                organizationSettingsRepository.findByOrganizationId(organization.getId())
                        .map(OrganizationSettings::getPayrollPeriod).orElse(null),
                organizationLogoUrl(organization),
                organizationSignatureUrl(organization),
                reportingManager,
                fileStorageService.findStoredPath(USER_SIGNATURE_SUBDIRECTORY, target.getId())
                        .map(path -> "/uploads/" + path).orElse(null));
    }

    /**
     * Uploads/replaces the authenticated user's own signature (My HR Profile,
     * any role). It is always stored for the caller - never a user id sent by
     * the client - through the same FileStorageService/GridFS storage as the
     * organization signature, one current file per user.
     */
    public MyHrOwnProfileResponse uploadOwnSignature(String actorUserId, MultipartFile file) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        if (file == null || file.isEmpty()) throw new BusinessException("No file was provided");
        if (file.getSize() > OrganizationSettingsService.SIGNATURE_MAX_BYTES
                || !OrganizationSettingsService.SIGNATURE_CONTENT_TYPES.contains(file.getContentType()))
            throw new BusinessException("Use a PNG or JPEG signature no larger than 2 MB");
        fileStorageService.store(file, USER_SIGNATURE_SUBDIRECTORY, actor.userId());
        return getOwnDetail(actorUserId);
    }

    /** Removes the authenticated user's own signature, if they have one. */
    public MyHrOwnProfileResponse removeOwnSignature(String actorUserId) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(actorUserId, SELF_SERVICE_ROLES, false);
        fileStorageService.remove(USER_SIGNATURE_SUBDIRECTORY, actor.userId());
        return getOwnDetail(actorUserId);
    }

    /**
     * Single-line mailing address for display on generated documents (e.g. the
     * offer letter letterhead/footer), in US mailing style 'street, city,
     * state zip' - blank parts are skipped rather than left as stray commas.
     */
    private String organizationAddress(Organization organization) {
        String stateZip = Stream.of(organization.getState(), organization.getZipCode())
                .filter(part -> part != null && !part.isBlank())
                .reduce((a, b) -> a + " " + b)
                .orElse(null);
        return Stream.of(organization.getStreetAddress(), organization.getCity(), stateZip)
                .filter(part -> part != null && !part.isBlank())
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    /**
     * Logo uploaded via Organization Settings (see OrganizationSettingsService.
     * uploadLogo), reused here so generated documents such as the offer letter
     * can brand every page with it.
     */
    private String organizationLogoUrl(Organization organization) {
        String documentId = organization.getOrganizationLogoDocumentId();
        return documentId == null || documentId.isBlank() ? null : "/uploads/" + documentId;
    }

    /**
     * Organization Signature uploaded by a COMPANY_ADMIN via Organization
     * Settings (see OrganizationSettingsService.uploadSignature), reused here
     * so HR's offer letter preparation can apply it automatically without
     * ever letting HR upload or choose a signature of their own.
     */
    private String organizationSignatureUrl(Organization organization) {
        String documentId = organization.getOrganizationSignatureDocumentId();
        return documentId == null || documentId.isBlank() ? null : "/uploads/" + documentId;
    }

    public EmployeeDetailResponse changeReportingManager(
            String actorUserId, String employeeUserId, ChangeReportingManagerRequest request) {

        AuthenticatedMyHrUser actor = requireManager(actorUserId);
        User target = assertCanManage(actor, employeeUserId);
        String newManagerUserId = request.getNewReportingManagerUserId().trim();

        LocalDate today = LocalDate.now();
        LocalDate targetStartDate = employeeProfileRepository.findByUserId(target.getId())
                .map(EmployeeProfile::getStartDate)
                .orElse(null);
        LocalDate newManagerStartDate = employeeProfileRepository.findByUserId(newManagerUserId)
                .map(EmployeeProfile::getStartDate)
                .orElse(null);

        LocalDate earliestAllowed = today;
        if (targetStartDate != null && targetStartDate.plusDays(1).isAfter(earliestAllowed)) {
            earliestAllowed = targetStartDate.plusDays(1);
        }
        if (newManagerStartDate != null && newManagerStartDate.plusDays(1).isAfter(earliestAllowed)) {
            earliestAllowed = newManagerStartDate.plusDays(1);
        }

        LocalDate effectiveFrom = request.getEffectiveDate() == null ? earliestAllowed : request.getEffectiveDate();
        if (effectiveFrom.isBefore(today)) {
            throw new BusinessException("Effective date cannot be in the past");
        }
        if (targetStartDate != null && !effectiveFrom.isAfter(targetStartDate)) {
            throw new BusinessException("Effective date must be after the employee's start date");
        }
        if (newManagerStartDate != null && !effectiveFrom.isAfter(newManagerStartDate)) {
            throw new BusinessException("Effective date must be after the new reporting manager's start date");
        }

        String previousManagerUserId = reportingAssignmentRepository
                .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(
                        target.getId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                .map(ReportingAssignment::getReportingManagerUserId)
                .orElse(null);
        boolean hasActiveAssignment = previousManagerUserId != null;

        if (hasActiveAssignment) {
            reportingAssignmentService.reassignPrimaryManager(
                    actor.organizationId(), target.getId(), newManagerUserId, actor.userId(), effectiveFrom);
        } else {
            LocalDateTime now = LocalDateTime.now();
            reportingAssignmentService.createActiveAssignment(ReportingAssignment.builder()
                    .organizationId(actor.organizationId())
                    .employeeUserId(target.getId())
                    .reportingManagerUserId(newManagerUserId)
                    .relationshipType(RelationshipType.PRIMARY_REPORTING_MANAGER)
                    .isActive(true)
                    .effectiveFrom(effectiveFrom)
                    .assignedByUserId(actor.userId())
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }

        recordReportingManagerChange(actor, target, previousManagerUserId, newManagerUserId, effectiveFrom);
        // No meaningful transition (new == old) is normally rejected upstream by
        // ReportingAssignmentService itself, but guard here too so a no-op never
        // produces a notification regardless of that collaborator's behavior.
        if (previousManagerUserId == null || !previousManagerUserId.equals(newManagerUserId)) {
            notifyReportingManagerChange(actor, target, previousManagerUserId, newManagerUserId);
        }

        return buildDetail(actor, target);
    }

    private void recordReportingManagerChange(
            AuthenticatedMyHrUser actor, User target, String previousManagerUserId,
            String newManagerUserId, LocalDate effectiveFrom) {
        Set<String> lookup = new HashSet<>();
        lookup.add(newManagerUserId);
        if (previousManagerUserId != null) {
            lookup.add(previousManagerUserId);
        }
        Map<String, String> names = namesByUserId(lookup);
        String targetName = displayName(target, employeeProfileRepository.findByUserId(target.getId()).orElse(null));

        auditService.record(actor,
                previousManagerUserId == null
                        ? AuditActionType.REPORTING_MANAGER_ASSIGNED
                        : AuditActionType.REPORTING_MANAGER_CHANGED,
                "USER", target.getId(), targetName,
                previousManagerUserId == null
                        ? targetName + " assigned to reporting manager " + names.get(newManagerUserId)
                        : targetName + " moved from " + names.get(previousManagerUserId)
                                + " to " + names.get(newManagerUserId),
                previousManagerUserId == null ? null : Map.of(
                        "reportingManagerUserId", previousManagerUserId,
                        "reportingManagerName", nullSafe(names.get(previousManagerUserId))),
                Map.of(
                        "reportingManagerUserId", newManagerUserId,
                        "reportingManagerName", nullSafe(names.get(newManagerUserId)),
                        "effectiveFrom", effectiveFrom.toString()));
    }

    private String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private String personaSegment(UserRole role) {
        if (role == UserRole.COMPANY_ADMIN) return "admin";
        if (role == UserRole.HR) return "hr";
        return "employee";
    }

    private NotificationActorFormatter managerFormatter() {
        return new NotificationActorFormatter(userRepository, employeeProfileRepository, organizationRepository);
    }

    /** "Full Name (Designation)" for notification text; never the login or employee ID. */
    private String participantLabel(User user, EmployeeProfile profile) {
        return new NotificationActorFormatter(userRepository, employeeProfileRepository, organizationRepository).describe(user, profile);
    }

    /**
     * Notifies the parties affected by a reporting-manager change: the new manager
     * always gains a direct report, the employee always learns who their manager is
     * now, and the previous manager (when one existed and is actually different from
     * the new manager) learns the employee moved away. A no-op change (new == old)
     * never reaches here - {@link ReportingAssignmentService#reassignPrimaryManager}
     * rejects it before this point.
     */
    private void notifyReportingManagerChange(AuthenticatedMyHrUser actor, User target,
            String previousManagerUserId, String newManagerUserId) {
        Set<String> lookupIds = new HashSet<>(Set.of(target.getId(), newManagerUserId));
        if (previousManagerUserId != null) {
            lookupIds.add(previousManagerUserId);
        }
        Map<String, User> users = userRepository.findByIdIn(lookupIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        Map<String, EmployeeProfile> profiles = profilesByUserId(lookupIds);

        User newManager = users.get(newManagerUserId);
        User targetUser = users.get(target.getId());
        String targetLabel = participantLabel(target, profiles.get(target.getId()));

        if (newManager != null && !newManagerUserId.equals(actor.userId())) {
            notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), newManagerUserId,
                    NotificationType.EMPLOYEE_ASSIGNED,
                    previousManagerUserId == null ? "New employee assigned" : "Employee assigned to you",
                    targetLabel + " has been assigned to you as a direct report.",
                    target.getId(), "/myhr/" + personaSegment(newManager.getRole()) + "/employees"));
        }

        if (targetUser != null && newManager != null && !target.getId().equals(actor.userId())) {
            String newManagerLabel = participantLabel(newManager, profiles.get(newManagerUserId));
            notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), target.getId(),
                    NotificationType.REPORTING_MANAGER_UPDATED, "Reporting manager updated",
                    "Your reporting manager has been "
                            + (previousManagerUserId == null ? "set to " : "changed to ") + newManagerLabel + ".",
                    target.getId(), "/myhr/" + personaSegment(targetUser.getRole()) + "/profile"));
        }

        if (previousManagerUserId != null && !previousManagerUserId.equals(newManagerUserId)
                && !previousManagerUserId.equals(actor.userId())) {
            User oldManager = users.get(previousManagerUserId);
            if (oldManager != null) {
                notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), previousManagerUserId,
                        NotificationType.EMPLOYEE_REASSIGNED, "Employee reassigned",
                        targetLabel + " is no longer assigned to you as a direct report.",
                        target.getId(), "/myhr/" + personaSegment(oldManager.getRole()) + "/employees"));
            }
        }
    }

    /**
     * Notification creation is secondary to the business action it follows - a
     * transient failure here (e.g. a Mongo hiccup) must never make an otherwise
     * successful reporting-manager or account-status change look like it failed.
     */
    private void notifySafely(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException failure) {
            log.warn("Employee management notification could not be created", failure);
        }
    }

    /**
     * Company Admin edit of an HR or Employee profile in their own organization. Only fields present in the request
     * and different from the stored value change; each edit is audited and the employee is told which fields changed.
     * The personal email is the contact address only: the account's sign-in email is never changed here.
     */
    public EmployeeDetailResponse updateProfile(
            String actorUserId, String employeeUserId, UpdateEmployeeProfileRequest request) {
        AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, Set.of(UserRole.COMPANY_ADMIN), false);
        User target = assertCanManage(actor, employeeUserId);
        EmployeeProfile profile = employeeProfileRepository.findByUserId(target.getId())
                .orElseThrow(() -> new BusinessException("Employee profile not found"));

        String personalEmail = request.personalEmail() == null ? null
                : request.personalEmail().trim().toLowerCase(Locale.ROOT);
        // Until first sign-in the profile and account emails must stay the same; resending the welcome email updates both.
        if (personalEmail != null && !personalEmail.equals(profile.getPersonalEmail())
                && MyHrAccountService.canResend(actor, target, profile)) {
            throw new BusinessException(
                    "This employee has not signed in yet. Use Edit email & resend to change their email.");
        }

        Map<String, Object> previous = new LinkedHashMap<>();
        Map<String, Object> updated = new LinkedHashMap<>();
        applyChange("Personal Email", profile.getPersonalEmail(), personalEmail, profile::setPersonalEmail, previous, updated);
        applyChange("Phone Number", profile.getPhoneNumber(), request.phoneNumber(), profile::setPhoneNumber, previous, updated);
        applyChange("Employment Type", profile.getEmploymentType(), request.employmentType(), profile::setEmploymentType, previous, updated);
        applyChange("Start Date", profile.getStartDate(), request.startDate(), profile::setStartDate, previous, updated);
        applyChange("Street Address", profile.getStreetAddress(),
                request.streetAddress() == null ? null : request.streetAddress().trim(), profile::setStreetAddress, previous, updated);
        applyChange("City", profile.getCity(), request.city(), profile::setCity, previous, updated);
        applyChange("State", profile.getState(), request.state(), profile::setState, previous, updated);
        applyChange("ZIP Code", profile.getZipCode(), request.zipCode(), profile::setZipCode, previous, updated);
        if (updated.isEmpty()) {
            return buildDetail(actor, target);
        }

        profile.setUpdatedAt(LocalDateTime.now());
        employeeProfileRepository.save(profile);

        String changedFields = String.join(", ", updated.keySet());
        String targetName = displayName(target, profile);
        auditService.record(actor, AuditActionType.PROFILE_CHANGED, "USER", target.getId(), targetName,
                "Updated " + targetName + "'s profile: " + changedFields, previous, updated);
        notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), target.getId(),
                NotificationType.ACCOUNT_ACTIVITY, "Profile updated",
                "Your Company Admin updated your profile: " + changedFields + ".",
                target.getId(), "/myhr/" + personaSegment(target.getRole()) + "/profile"));
        return buildDetail(actor, target);
    }

    private <T> void applyChange(String label, T current, T requested, Consumer<T> setter,
            Map<String, Object> previous, Map<String, Object> updated) {
        if (requested == null || Objects.equals(current, requested)) {
            return;
        }
        setter.accept(requested);
        previous.put(label, current == null ? "" : current.toString());
        updated.put(label, requested.toString());
    }

    public EmployeeDetailResponse promoteToHr(String actorUserId, String employeeUserId) {
        var actor = authenticatedUserService.require(actorUserId, Set.of(UserRole.COMPANY_ADMIN), false);
        var target = assertCanManage(actor, employeeUserId);
        if (target.getRole() == UserRole.HR) return buildDetail(actor, target);
        if (target.getAccountStatus() != AccountStatus.ACTIVE) {
            throw new BusinessException("Activate this employee's account before promoting them to HR.");
        }

        boolean hasEligibleManager = reportingAssignmentRepository
                .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(employeeUserId, RelationshipType.PRIMARY_REPORTING_MANAGER)
                .filter(assignment -> actor.organizationId().equals(assignment.getOrganizationId()))
                .map(ReportingAssignment::getReportingManagerUserId)
                .flatMap(userRepository::findById)
                .filter(manager -> ReportingAssignmentService.isEligibleManager(actor.organizationId(), manager))
                .isPresent();
        if (!hasEligibleManager) {
            throw new BusinessException("Assign an active HR user or Company Admin as the reporting manager before promoting this employee to HR.");
        }

        var updatedAt = LocalDateTime.now();
        if (userRepository.promoteActiveEmployeeToHr(employeeUserId, actor.organizationId(), updatedAt) == 0) {
            var current = assertCanManage(actor, employeeUserId);
            if (current.getRole() == UserRole.HR) return buildDetail(actor, current);
            throw new BusinessException("The employee account changed. Reopen the employee details and retry.");
        }
        target.setRole(UserRole.HR);
        target.setUpdatedAt(updatedAt);
        auditService.record(actor, AuditActionType.ACCOUNT_UPDATED, "USER", employeeUserId,
                displayName(target, employeeProfileRepository.findByUserId(employeeUserId).orElse(null)),
                "Promoted employee to HR", Map.of("role", "EMPLOYEE"), Map.of("role", "HR"));
        return buildDetail(actor, target);
    }

    public EmployeeDetailResponse updateAccountStatus(
            String actorUserId, String employeeUserId, AccountStatus status, String reassignToUserId) {

        AuthenticatedMyHrUser actor = requireManager(actorUserId);

        if (status == null || status == AccountStatus.BLOCKED) {
            throw new BusinessException("Account status must be ACTIVE or INACTIVE");
        }
        if (actor.userId().equals(employeeUserId)) {
            throw new BusinessException("You cannot change your own account status");
        }

        User target = assertCanManage(actor, employeeUserId);
        AccountStatus previousStatus = target.getAccountStatus();
        if (previousStatus != status) {
            if (status == AccountStatus.INACTIVE && target.getRole() == UserRole.HR) {
                reassignDirectReportsBeforeDeactivation(actor, target, reassignToUserId);
            }

            target.setAccountStatus(status);
            target.setUpdatedAt(LocalDateTime.now());
            userRepository.save(target);

            String targetName = displayName(target, employeeProfileRepository.findByUserId(target.getId()).orElse(null));
            auditService.record(actor, AuditActionType.ACCOUNT_STATUS_CHANGED,
                    "USER", target.getId(), targetName,
                    targetName + " account " + (status == AccountStatus.ACTIVE ? "activated" : "deactivated"),
                    Map.of("accountStatus", String.valueOf(previousStatus)),
                    Map.of("accountStatus", status.name()));
            notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), target.getId(),
                    NotificationType.ACCOUNT_STATUS_UPDATED, "Account status updated",
                    "Your Waypoint account has been "
                            + (status == AccountStatus.ACTIVE ? "activated" : "deactivated") + ".",
                    target.getId(), "/myhr/" + personaSegment(target.getRole()) + "/profile"));
        }
        return buildDetail(actor, target);
    }

    /**
     * Before an HR is deactivated, any employees still actively reporting to them
     * must be handed off to another active HR or Company Admin so no one is left
     * pointing at an inactive manager. No-op when the HR has no active direct
     * reports.
     */
    private void reassignDirectReportsBeforeDeactivation(
            AuthenticatedMyHrUser actor, User departingHr, String reassignToUserId) {

        List<String> directReportIds = reportingAssignmentRepository
                .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                        actor.organizationId(), departingHr.getId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                .stream()
                .map(ReportingAssignment::getEmployeeUserId)
                .distinct()
                .toList();
        if (directReportIds.isEmpty()) {
            return;
        }
        if (reassignToUserId == null || reassignToUserId.isBlank()) {
            throw new BusinessException("Reassign this HR's employees to another manager before deactivating");
        }
        reportingAssignmentService.requireAcyclicReportingLine(actor.organizationId(), departingHr.getId(), reassignToUserId);
        LocalDate effectiveFrom = LocalDate.now();
        LocalDate newManagerStartDate = employeeProfileRepository.findByUserId(reassignToUserId)
                .map(EmployeeProfile::getStartDate)
                .orElse(null);
        if (newManagerStartDate != null && !effectiveFrom.isAfter(newManagerStartDate)) {
            throw new BusinessException("Selected manager has not started yet; choose someone whose start date has already passed");
        }

        Map<String, User> employeesById = userRepository.findByIdIn(directReportIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        for (String employeeId : directReportIds) {
            reportingAssignmentService.reassignPrimaryManager(
                    actor.organizationId(), employeeId, reassignToUserId, actor.userId(), effectiveFrom);
            User employee = employeesById.get(employeeId);
            if (employee != null) {
                recordReportingManagerChange(actor, employee, departingHr.getId(), reassignToUserId, effectiveFrom);
                notifyReportingManagerChange(actor, employee, departingHr.getId(), reassignToUserId);
            }
        }
    }

    public List<EligibleReportingManagerResponse> eligibleReportingManagers(String actorUserId, String employeeUserId) {
        AuthenticatedMyHrUser actor = requireManager(actorUserId);

        List<UserRole> allowedRoles = List.of(UserRole.HR, UserRole.COMPANY_ADMIN);
        Set<String> excluded = new HashSet<>();
        if (employeeUserId != null && !employeeUserId.isBlank()) {
            excluded.add(employeeUserId);
            User target = userRepository.findById(employeeUserId)
                    .filter(user -> actor.organizationId().equals(user.getOrganizationId()))
                    .orElse(null);
            if (target != null && target.getRole() == UserRole.HR
                    && (actor.role() == UserRole.COMPANY_ADMIN || isAssignedTo(actor, employeeUserId))) {
                var reports = reportingAssignmentRepository.findByOrganizationIdAndRelationshipTypeAndIsActiveTrue(
                                actor.organizationId(), RelationshipType.PRIMARY_REPORTING_MANAGER).stream()
                        .filter(assignment -> assignment.getReportingManagerUserId() != null)
                        .collect(Collectors.groupingBy(ReportingAssignment::getReportingManagerUserId));
                var queue = new ArrayDeque<String>();
                queue.add(employeeUserId);
                while (!queue.isEmpty()) {
                    for (var report : reports.getOrDefault(queue.remove(), List.of())) {
                        String reportId = report.getEmployeeUserId();
                        if (reportId != null && excluded.add(reportId)) queue.add(reportId);
                    }
                }
            }
        }

        List<User> managers = userRepository.findByOrganizationIdAndRoleIn(
                actor.organizationId(), allowedRoles);
        Map<String, EmployeeProfile> profiles = profilesByUserId(userIds(managers));

        return managers.stream()
                .filter(user -> user.getAccountStatus() == AccountStatus.ACTIVE)
                .filter(user -> !excluded.contains(user.getId()))
                .filter(user -> hasStarted(profiles.get(user.getId())))
                .map(user -> new EligibleReportingManagerResponse(
                        user.getId(),
                        user.getLoginId(),
                        displayName(user, profiles.get(user.getId())),
                        roleLabel(user.getRole()),
                        profiles.get(user.getId()) == null ? null : profiles.get(user.getId()).getStartDate()))
                .sorted(Comparator.comparing(
                        EligibleReportingManagerResponse::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    /**
     * A manager whose employment start date hasn't arrived yet can't meaningfully
     * take over reporting employees. Users without a tracked start date (e.g. a
     * Company Admin, who has no {@link EmployeeProfile}) are always eligible.
     */
    private boolean hasStarted(EmployeeProfile profile) {
        return profile == null || profile.getStartDate() == null || !profile.getStartDate().isAfter(LocalDate.now());
    }

    private EmployeeDetailResponse buildDetail(AuthenticatedMyHrUser actor, User target) {
        EmployeeProfile profile = employeeProfileRepository.findByUserId(target.getId()).orElse(null);

        List<ReportingAssignment> history = reportingAssignmentRepository
                .findByEmployeeUserIdOrderByEffectiveFromDescCreatedAtDesc(target.getId());

        Set<String> managerIds = history.stream()
                .map(ReportingAssignment::getReportingManagerUserId)
                .collect(Collectors.toCollection(HashSet::new));
        ReportingAssignment active = history.stream()
                .filter(item -> Boolean.TRUE.equals(item.getIsActive()))
                .findFirst()
                .orElse(null);
        if (active != null && active.getAssignedByUserId() != null) {
            managerIds.add(active.getAssignedByUserId());
        }
        Map<String, String> names = namesByUserId(managerIds);

        ReportingManagerRef managerRef = null;
        if (active != null) {
            String managerUserId = active.getReportingManagerUserId();
            EmployeeProfile managerProfile = managerUserId == null ? null
                    : employeeProfileRepository.findByUserId(managerUserId).orElse(null);
            User managerUser = managerUserId == null ? null : userRepository.findById(managerUserId).orElse(null);
            managerRef = new ReportingManagerRef(
                    managerUserId,
                    managerProfile == null ? null : managerProfile.getEmployeeId(),
                    managerUser == null ? null : managerFormatter().fullName(managerUser, managerProfile),
                    managerUser == null ? null : NotificationActorFormatter.designation(managerUser.getRole()),
                    active.getEffectiveFrom(),
                    active.getAssignedByUserId() == null ? null : names.get(active.getAssignedByUserId()));
        }

        List<ReportingAssignmentHistoryItem> historyItems = history.stream()
                .map(item -> new ReportingAssignmentHistoryItem(
                        names.get(item.getReportingManagerUserId()),
                        item.getEffectiveFrom(),
                        item.getEffectiveTo(),
                        Boolean.TRUE.equals(item.getIsActive())))
                .toList();

        List<EmployeeDirectReportItem> directReports = directReportsOf(target);

        return new EmployeeDetailResponse(
                target.getId(),
                profile == null ? null : profile.getEmployeeId(),
                displayName(target, profile),
                profile == null ? null : profile.getFirstName(),
                profile == null ? null : profile.getLastName(),
                personType(target),
                profile == null ? null : profile.getWorkEmail(),
                profile == null ? target.getEmail() : profile.getPersonalEmail(),
                profile == null ? null : profile.getPhoneNumber(),
                profile == null ? null : profile.getDesignation(),
                profile == null ? null : profile.getEmploymentType(),
                profile == null ? null : profile.getStartDate(),
                profile == null ? null : profile.getStreetAddress(),
                profile == null ? null : profile.getCity(),
                profile == null ? null : profile.getState(),
                profile == null ? null : profile.getZipCode(),
                target.getAccountStatus(),
                target.getCreatedAt(),
                managerRef,
                historyItems,
                directReports,
                MyHrAccountService.canResend(actor, target, profile) ? target.getEmail() : null,
                LoginEmailStatus.of(target));
    }

    private List<EmployeeDirectReportItem> directReportsOf(User manager) {
        if (manager.getRole() != UserRole.HR && manager.getRole() != UserRole.COMPANY_ADMIN) {
            return List.of();
        }
        List<String> reportUserIds = reportingAssignmentRepository
                .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                        manager.getOrganizationId(), manager.getId(),
                        RelationshipType.PRIMARY_REPORTING_MANAGER)
                .stream()
                .map(ReportingAssignment::getEmployeeUserId)
                .distinct()
                .toList();
        if (reportUserIds.isEmpty()) {
            return List.of();
        }

        Map<String, EmployeeProfile> profiles = profilesByUserId(new LinkedHashSet<>(reportUserIds));
        return userRepository.findByIdIn(reportUserIds).stream()
                .map(user -> {
                    EmployeeProfile profile = profiles.get(user.getId());
                    return new EmployeeDirectReportItem(
                            user.getId(),
                            profile == null ? null : profile.getEmployeeId(),
                            displayName(user, profile),
                            profile == null ? null : profile.getDesignation(),
                            user.getAccountStatus());
                })
                .sorted(Comparator.comparing(
                        EmployeeDirectReportItem::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    private AuthenticatedMyHrUser requireManager(String actorUserId) {
        return authenticatedUserService.require(actorUserId, MANAGER_ROLES, false);
    }

    /**
     * Ensures the actor is allowed to view/manage the given employee and returns
     * the target {@link User}. A Company Admin may manage any HR or Employee in
     * the organization; an HR user may only manage their own active direct
     * reports.
     */
    private User assertCanManage(AuthenticatedMyHrUser actor, String employeeUserId) {
        User target = userRepository.findById(employeeUserId)
                .filter(user -> actor.organizationId().equals(user.getOrganizationId()))
                .orElseThrow(() -> new ResourceNotFoundException("Employee not found"));

        if (actor.role() == UserRole.COMPANY_ADMIN) {
            if (target.getRole() != UserRole.HR && target.getRole() != UserRole.EMPLOYEE) {
                throw new ForbiddenException("You do not have access to this resource");
            }
            return target;
        }

        if (!isAssignedTo(actor, employeeUserId)) {
            throw new ForbiddenException("You can only manage your own direct reports");
        }
        return target;
    }

    private boolean isAssignedTo(AuthenticatedMyHrUser actor, String employeeUserId) {
        return reportingAssignmentRepository
                .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(
                        employeeUserId, RelationshipType.PRIMARY_REPORTING_MANAGER)
                .filter(assignment -> actor.organizationId().equals(assignment.getOrganizationId()))
                .map(assignment -> actor.userId().equals(assignment.getReportingManagerUserId()))
                .orElse(false);
    }

    private List<User> directReportUsers(AuthenticatedMyHrUser actor) {
        List<String> employeeIds = reportingAssignmentRepository
                .findByOrganizationIdAndReportingManagerUserIdAndRelationshipTypeAndIsActiveTrue(
                        actor.organizationId(), actor.userId(), RelationshipType.PRIMARY_REPORTING_MANAGER)
                .stream()
                .map(ReportingAssignment::getEmployeeUserId)
                .distinct()
                .toList();
        return employeeIds.isEmpty() ? List.of() : userRepository.findByIdIn(employeeIds);
    }

    private Map<String, ReportingAssignment> activeAssignmentsFor(Set<String> employeeUserIds) {
        Map<String, ReportingAssignment> result = new HashMap<>();
        for (String employeeUserId : employeeUserIds) {
            reportingAssignmentRepository
                    .findByEmployeeUserIdAndRelationshipTypeAndIsActiveTrue(
                            employeeUserId, RelationshipType.PRIMARY_REPORTING_MANAGER)
                    .ifPresent(assignment -> result.put(employeeUserId, assignment));
        }
        return result;
    }

    private Map<String, EmployeeProfile> profilesByUserId(Set<String> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return employeeProfileRepository.findByUserIdIn(userIds).stream()
                .collect(Collectors.toMap(EmployeeProfile::getUserId, Function.identity(), (a, b) -> a));
    }

    private Map<String, String> namesByUserId(Set<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        List<User> users = userRepository.findByIdIn(userIds);
        Map<String, EmployeeProfile> profiles = profilesByUserId(
                users.stream().map(User::getId).collect(Collectors.toSet()));
        Map<String, String> result = new HashMap<>();
        for (User user : users) {
            result.put(user.getId(), displayName(user, profiles.get(user.getId())));
        }
        return result;
    }

    private Set<String> userIds(List<User> users) {
        return users.stream().map(User::getId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String displayName(User user, EmployeeProfile profile) {
        if (profile != null && profile.getName() != null && !profile.getName().isBlank()) {
            return profile.getName();
        }
        if (user.getLoginId() != null && !user.getLoginId().isBlank()) {
            return user.getLoginId();
        }
        return user.getEmail();
    }

    private String personType(User user) {
        return user.getRole() == UserRole.HR ? "HR" : "EMPLOYEE";
    }

    private String roleLabel(UserRole role) {
        return switch (role) {
            case HR -> "HR";
            case COMPANY_ADMIN -> "Company Admin";
            case EMPLOYEE -> "Employee";
            default -> role.name();
        };
    }
}
