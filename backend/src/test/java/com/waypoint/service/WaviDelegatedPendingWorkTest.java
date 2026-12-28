package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetEntryType;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import com.waypoint.service.OrganizationAccessService.Permission;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An employee a Company Admin granted timesheet review through Delegated Access does approve timesheets, so their
 * pending work names what waits for that review (found in the end-to-end sandbox run: the answer said "Employees don't
 * approve anything" while the review queue listed a timesheet for them). Without a review grant the answer is unchanged.
 */
class WaviDelegatedPendingWorkTest {

    private static final TimesheetResponse SUBMITTED = new TimesheetResponse("ts-del", "emp-del", "E-DEL",
            "Vikram Rao", UserRole.EMPLOYEE, "hr-other", "hr2", "Other Manager", LocalDate.of(2026, 12, 7),
            LocalDate.of(2026, 12, 13), List.of(new TimesheetEntryResponse(LocalDate.of(2026, 12, 7), "MONDAY",
            new BigDecimal("8"), TimesheetEntryType.WORK, null)), new BigDecimal("8"), List.of(),
            TimesheetStatus.SUBMITTED, LocalDateTime.of(2026, 12, 14, 9, 0), LocalDateTime.of(2026, 12, 13, 9, 0),
            LocalDateTime.of(2026, 12, 14, 9, 0), null, null, null, null);

    private static String pending(WaviEvaluationWorld world) {
        return world.service.chat(world.actor, "do I have anything pending?", List.of(), StampedHistory.SESSION).message();
    }

    private static OrganizationAccessService grants(WaviEvaluationWorld world, Set<Permission> permissions,
                                                    List<TimesheetService.DelegatedTimesheet> delegated) {
        OrganizationAccessService access = mock(OrganizationAccessService.class);
        world.service.useOrganizationAccessService(access);
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(permissions);
        when(world.records.allDelegatedTimesheets(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(delegated);
        return access;
    }

    @Test
    void aDelegatedReviewerIsToldWhatWaitsForTheirReviewAndWhereToReviewIt() {
        WaviEvaluationWorld world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        grants(world, Set.of(Permission.TIMESHEET_VIEW, Permission.TIMESHEET_REVIEW),
                List.of(new TimesheetService.DelegatedTimesheet(SUBMITTED, true)));

        var response = world.service.chat(world.actor, "do I have anything pending?", List.of(), StampedHistory.SESSION);

        assertThat(response.message())
                .startsWith("Waiting for your review through your delegated timesheet review access: 1 submitted timesheet: Vikram Rao")
                .contains("Open Delegated Access and choose Timesheets to review it.")
                .contains("Your own open items:\nNeeds your action:")
                .doesNotContain("Employees don't approve anything");
        assertThat(response.actions()).contains(MyHrConversationIntents.Page.DELEGATED_ACCESS.name());
    }

    @Test
    void aReviewGrantWithNothingWaitingSaysSoInsteadOfDenyingTheGrant() {
        WaviEvaluationWorld world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        grants(world, Set.of(Permission.TIMESHEET_REVIEW), List.of());

        assertThat(pending(world))
                .startsWith("Waiting for your review through your delegated timesheet review access: no submitted timesheets right now.")
                .doesNotContain("Employees don't approve anything");
    }

    @Test
    void viewOnlyAccessAndARevokedGrantLeaveTheEmployeeAnswerAsItWas() {
        WaviEvaluationWorld world = new WaviEvaluationWorld(WaviEvaluationWorld.EMPLOYEE, new WaviEvaluationWorld.Options());
        // View only: the timesheet is visible but not the employee's decision.
        OrganizationAccessService access = grants(world, Set.of(Permission.TIMESHEET_VIEW),
                List.of(new TimesheetService.DelegatedTimesheet(SUBMITTED, false)));
        assertThat(pending(world)).startsWith("Employees don't approve anything in Waypoint");

        // Granted, then revoked between questions: each answer reads the grants afresh.
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(Set.of(Permission.TIMESHEET_REVIEW));
        when(world.records.allDelegatedTimesheets(WaviEvaluationWorld.EMPLOYEE.userId()))
                .thenReturn(List.of(new TimesheetService.DelegatedTimesheet(SUBMITTED, true)));
        assertThat(pending(world)).startsWith("Waiting for your review through your delegated timesheet review access: 1");
        when(access.capabilities(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(Set.of());
        when(world.records.allDelegatedTimesheets(WaviEvaluationWorld.EMPLOYEE.userId())).thenReturn(List.of());
        assertThat(pending(world)).startsWith("Employees don't approve anything in Waypoint");
    }
}
