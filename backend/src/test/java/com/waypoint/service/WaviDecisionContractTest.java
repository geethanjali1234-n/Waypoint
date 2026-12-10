package com.waypoint.service;

import com.waypoint.enums.UserRole;
import com.waypoint.service.WaviQuestionUnderstanding.Domain;
import com.waypoint.service.WaviQuestionUnderstanding.Metric;
import com.waypoint.service.WaviQuestionUnderstanding.Operation;
import com.waypoint.service.WaviQuestionUnderstanding.Period;
import com.waypoint.service.WaviQuestionUnderstanding.Subject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE capability contract of the shared interpretation: a decision is made only from what a question states, and a
 * tool call answers it only when the call's validated arguments, read back through the shared tool-meaning mapping
 * ({@link WaviQuestionUnderstanding#from}), agree on domain, operation, subject, status, period and answer detail.
 * Built from interpretations, not sentences: no wording is involved.
 */
class WaviDecisionContractTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);

    private static WaviQuestionUnderstanding asked(Domain domain, Operation operation, Subject subject, Period period,
                                                   Metric metric, Map<String, Object> filters) {
        return new WaviQuestionUnderstanding(domain, operation, subject, period, metric, filters, false);
    }

    private static WaviQuestionUnderstanding tool(String tool, Map<String, Object> arguments) {
        return WaviQuestionUnderstanding.from(tool, arguments, TODAY);
    }

    @Test
    void ownRecordsNeedStatedOwnershipAndNeverStandInForAReviewQueue() {
        var count = asked(Domain.TIMESHEET, Operation.COUNT, Subject.VERIFIED_USER, Period.NONE, Metric.NONE, Map.of());
        // A first person that names the actor, not the owner: no decision, for any role.
        for (UserRole role : UserRole.values()) assertThat(count.decision(role, false)).as(role.name()).isNull();
        // Stated ownership: the user's own list (which states its count).
        assertThat(count.decision(UserRole.HR, true).tool()).isEqualTo(WaviTools.LIST_MY_TIMESHEETS);

        // Waiting work of unstated owner: the review queue for a reviewer, never their own records; own for an Employee.
        var waiting = asked(Domain.TIMESHEET, Operation.LIST, Subject.ROLE_DEPENDENT, Period.NONE, Metric.SUMMARY,
                Map.of("status", "PENDING"));
        var queue = tool(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "LIST"));
        var own = tool(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "SUBMITTED"));
        assertThat(waiting.agrees(queue, UserRole.HR)).isTrue();
        assertThat(waiting.agrees(own, UserRole.HR)).isFalse();
        assertThat(waiting.agrees(own, UserRole.EMPLOYEE)).isTrue();
        assertThat(waiting.agrees(queue, UserRole.EMPLOYEE)).isFalse();
        assertThat(waiting.decision(UserRole.COMPANY_ADMIN, false).tool()).isEqualTo(WaviTools.GET_REVIEW_QUEUE);
    }

    @Test
    void aCountIsNotAnsweredByADifferentOperation() {
        var countQueue = asked(Domain.TIMESHEET, Operation.COUNT, Subject.ROLE_DEPENDENT, Period.NONE, Metric.NONE,
                Map.of("status", "PENDING"));
        assertThat(countQueue.agrees(tool(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "COUNT")),
                UserRole.HR)).isTrue();
        var list = asked(Domain.TIMESHEET, Operation.LIST, Subject.ROLE_DEPENDENT, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(list.agrees(tool(WaviTools.GET_REVIEW_QUEUE, Map.of("queue", "TIMESHEETS", "detail", "COUNT")),
                UserRole.HR)).as("a list asked, a bare count answered").isFalse();
        // A list asked is not answered by the single most recent record.
        var requests = asked(Domain.DOCUMENT_REQUEST, Operation.LIST, Subject.VERIFIED_USER, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(requests.agrees(tool(WaviTools.GET_MY_REQUESTS, Map.of("kind", "DOCUMENT_REQUEST")), UserRole.EMPLOYEE)).isFalse();
        assertThat(requests.agrees(tool(WaviTools.LIST_MY_REQUESTS, Map.of("kind", "DOCUMENT_REQUEST")), UserRole.EMPLOYEE)).isTrue();
    }

    @Test
    void peopleAreNotRecordsAndNavigationIsNotALookup() {
        var people = asked(Domain.PEOPLE, Operation.COUNT, Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.NONE, Map.of());
        assertThat(people.agrees(tool(WaviTools.GET_PEOPLE_SUMMARY, Map.of()), UserRole.COMPANY_ADMIN)).isTrue();
        assertThat(people.agrees(tool(WaviTools.GET_TEAM_TIMESHEETS, Map.of()), UserRole.COMPANY_ADMIN)).isFalse();

        var navigate = asked(Domain.TIMESHEET, Operation.NAVIGATE, Subject.VERIFIED_USER, Period.NONE, Metric.NONE, Map.of());
        var page = tool(WaviTools.OPEN_PAGE, Map.of("page", "TIMESHEETS"));
        assertThat(navigate.agrees(page, UserRole.EMPLOYEE)).isTrue();
        assertThat(navigate.agrees(tool(WaviTools.LIST_MY_TIMESHEETS, Map.of()), UserRole.EMPLOYEE)).isFalse();
        var lookup = asked(Domain.TIMESHEET, Operation.LIST, Subject.VERIFIED_USER, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(lookup.agrees(page, UserRole.EMPLOYEE)).isFalse();
    }

    @Test
    void statusPeriodAndAnswerDetailArePreserved() {
        var rejected = asked(Domain.TIMESHEET, Operation.LIST, Subject.VERIFIED_USER, Period.NONE, Metric.SUMMARY,
                Map.of("status", "REJECTED"));
        assertThat(rejected.agrees(tool(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "REJECTED")), UserRole.EMPLOYEE)).isTrue();
        assertThat(rejected.agrees(tool(WaviTools.LIST_MY_TIMESHEETS, Map.of()), UserRole.EMPLOYEE)).as("status dropped").isFalse();
        var unfiltered = asked(Domain.TIMESHEET, Operation.LIST, Subject.VERIFIED_USER, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(unfiltered.agrees(tool(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "REJECTED")), UserRole.EMPLOYEE))
                .as("status invented").isFalse();

        var submitted = asked(Domain.TIMESHEET, Operation.GET, Subject.VERIFIED_USER, Period.LATEST, Metric.SUBMISSION_DATE, Map.of());
        assertThat(submitted.agrees(tool(WaviTools.GET_MY_TIMESHEETS, Map.of("period", "LATEST", "detail", "SUBMISSION_DATE")),
                UserRole.EMPLOYEE)).isTrue();
        assertThat(submitted.agrees(tool(WaviTools.GET_MY_TIMESHEETS, Map.of("period", "LATEST", "detail", "STATUS")),
                UserRole.EMPLOYEE)).as("date asked, status answered").isFalse();
        assertThat(submitted.agrees(tool(WaviTools.GET_MY_TIMESHEETS, Map.of("period", "WEEK", "detail", "SUBMISSION_DATE")),
                UserRole.EMPLOYEE)).as("latest asked, a week answered").isFalse();
        // The interpretation's own decision carries exactly that meaning.
        var decided = submitted.decision(UserRole.EMPLOYEE, true);
        assertThat(submitted.agrees(tool(decided.tool(), decided.arguments()), UserRole.EMPLOYEE)).isTrue();
    }

    @Test
    void aFollowUpKeepsTheOwnershipOfTheAnswerItContinues() {
        var previous = tool(WaviTools.LIST_MY_TIMESHEETS, Map.of("status", "APPROVED"));
        var frame = WaviQuestionFrame.of("how many of them");
        var followUp = WaviQuestionUnderstanding.asked(frame, previous);
        if (followUp.domain() == Domain.TIMESHEET) {
            assertThat(followUp.subject()).isEqualTo(Subject.VERIFIED_USER);
            assertThat(followUp.filters()).containsEntry("status", "APPROVED");
        }
        // Inherited ownership is stated ownership: the same records, with the status kept.
        var inherited = asked(Domain.TIMESHEET, Operation.COUNT, Subject.VERIFIED_USER, Period.NONE, Metric.NONE,
                Map.of("status", "APPROVED"));
        var decided = inherited.decision(UserRole.EMPLOYEE, true);
        assertThat(decided.tool()).isEqualTo(WaviTools.LIST_MY_TIMESHEETS);
        assertThat(decided.arguments()).containsEntry("status", "APPROVED");
    }

    @Test
    void noDecisionReachesBeyondTheVerifiedRole() {
        var team = asked(Domain.TIMESHEET, Operation.LIST, Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(team.decision(UserRole.EMPLOYEE, true)).isNull();
        assertThat(team.decision(UserRole.HR, true).tool()).isEqualTo(WaviTools.GET_TEAM_TIMESHEETS);
        var headcount = asked(Domain.PEOPLE, Operation.COUNT, Subject.AUTHORIZED_SCOPE, Period.NONE, Metric.NONE, Map.of());
        assertThat(headcount.decision(UserRole.EMPLOYEE, true)).isNull();
        var queue = asked(Domain.DOCUMENT_REQUEST, Operation.LIST, Subject.ROLE_DEPENDENT, Period.NONE, Metric.SUMMARY, Map.of());
        assertThat(queue.decision(UserRole.EMPLOYEE, false).tool()).isNotEqualTo(WaviTools.GET_REVIEW_QUEUE);
    }
}
