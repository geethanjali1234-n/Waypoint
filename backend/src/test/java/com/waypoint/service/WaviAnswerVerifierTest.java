package com.waypoint.service;

import com.waypoint.service.WaviAnswerVerifier.Evidence;
import com.waypoint.service.WaviAnswerVerifier.Kind;
import com.waypoint.service.WaviAnswerVerifier.Problem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OFFLINE: the typed-evidence verifier across languages. Evidence is what the model was shown (people as handles);
 * the checks are on figures, dates, handles and placeholders, not on English capitalisation, so a correct answer in
 * Spanish, German, French or Hindi (Latin script) passes and the same fabrication in any of them is caught.
 */
class WaviAnswerVerifierTest {

    private static final String QUEUE = String.join("\n", "3 timesheets from 2 people are waiting for your review:",
            "- [P1] - Mon Nov 2, 2026 to Sun Nov 8, 2026, submitted Wed Nov 4, 2026 at 17:00 (40 hours)",
            "- [P2] - Mon Nov 2, 2026 to Sun Nov 8, 2026, submitted Wed Nov 4, 2026 at 17:00 (38.5 hours)",
            "- [P2] - Mon Oct 26, 2026 to Sun Nov 1, 2026, submitted Wed Oct 28, 2026 at 17:00 (40 hours)");

    private static Evidence evidence(String... results) {
        Evidence evidence = new Evidence();
        for (String result : results) evidence.addResult(result);
        evidence.addContext("2026-11-05");
        evidence.addWords("Wavi Waypoint Company Admin Human Resources Employees Timesheets");
        return evidence;
    }

    private static List<Problem> verify(String answer) {
        return WaviAnswerVerifier.verify(answer, evidence(QUEUE));
    }

    // --- Figures -----------------------------------------------------------------------------------------------------------

    @Test
    void figuresFromTheResultsAreSupportedInAnyLanguage() {
        assertThat(verify("3 timesheets from 2 people are waiting: [P1] and [P2].")).isEmpty();
        assertThat(verify("Hay 3 hojas de horas pendientes de [P1] y [P2], con 40 horas cada una.")).isEmpty();
        assertThat(verify("Es warten 3 Zeiterfassungen von 2 Personen auf Ihre Freigabe, [P2] hat 38,5 Stunden eingetragen.")).isEmpty();
        assertThat(verify("[P2] a 38.5 heures et [P1] en a 40 : 3 feuilles de temps en tout.")).isEmpty();
    }

    @Test
    void anUnsupportedFigureIsRejectedInEveryLanguage() {
        for (String answer : List.of("7 timesheets are waiting.", "Hay 7 hojas de horas pendientes.",
                "Es warten 7 Zeiterfassungen.", "Il y a 7 feuilles de temps.", "[P1] ke 7 timesheets pending hain.")) {
            assertThat(verify(answer)).as(answer).extracting(Problem::kind).contains(Kind.NUMBER);
            assertThat(verify(answer)).as(answer).extracting(Problem::token).contains("7");
        }
    }

    @Test
    void aSumOfThreeFiguresThatTheAnswerDoesNotShowIsNotSupported() {
        // 40 + 38.5 + 40 = 118.5 with no working shown; 6 is no figure, count, sum, ratio or percentage of the results.
        assertThat(verify("Together they logged 118.5 hours.")).extracting(Problem::token).contains("118.5");
        assertThat(verify("That is 6 items in total.")).extracting(Problem::token).contains("6");
    }

    @Test
    void aTotalOfFiguresTheAnswerQuotesIsSupportedWhateverTheNumberOfAddends() {
        assertThat(verify("[P1] logged 40, and [P2] 38.5 and 40: 118.5 hours together.")).isEmpty();
        // A quoted addend that is itself unsupported does not make the total supported.
        assertThat(verify("[P1] logged 41, and [P2] 38.5 and 40: 119.5 hours together.")).extracting(Problem::token)
                .contains("41", "119.5");
    }

    /** A record tool's result as the model sees it: Waypoint's totals per person, then the records. */
    private static final String TOTALS = String.join("\n", "Timesheets you can see that match: 3; by status: SUBMITTED 3.",
            "Hours: 118.5 h in total.", "Per person:", "- [P1]: 40 h in 1 timesheet", "- [P2]: 78.5 h in 2 timesheets");

