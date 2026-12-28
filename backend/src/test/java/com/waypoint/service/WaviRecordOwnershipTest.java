package com.waypoint.service;

import com.waypoint.dto.myhr.DocumentRequestResponse;
import com.waypoint.enums.DocumentRequestStatus;
import com.waypoint.enums.RequestedDocumentType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A record's values belong to the person the record is ABOUT, not to everyone it names. A document request names who
 * it is about, who requested it and who prepares it; a timesheet names its reviewer; a people row names the manager.
 * An answer that puts a record's dates or figures on one of those other people, without naming the person the record
 * is about, is not accepted on the deterministic check alone: whether it means the role ("[P2] must prepare it by Dec
 * 12") or makes the values theirs ("[P2]'s offer letter starts on Sep 1") goes to the evidence review. Synthetic data,
 * no paid call.
 */
class WaviRecordOwnershipTest {

    // --- The verifier: owner and role people on one record ------------------------------------------------------------

    /** An offer letter about [P1], requested by [P1], prepared by [P2], waiting on the user's approval. */
    private static WaviAnswerVerifier.Evidence offerLetter() {
        String result = """
                Document requests you can see that match: 1; by status: SUBMITTED 1.
                - about [P1] | requested by [P1] | assigned to [P2] (prepares the document) | type OFFER_LETTER | title Offer letter copy | SUBMITTED | due 2026-12-12 | requested 2026-12-02 | offered job title Data Analyst | start date 2026-09-01 | waiting on: you (Company Admin approval)
                """;
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(result, true, List.of(new WaviToolResult.Row("[P1]", "SUBMITTED", null, null, Map.of(),
                Map.of("requested", LocalDate.of(2026, 12, 2), "due", LocalDate.of(2026, 12, 12)))
                .asRecord(WaviToolResult.Module.DOCUMENT_REQUEST, "OFFER_LETTER", java.util.Set.of("ADMIN_APPROVAL"))));
        return evidence;
    }

    @Test
    void aKindOfRecordSaidOfThePersonWhoOnlyPreparesItIsNotAcceptedUnchecked() {
        // No date or figure: the record's terms (its job title) put on the one preparing it.
        assertThat(kinds("[P2]'s offer letter is for a Data Analyst role.", offerLetter()))
                .containsExactly(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(kinds("[P1]'s offer letter is for a Data Analyst role, and [P2] prepares it.", offerLetter())).isEmpty();
        // The user's own step on it: not a claim that the record is theirs.
        assertThat(kinds("You have an offer letter waiting for your approval.", offerLetter())).isEmpty();
    }

    private static List<WaviAnswerVerifier.Kind> kinds(String answer, WaviAnswerVerifier.Evidence evidence) {
        return WaviAnswerVerifier.verify(answer, evidence).stream().map(WaviAnswerVerifier.Problem::kind).toList();
    }

    @Test
    void aRecordsDateOnTheOnePersonWhoOnlyPreparesItIsNotAcceptedUnchecked() {
        // The date and the kind of record both put on [P2]: each is a question for the review, never accepted as is.
        assertThat(kinds("[P2]'s offer letter for a Data Analyst role starts on 2026-09-01.", offerLetter()))
                .isNotEmpty().containsOnly(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(kinds("The offer letter for [P2] is due on 2026-12-12.", offerLetter()))
                .isNotEmpty().containsOnly(WaviAnswerVerifier.Kind.ASSOCIATION);
    }

    @Test
    void theSameValuesWithThePersonTheRecordIsAboutAreAccepted() {
        assertThat(kinds("[P1]'s offer letter (Data Analyst) starts on 2026-09-01; [P2] prepares it.", offerLetter())).isEmpty();
        assertThat(kinds("[P2] is preparing [P1]'s offer letter, due 2026-12-12.", offerLetter())).isEmpty();
        assertThat(kinds("- Offer letter copy for [P1], assigned to [P2], due 2026-12-12, requested 2026-12-02", offerLetter()))
                .isEmpty();
        // A list row under a heading that names the person: the heading identifies the record.
        assertThat(kinds("[P1]'s requests:\n- Offer letter copy, prepared by [P2], due 2026-12-12", offerLetter())).isEmpty();
    }

    @Test
    void aValueOnSomeoneTheRecordDoesNotNameIsStillAMisattribution() {
        assertThat(kinds("[P3]'s offer letter starts on 2026-09-01.", offerLetter()))
                .contains(WaviAnswerVerifier.Kind.MISATTRIBUTED).doesNotContain(WaviAnswerVerifier.Kind.ASSOCIATION);
    }

    @Test
    void aTimesheetsHoursAreItsOwnersNotItsReviewers() {
        String result = """
                Timesheets you can see that match: 1; by status: APPROVED 1.
                - [P1] | 2026-11-02 to 2026-11-08 | APPROVED | 40 h | reviewed by [P3] | reviewed 2026-11-09
                """;
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(result, true, List.of(new WaviToolResult.Row("[P1]", "APPROVED", LocalDate.of(2026, 11, 2),
                LocalDate.of(2026, 11, 8), Map.of("hours", new BigDecimal("40")), Map.of("reviewed", LocalDate.of(2026, 11, 9)))));

        assertThat(kinds("[P3] logged 40 h.", evidence)).containsExactly(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(kinds("[P1] logged 40 h, and [P3] approved it on 2026-11-09.", evidence)).isEmpty();
    }

    @Test
    void aListedPersonsFiguresAreTheirsNotTheirManagers() {
        // A text row with no typed record: the person it opens with is the one it is about.
        String result = """
                People you can see: 2.
                - [P1] | HR | job title HR Business Partner | manager [P4] | their direct reports: 5
                - [P4] | COMPANY_ADMIN | job title Administrator | their direct reports: 1
                """;
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(result, true);

        assertThat(kinds("[P4] has 5 direct reports.", evidence)).containsExactly(WaviAnswerVerifier.Kind.ASSOCIATION);
        assertThat(kinds("[P1] has 5 direct reports and reports to [P4].", evidence)).isEmpty();
        assertThat(kinds("[P4] has 1 direct report.", evidence)).isEmpty();
    }

    @Test
    void theUsersOwnRecordNamedAnywhereInTheSentenceIsTheirs() {
        String result = """
                Document requests you can see that match: 1 (by status: PENDING 1).
                - about you | requested by [P2] | assigned to you (provides the documents) | type EMPLOYMENT_VERIFICATION | PENDING | requested 2026-11-02 | waiting on: you
                """;
        WaviAnswerVerifier.Evidence evidence = new WaviAnswerVerifier.Evidence();
        evidence.addResult(result, true, List.of(new WaviToolResult.Row("you", "PENDING", null, null, Map.of(),
                Map.of("requested", LocalDate.of(2026, 11, 2)))));

        assertThat(kinds("[P2] asked you for an employment verification document on 2026-11-02.", evidence)).isEmpty();
        assertThat(kinds("[P2] requested it on 2026-11-02, and it is waiting on you.", evidence)).isEmpty();
    }

    // --- The whole turn: the evidence review settles it, and a rejected answer is corrected -----------------------------

    private static final ExternalRecordProcessingAuthorization APPROVED = (organization, role) ->
            WaviEvaluationWorld.ORG.equals(organization);
    private static final Pattern ABOUT = Pattern.compile("- about \\[(P\\d+)\\] \\| requested by \\[P\\d+\\] \\| assigned to \\[(P\\d+)\\]");

    private static DocumentRequestResponse request(WaviEvaluationWorld.Person by, WaviEvaluationWorld.Person preparer) {
        return new DocumentRequestResponse("doc-1", by.userId(), null, null, null, null, null, null, by.name(), by.role(),
                preparer.userId(), null, preparer.name(), preparer.role(), RequestedDocumentType.EMPLOYMENT_VERIFICATION,
                "Employment verification letter", List.of(), null, "EMPLOYMENT", "NORMAL", "TO_MANAGER", List.of(),
                List.of(), LocalDate.of(2026, 12, 12), DocumentRequestStatus.PENDING, null, null, null, null, null, null,
                LocalDateTime.of(2026, 12, 2, 9, 0), null, null, null, false);
    }

    @Test
    void anAnswerGivingARecordsDateToItsPreparerIsReviewedAndCorrected() {
        var admin = WaviEvaluationWorld.ADMIN;
        String[] handles = new String[2];
        WaviRecordToolsTest.Model model = new WaviRecordToolsTest.Model(
                WaviRecordToolsTest.call(WaviRecordTools.GET_DOCUMENT_REQUESTS, Map.of()),
                WaviRecordToolsTest.say(m -> {
                    Matcher row = ABOUT.matcher(m.lastResult());
                    assertThat(row.find()).as(m.lastResult()).isTrue();
                    handles[0] = row.group(1);
                    handles[1] = row.group(2);
                    // The reviewer reads the record: the letter is about the requester, not the one preparing it.
                    m.reviewVerdict = "UNSUPPORTED";
                    return "Basis: R1\n[" + handles[1] + "]'s employment verification letter is due 2026-12-12.";
                }),
                WaviRecordToolsTest.say(m -> "Basis: R1\n[" + handles[0] + "]'s employment verification letter is due "
                        + "2026-12-12; [" + handles[1] + "] prepares it."));
        var world = new WaviEvaluationWorld(admin, new WaviEvaluationWorld.Options());
        world.service.useWavyAiAuthorization(APPROVED);
        world.service.useAgentLoop(WaviAgentLoop.withRecordTools(CompliantModel.cite(model), APPROVED,
                WaviAgentLoop.Settings.defaults(true), Clock.systemUTC()));
        when(world.documents.list(admin.userId())).thenReturn(List.of(
                request(WaviEvaluationWorld.COLLEAGUE, WaviEvaluationWorld.HR)));
        // The Company Admin's offer letter approvals read too, so the result is complete (FOUND).
        OfferLetterApprovalService approvals = mock(OfferLetterApprovalService.class);
        when(approvals.list(admin.userId())).thenReturn(new com.waypoint.dto.myhr.OfferLetterApprovalListResponse(0, 0, 0, List.of()));
        world.service.useOfferLetterApprovalService(approvals);

        String reply = world.service.chat(world.actor, "whose letter is due on Dec 12?", List.of(), StampedHistory.SESSION)
                .message();

        String sent = model.everythingSent.toString();
        assertThat(sent.contains("Values to check against their own record")).as(reply + "\n---\n" + model.toolResults).isTrue();
        assertThat(sent).as("the review was asked about the date")
                .contains("Values to check against their own record").contains("2026-12-12");
        assertThat(reply).contains(WaviEvaluationWorld.COLLEAGUE.name() + "'s employment verification letter is due")
                .doesNotContain(WaviEvaluationWorld.HR.name() + "'s employment verification letter");
    }
}
