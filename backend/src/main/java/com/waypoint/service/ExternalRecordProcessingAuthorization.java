package com.waypoint.service;

import com.waypoint.enums.ExternalAiProvider;
import com.waypoint.enums.ExternalProcessingApprovalScope;
import com.waypoint.enums.ExternalProcessingApprovalStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.repository.ExternalProcessingApprovalRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Organization-level authorization to send the results of Wavi's record tools (a user's own timesheets, profile,
 * requests, and the queues and people a reviewer may see) to an external AI provider so it can word the answer.
 *
 * <p>This is separate from {@link ExternalPolicyProcessingAuthorization}, which only covers approved company-policy
 * excerpts: permission to send a policy excerpt is not permission to send an employee's records.
 *
 * <p>Authorization is established centrally by the operator in {@code waypoint.myhr.agent.approved-organization-ids}:
 * a comma-separated list of organization ids, or {@code *} when the deployment's processing arrangement covers every
 * organization (existing and newly created). Nothing is configured by default, so nothing is permitted: a missing
 * record is never treated as permission. An organization's recorded opt-out (a revoked decision) still wins over the
 * list, and an unreadable decision is a refusal. No Company Admin activation is required. Never read from a request.
 */
@FunctionalInterface
public interface ExternalRecordProcessingAuthorization {

    /** Permits nothing; the default wherever no organization decision exists. */
    ExternalRecordProcessingAuthorization DENY_ALL = (organizationId, role) -> false;

    boolean permits(String organizationId, UserRole role);

    /**
     * Whether person names may ALSO be sent (a manager's name, who is waiting for review). A separate, stricter
     * decision: authorizing work records does not authorize naming employees to the provider. Denied by default.
     */
    default boolean permitsPersonNames(String organizationId, UserRole role) {
        return false;
    }

    /**
     * The production implementation: an explicit allow-list of organization ids, empty (deny all) by default. For Wavy
     * the list may be {@code *} (every organization); timesheet scanning's own list accepts explicit ids only.
     */
    @Component
    final class Configured implements ExternalRecordProcessingAuthorization {
        /** In Wavy's allow-list: every organization, including ones created later, is covered centrally. */
        static final String EVERY_ORGANIZATION = "*";

        private final Set<String> approved;
        private final Set<String> approvedForNames;
        private final boolean everyOrganizationAllowed;
        /**
         * Recorded per-organization Wavy AI decisions (earlier enablements and opt-outs), read on EVERY call so an
         * opt-out takes effect on the next request. Absent (null) where no repository exists, e.g. timesheet scanning,
         * which has its own list.
         */
        private final ExternalProcessingApprovalRepository recorded;

        @org.springframework.beans.factory.annotation.Autowired
        Configured(@Value("${waypoint.myhr.agent.approved-organization-ids:}") String organizationIds,
                   @Value("${waypoint.myhr.agent.approved-person-name-organization-ids:}") String nameOrganizationIds,
                   org.springframework.beans.factory.ObjectProvider<ExternalProcessingApprovalRepository> repository) {
            this(organizationIds, nameOrganizationIds, repository == null ? null : repository.getIfAvailable());
        }

        Configured(String organizationIds, String nameOrganizationIds, ExternalProcessingApprovalRepository recorded) {
            this(organizationIds, nameOrganizationIds, recorded, true);
        }

        private Configured(String organizationIds, String nameOrganizationIds, ExternalProcessingApprovalRepository recorded,
                           boolean everyOrganizationAllowed) {
            this.approved = ids(organizationIds);
            this.approvedForNames = ids(nameOrganizationIds);
            this.recorded = recorded;
            this.everyOrganizationAllowed = everyOrganizationAllowed;
        }

        Configured(String organizationIds, String nameOrganizationIds) {
            this(organizationIds, nameOrganizationIds, (ExternalProcessingApprovalRepository) null);
        }

        /** Timesheet scanning's separate list: explicit organization ids only ({@code *} is not honoured here). */
        Configured(String organizationIds) {
            this(organizationIds, "", null, false);
        }

        private static Set<String> ids(String list) {
            return list == null ? Set.of() : Arrays.stream(list.split(","))
                    .map(String::strip).filter(id -> !id.isEmpty()).collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public boolean permitsPersonNames(String organizationId, UserRole role) {
            return permits(organizationId, role) && approvedForNames.contains(organizationId);
        }

        @Override
        public boolean permits(String organizationId, UserRole role) {
            if (organizationId == null || role == null) return false;
            Boolean decision = recordedDecision(organizationId);
            // A recorded decision always wins: once an organization has opted out, the central list can no longer
            // re-enable it. The list (ids, or * for every organization) applies where no decision was ever recorded.
            return decision != null ? decision : approved.contains(organizationId)
                    || everyOrganizationAllowed && approved.contains(EVERY_ORGANIZATION);
        }

        /**
         * TRUE: an ACTIVE Claude EMPLOYEE_RECORDS approval for exactly this organization. FALSE: only revoked ones
         * (an explicit disable), or the approvals cannot be read (fails closed). NULL: no decision was ever recorded.
         */
        private Boolean recordedDecision(String organizationId) {
            if (recorded == null) return null;
            try {
                java.util.List<com.waypoint.entity.ExternalProcessingApproval> decisions =
                        recorded.findByOrganizationIdOrderByApprovedAtDesc(organizationId).stream()
                                .filter(record -> record != null
                                        && record.getProvider() == ExternalAiProvider.ANTHROPIC_CLAUDE
                                        && record.getScope() == ExternalProcessingApprovalScope.EMPLOYEE_RECORDS
                                        && organizationId.equals(record.getOrganizationId()))
                                .toList();
                if (decisions.isEmpty()) return null;
                return decisions.stream().anyMatch(record -> record.getStatus() == ExternalProcessingApprovalStatus.ACTIVE);
            } catch (RuntimeException unavailable) {
                return Boolean.FALSE;
            }
        }
    }
}