    @Test
    void anAveragePercentageOrRatioOfStatedFiguresIsSupportedRoundedAsWritten() {
        Evidence evidence = evidence(TOTALS);
        // Intentional (Astra plan, Step 4): a calculated figure is supported when the answer quotes its operands.
        for (String answer : List.of("[P2] averaged 39.25 hours per timesheet (78.5 h over 2).",
                "[P1] logged 40 of the 118.5 hours, 33.8%; [P2] logged 78.5, 66.2%.",
                "1 of the 3 timesheets is [P1]'s, 33.3%.", "[P2] logged 78.5 h, 1.96 times as many as the 40 h of [P1].",
                "[P2] logged 78.5 of the 118.5 hours, 66 percent.")) {
            assertThat(WaviAnswerVerifier.verify(answer, evidence)).as(answer).isEmpty();
        }
        // A wrong average or share is still caught, and so is a share with no working shown (it is merely obtainable).
        for (String answer : List.of("[P2] averaged 47 hours per timesheet.", "[P1] logged 71% of all hours.",
                "[P1] logged about 34% of all hours.")) {
            assertThat(WaviAnswerVerifier.verify(answer, evidence)).as(answer).extracting(Problem::kind).contains(Kind.NUMBER);
        }
    }

    @Test
    void structuralCountsAreRowsAndDistinctPeopleOfOneResult() {
        // 3 list rows and 2 distinct people; the people count does not need to be printed in the result.
        Evidence evidence = evidence("- [P1] week one\n- [P2] week one\n- [P2] week two");
        assertThat(WaviAnswerVerifier.verify("2 people have 3 timesheets.", evidence)).isEmpty();
        assertThat(WaviAnswerVerifier.verify("4 people have timesheets.", evidence)).extracting(Problem::token).contains("4");
    }

    @Test
    void numbersMatchByValueNotByDigitsInsideALongerNumber() {
        Evidence evidence = evidence("Total 2040 minutes, 8.5 hours, 08 days");
        assertThat(WaviAnswerVerifier.verify("8 days and 8,5 hours", evidence)).isEmpty();
        assertThat(WaviAnswerVerifier.verify("40 minutes", evidence)).extracting(Problem::token).contains("40");
        // The fraction of 8.5 is not a figure of its own (and the helper's date, 2026-11-05, has no 6 in it).
        assertThat(WaviAnswerVerifier.verify("6 hours", evidence)).extracting(Problem::token).contains("6");
        assertThat(WaviAnswerVerifier.verify("2 hours", evidence)).extracting(Problem::token).contains("2");
    }

    @Test
    void listMarkersNumberLinesAndAreNotClaims() {
        assertThat(verify("1. first\n2. second\n3) third")).isEmpty();
        assertThat(verify("1. first\n2. second and 9 more")).extracting(Problem::token).contains("9");
    }

    // --- Dates ---------------------------------------------------------------------------------------------------------------

    @Test
    void theSameDateInAnyWrittenFormIsTheSameFact() {
        for (String answer : List.of("Submitted on 2026-11-04.", "Eingereicht am 04.11.2026.", "Enviado el 4/11/2026.",
                "Submitted Nov 4, 2026.", "Enviado el 4 de noviembre de 2026.")) {
            assertThat(verify(answer)).as(answer).isEmpty();
        }
    }

    @Test
    void aDateThatIsNotInTheEvidenceIsRejectedWhateverTheFormat() {
        for (String answer : List.of("Submitted on 2026-11-09.", "Eingereicht am 09.11.2026.", "Submitted Nov 9, 2026.")) {
            assertThat(verify(answer)).as(answer).extracting(Problem::kind).contains(Kind.DATE);
        }
        assertThat(verify("Enviado el 9 de noviembre de 2026.")).extracting(Problem::token).contains("9");
    }

    // --- People and placeholders ---------------------------------------------------------------------------------------------

    @Test
    void onlyHandlesTheModelWasShownAreAccepted() {
        assertThat(verify("[P1] and [P2] are waiting.")).isEmpty();
        assertThat(verify("[P3] is waiting.")).extracting(Problem::kind).containsExactly(Kind.UNKNOWN_HANDLE);
    }

