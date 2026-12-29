package com.waypoint.service;

import com.waypoint.dto.myhr.CreateEmployeeAccountRequest;
import com.waypoint.dto.myhr.CreateHrAccountRequest;
import com.waypoint.dto.myhr.CreatedAccountResult;
import com.waypoint.dto.myhr.EmployeeProfileFields;
import com.waypoint.dto.myhr.ReportingManagerOption;
import com.waypoint.entity.EmployeeProfile;
import com.waypoint.entity.Organization;
import com.waypoint.entity.ReportingAssignment;
import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.AuditActionType;
import com.waypoint.enums.LoginEmailResult;
import com.waypoint.enums.NotificationType;
import com.waypoint.enums.RelationshipType;
import com.waypoint.enums.UserRole;
import com.waypoint.exception.BusinessException;
import com.waypoint.repository.EmployeeProfileRepository;
import com.waypoint.repository.OrganizationRepository;
import com.waypoint.repository.UserRepository;
import com.waypoint.security.MyHrAuthenticatedUserService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class MyHrAccountService {

    private static final Logger log = LoggerFactory.getLogger(MyHrAccountService.class);
    private static final MyHrCredentialDelivery.Outcome NOT_ATTEMPTED =
            MyHrCredentialDelivery.Outcome.failed("The profile could not be updated, so no email was sent.");

    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final EmployeeProfileRepository employeeProfileRepository;
    private final OrganizationEmployeeIdService organizationEmployeeIdService;
    private final ReportingAssignmentService reportingAssignmentService;
    private final TemporaryPasswordGenerator temporaryPasswordGenerator;
    private final PasswordEncoder passwordEncoder;
    private final MyHrAuthenticatedUserService authenticatedUserService;
    private final MyHrCredentialDelivery credentialDelivery;
    private final AuditService auditService;
    private final InAppNotificationService inAppNotificationService;

    public CreatedAccountResult createHr(String actorUserId, CreateHrAccountRequest request) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, Set.of(UserRole.COMPANY_ADMIN), false);
        String managerId = request.getReportingManagerUserId();
        if (managerId == null || managerId.isBlank()) {
            throw new BusinessException("Reporting Manager is required");
        }
        return createWorkforceAccount(actor, request.getProfile(), UserRole.HR, managerId.trim());
    }

    public CreatedAccountResult createEmployee(String actorUserId, CreateEmployeeAccountRequest request) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, Set.of(UserRole.COMPANY_ADMIN, UserRole.HR), false);
        return createWorkforceAccount(
                actor, request.getProfile(), UserRole.EMPLOYEE, request.getReportingManagerUserId());
    }

    static boolean canResend(MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor, User user, EmployeeProfile profile) {
        return profile != null && actor.organizationId().equals(user.getOrganizationId())
                && actor.organizationId().equals(profile.getOrganizationId())
                && user.getAccountStatus() == AccountStatus.ACTIVE && Boolean.TRUE.equals(user.getMustChangePassword())
                && (user.getRole() == UserRole.EMPLOYEE || user.getRole() == UserRole.HR)
                && (actor.role() == UserRole.COMPANY_ADMIN || (actor.role() == UserRole.HR
                    && user.getRole() == UserRole.EMPLOYEE && actor.userId().equals(profile.getCreatedByUserId())));
    }

    public CreatedAccountResult resendWelcome(String actorId, String userId, String previousEmail, String newEmail) {
        var actor = authenticatedUserService.require(actorId, Set.of(UserRole.COMPANY_ADMIN, UserRole.HR), false);
        User user = userRepository.findById(userId)
                .filter(u -> actor.organizationId().equals(u.getOrganizationId()))
                .orElseThrow(() -> new BusinessException("Account not found"));
        EmployeeProfile profile = employeeProfileRepository.findByUserId(userId).orElse(null);
        if (!canResend(actor, user, profile)) {
            throw new BusinessException("This account is not eligible for a new welcome email.");
        }
        if (!user.getEmail().equals(previousEmail)) {
            throw new BusinessException("The account email changed. Reopen the employee record and try again.");
        }
        String email = newEmail.trim().toLowerCase(Locale.ROOT);
        if (!email.equals(previousEmail) && userRepository.existsByEmail(email)) {
            throw new BusinessException("Email already registered");
        }
        Organization org = organizationRepository.findById(actor.organizationId())
                .orElseThrow(() -> new BusinessException("Organization not found"));
        String password = temporaryPasswordGenerator.generate();
        LocalDateTime now = LocalDateTime.now();
        String passwordHash = passwordEncoder.encode(password);
        String version = java.util.UUID.randomUUID().toString();
        // A stale dialog must never replace a password after first-login setup.
        try {
            if (userRepository.replaceWelcomeCredentials(userId, actor.organizationId(), user.getRole(),
                    previousEmail, user.getPasswordHash(), email, passwordHash, version, now) != 1) {
                throw new BusinessException("Account changed. Reopen the employee record and try again.");
            }
        } catch (org.springframework.dao.DuplicateKeyException conflict) {
            throw new BusinessException("Email already registered");
        }
        auditService.record(actor, AuditActionType.ACCOUNT_UPDATED, "USER", userId, profile.getName(),
                email.equals(previousEmail) ? "Replaced temporary sign-in details" : "Corrected welcome email and replaced temporary sign-in details",
                null, null);

        // The account is authoritative. A retry also repairs an interrupted profile update.
        if (!email.equals(profile.getPersonalEmail())) {
            try {
                if (employeeProfileRepository.correctPersonalEmail(userId, actor.organizationId(),
                        profile.getPersonalEmail(), email, now) != 1) {
                    recordLoginEmail(userId, passwordHash, NOT_ATTEMPTED);
                    throw new BusinessException("Profile changed. Reopen the employee record and retry sending.");
                }
            } catch (org.springframework.dao.DataAccessException failure) {
                recordLoginEmail(userId, passwordHash, NOT_ATTEMPTED);
                throw new BusinessException("Account email saved. Reopen the employee record and retry to sync the profile and send.");
            }
        }
        MyHrCredentialDelivery.Outcome outcome = credentialDelivery.deliver(email, user.getRole(), org.getOrganizationName(),
                user.getLoginId(), password, actor.organizationId());
        recordLoginEmail(userId, passwordHash, outcome);
        return new CreatedAccountResult(userId, profile.getId(), user.getLoginId(), profile.getEmployeeId(),
                email, user.getRole(), actor.organizationId(), true, outcome.result());
    }

    /** The email has already been attempted, so a failure to store its result must not look like a failed request. */
    private void recordLoginEmail(String userId, String passwordHash, MyHrCredentialDelivery.Outcome outcome) {
        try {
            userRepository.recordLoginEmail(userId, passwordHash, outcome.result(), outcome.failureReason());
        } catch (RuntimeException failure) {
            log.warn("Login email result could not be saved [userId={}, result={}, exceptionType={}]",
                    userId, outcome.result(), failure.getClass().getSimpleName());
        }
    }

    public List<ReportingManagerOption> getEligibleReportingManagers(String actorUserId) {
        MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor = authenticatedUserService.require(
                actorUserId, Set.of(UserRole.COMPANY_ADMIN, UserRole.HR), false);

        return userRepository.findByOrganizationIdAndAccountStatusAndRoleIn(actor.organizationId(),
                        AccountStatus.ACTIVE, Set.of(UserRole.HR, UserRole.COMPANY_ADMIN)).stream()
                .map(user -> {
                    EmployeeProfile profile = employeeProfileRepository.findByUserId(user.getId()).orElse(null);
                    return new ReportingManagerOption(
                            user.getId(), user.getLoginId(),
                            profile == null ? null : profile.getFirstName(),
                            profile == null ? null : profile.getLastName(),
                            user.getRole() == UserRole.COMPANY_ADMIN ? "Company Admin" : "HR");
                })
                .toList();
    }

    private CreatedAccountResult createWorkforceAccount(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            EmployeeProfileFields fields,
            UserRole role,
            String reportingManagerUserId) {

        Organization organization = organizationRepository.findById(actor.organizationId())
                .orElseThrow(() -> new BusinessException("Organization not found"));
        String email = fields.getPersonalEmail().trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByEmail(email)) {
            throw new BusinessException("Email already registered");
        }

        String loginId = organizationEmployeeIdService.generateNextLoginId(actor.organizationId(), role);
        if (userRepository.existsByLoginId(loginId)) {
            throw new BusinessException("Generated login ID already exists");
        }

        String temporaryPassword = temporaryPasswordGenerator.generate();
        LocalDateTime now = LocalDateTime.now();
        User user = userRepository.save(User.builder()
                .loginId(loginId)
                .email(email)
                .passwordHash(passwordEncoder.encode(temporaryPassword))
                .role(role)
                .organizationId(actor.organizationId())
                .mustChangePassword(true)
                .isEmailVerified(true)
                .accountStatus(AccountStatus.ACTIVE)
                // Stays UNCONFIRMED only if the send below is interrupted before its result is saved.
                .loginEmailResult(LoginEmailResult.UNCONFIRMED)
                .loginEmailAt(now)
                .loginEmailRecipient(email)
                .createdAt(now)
                .updatedAt(now)
                .build());

        EmployeeProfile profile;
        try {
            profile = employeeProfileRepository.save(buildProfile(
                    fields, user, loginId, actor.userId(), now));
        } catch (RuntimeException exception) {
            userRepository.deleteById(user.getId());
            throw exception;
        }

        if (role == UserRole.EMPLOYEE || role == UserRole.HR) {
            try {
                reportingAssignmentService.createActiveAssignment(ReportingAssignment.builder()
                        .organizationId(actor.organizationId())
                        .employeeUserId(user.getId())
                        .reportingManagerUserId(reportingManagerUserId)
                        .relationshipType(RelationshipType.PRIMARY_REPORTING_MANAGER)
                        .isActive(true)
                        .effectiveFrom(LocalDate.now())
                        .assignedByUserId(actor.userId())
                        .createdAt(now)
                        .updatedAt(now)
                        .build());
            } catch (RuntimeException exception) {
                employeeProfileRepository.deleteById(profile.getId());
                userRepository.deleteById(user.getId());
                throw exception;
            }
        }

        recordAccountCreated(actor, user, profile, role, loginId, reportingManagerUserId);
        notifyNewDirectReport(actor, user, profile, reportingManagerUserId);

        // Sent only now that everything is saved, to the validated address stored on the new account.
        // A creation request that repeats an email is rejected above, so no second email can be sent.
        MyHrCredentialDelivery.Outcome outcome = credentialDelivery.deliver(
                user.getEmail(), role, organization.getOrganizationName(), loginId, temporaryPassword, organization.getId());
        temporaryPassword = null;
        recordLoginEmail(user.getId(), user.getPasswordHash(), outcome);

        return new CreatedAccountResult(user.getId(), profile.getId(), loginId, profile.getEmployeeId(), email,
                role, actor.organizationId(), true, outcome.result());
    }

    private void recordAccountCreated(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            User user,
            EmployeeProfile profile,
            UserRole role,
            String loginId,
            String reportingManagerUserId) {
        String personType = role == UserRole.HR ? "HR" : "employee";
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("loginId", loginId);
        created.put("employeeId", profile.getEmployeeId());
        created.put("role", role.name());
        created.put("designation", profile.getDesignation());

        auditService.record(actor,
                role == UserRole.HR ? AuditActionType.HR_ACCOUNT_CREATED : AuditActionType.EMPLOYEE_ACCOUNT_CREATED,
                "USER", user.getId(), profile.getName(),
                "Created " + personType + " account " + loginId + " for " + profile.getName(),
                null, created);

        if (reportingManagerUserId != null && !reportingManagerUserId.isBlank()) {
            auditService.record(actor, AuditActionType.REPORTING_MANAGER_ASSIGNED,
                    "USER", user.getId(), profile.getName(),
                    profile.getName() + " assigned a primary reporting manager at account creation",
                    null, Map.of("reportingManagerName", managerDisplayName(reportingManagerUserId)));
        }
    }

    private String managerDisplayName(String managerUserId) {
        return employeeProfileRepository.findByUserId(managerUserId)
                .map(EmployeeProfile::getName)
                .filter(name -> name != null && !name.isBlank())
                .or(() -> userRepository.findById(managerUserId).map(User::getLoginId))
                .orElse(managerUserId);
    }

    private String personaSegment(UserRole role) {
        if (role == UserRole.COMPANY_ADMIN) return "admin";
        if (role == UserRole.HR) return "hr";
        return "employee";
    }

    /** Notifies the selected reporting manager when someone else assigned the account. */
    private void notifyNewDirectReport(
            MyHrAuthenticatedUserService.AuthenticatedMyHrUser actor,
            User user,
            EmployeeProfile profile,
            String reportingManagerUserId) {
        if (reportingManagerUserId == null || reportingManagerUserId.isBlank()
                || reportingManagerUserId.equals(actor.userId())) {
            return;
        }
        User manager = userRepository.findById(reportingManagerUserId).orElse(null);
        if (manager == null) {
            return;
        }
        String employeeLabel = new NotificationActorFormatter(userRepository, employeeProfileRepository, organizationRepository)
                .describe(user, profile);
        notifySafely(() -> inAppNotificationService.createNotification(actor.organizationId(), manager.getId(),
                NotificationType.EMPLOYEE_ASSIGNED, "New employee assigned",
                employeeLabel + " has been assigned to you as a direct report.",
                user.getId(), "/myhr/" + personaSegment(manager.getRole()) + "/employees"));
    }

    /**
     * Notification creation is secondary to account creation itself - a transient
     * failure here must never make an otherwise successful new-hire creation look
     * like it failed to the actor.
     */
    private void notifySafely(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException failure) {
            log.warn("New-hire assignment notification could not be created", failure);
        }
    }

    private EmployeeProfile buildProfile(
            EmployeeProfileFields fields, User user, String employeeId, String actorUserId, LocalDateTime now) {
        return EmployeeProfile.builder()
                .userId(user.getId())
                .organizationId(user.getOrganizationId())
                .employeeId(employeeId)
                .firstName(fields.getFirstName().trim())
                .lastName(fields.getLastName().trim())
                .name(fullName(fields))
                .personalEmail(user.getEmail())
                .workEmail(normalizeOptionalEmail(fields.getWorkEmail()))
                .phoneNumber(fields.getPhoneNumber())
                .designation(fields.getDesignation().trim())
                .employmentType(fields.getEmploymentType())
                .startDate(fields.getStartDate())
                .state(fields.getState())
                .city(fields.getCity())
                .streetAddress(fields.getStreetAddress())
                .zipCode(fields.getZipCode())
                .createdByUserId(actorUserId)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private String fullName(EmployeeProfileFields fields) {
        return fields.getFirstName().trim() + " " + fields.getLastName().trim();
    }

    private String normalizeOptionalEmail(String email) {
        return email == null || email.isBlank() ? null : email.trim().toLowerCase(Locale.ROOT);
    }
}