    @Test
    void aPlaceholderMustBeOneTheServerIssued() {
        Evidence evidence = evidence(QUEUE);
        evidence.addResult("[[L1]] - this result is withheld from you.");
        assertThat(WaviAnswerVerifier.verify("Here is your result: [[L1]]", evidence)).isEmpty();
        assertThat(WaviAnswerVerifier.verify("Here is your result: [[L2]]", evidence)).extracting(Problem::kind)
                .containsExactly(Kind.UNKNOWN_PLACEHOLDER);
    }

    @Test
    void aPlainNameNotInTheEvidenceIsRejectedWhereCapitalsMeanNames() {
        assertThat(verify("The manager is Maria Gonzalez.")).extracting(Problem::kind).contains(Kind.NAME);
        // A name inside a longer sentence does not switch the check off (a run of capitals is a name, not German nouns).
        assertThat(verify("Your reporting manager is Maria Gonzalez and she approved it.")).extracting(Problem::kind).contains(Kind.NAME);
        assertThat(verify("Ihr Vorgesetzter ist Maria Gonzalez und sie hat es genehmigt.")).extracting(Problem::kind).contains(Kind.NAME);
        // Product and role names the model may legitimately capitalise are vocabulary, not people.
        assertThat(verify("Ask Human Resources or your Company Admin.")).isEmpty();
        assertThat(verify("Your Company Admin can help.")).isEmpty();
    }

    @Test
    void capitalisedNounsInGermanAreNotTreatedAsNamesButFigureFabricationIsStillCaught() {
        String german = "Ihre Zeiterfassung wurde von Ihrem Vorgesetzten genehmigt, und die Freigabe durch die Personalabteilung "
                + "ist erfolgt. Alle Arbeitsstunden der Woche wurden korrekt erfasst.";
        assertThat(WaviAnswerVerifier.capitalSignalUsable(german)).isFalse();
        assertThat(verify(german)).isEmpty();
        assertThat(verify(german + " Es waren 99 Stunden.")).extracting(Problem::token).contains("99");
        assertThat(WaviAnswerVerifier.capitalSignalUsable("the manager and the team lead reviewed the hours today")).isTrue();
    }

    @Test
    void anEmptyAnswerIsNotAnAnswer() {
        assertThat(verify("")).isNotEmpty();
        assertThat(verify("   ")).isNotEmpty();
    }

    @Test
    void problemsAreReportedWithTheirKindsForLogsAndNeverTheText() {
        List<Problem> problems = verify("7 timesheets for [P9] on 2026-12-01");
        assertThat(WaviAnswerVerifier.kinds(problems)).contains("NUMBER:1", "DATE:1", "UNKNOWN_HANDLE:1");
    }

    @Test
    void aCountQuestionIsAnsweredWithTheNumberTheEvidenceStates() {
        Evidence evidence = new Evidence();
        evidence.addResult("Your approved timesheets (4): week of Oct 5, week of Oct 12, week of Oct 19, week of Oct 26.");
        var count = WaviQuestionUnderstanding.Operation.COUNT;
        // The count is stated: accepted here, and the figure itself is checked against the evidence by verify().
        assertThat(WaviAnswerVerifier.answerType("Four... in fact 4 of your timesheets are approved.", evidence, count)).isEmpty();
        assertThat(WaviAnswerVerifier.verify("4 of your timesheets are approved.", evidence)).isEmpty();
        // Natural prose that never says how many is not an answer to "how many".
        assertThat(WaviAnswerVerifier.answerType("Several of your timesheets have been approved.", evidence, count))
                .extracting(Problem::kind).containsExactly(Kind.MISSING_COUNT);
        // Other answer types are not checked here; nor is a count question whose results state no number.
        assertThat(WaviAnswerVerifier.answerType("Several are approved.", evidence, WaviQuestionUnderstanding.Operation.LIST)).isEmpty();
        Evidence noNumbers = new Evidence();
        noNumbers.addResult("You have no approved timesheets.");
        assertThat(WaviAnswerVerifier.answerType("None of your timesheets are approved yet.", noNumbers, count)).isEmpty();
    }
}
