package com.waypoint.service;

import com.waypoint.dto.myhr.MyHrTimesheetReportAttentionItem;
import com.waypoint.dto.myhr.MyHrTimesheetReportResponse;
import com.waypoint.dto.myhr.MyHrTimesheetReportRow;
import com.waypoint.dto.myhr.MyHrTimesheetReportSummary;
import com.waypoint.enums.TimesheetStatus;
import com.waypoint.enums.UserRole;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Live defect (testing log 2026-12-14 21:45, outcome=DECLINED reason=outbound-guard:OPAQUE_TOKEN): the Reports page's
 * issue code PENDING_APPROVAL_3_DAYS was sent verbatim. Joined, it has the shape of an opaque identifier, so the outbound
 * guard - correctly - refused to send the whole request and an HR user's report question got no answer. Record tools
 * now write internal codes as words; the guard itself is unchanged.
 */
class WaviProjectionCodesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);

    @Test
    void numberedInternalCodesAreWrittenAsWordsAndEverythingElseIsUnchanged() {
        assertThat(WaviRecordTools.readable("PENDING_APPROVAL_3_DAYS")).isEqualTo("PENDING APPROVAL 3 DAYS");
        assertThat(WaviRecordTools.readable("[REJECTED, PENDING_APPROVAL_3_DAYS]")).isEqualTo("[REJECTED, PENDING APPROVAL 3 DAYS]");
        assertThat(WaviRecordTools.readable("I983_RETURNED_FOR_CORRECTION")).isEqualTo("I983 RETURNED FOR CORRECTION");
        // Statuses and codes without digits, dates and ordinary text are left exactly as they were.
        for (String unchanged : List.of("SUBMITTED", "CHANGES_REQUESTED", "NOT_RECORDED", "2026-11-02", "40 h", "snake_case")) {
            assertThat(WaviRecordTools.readable(unchanged)).isEqualTo(unchanged);
        }
        // The outbound guard still blocks a genuine opaque token.
        assertThat(WaviDataMinimizer.sensitiveShape("ref a1b2c3d4e5f6g7h8i9j0k")).isEqualTo("OPAQUE_TOKEN");
    }

    @Test
    void aTimesheetReportWithAPendingOverThreeDaysIssueCanBeSentToTheModel() {
        var hr = new WaviEvaluationWorld(WaviEvaluationWorld.HR, new WaviEvaluationWorld.Options()).actor;
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.timesheetReport(any(), any(), any(), anyInt())).thenReturn(new MyHrTimesheetReportResponse(
                List.of(new MyHrTimesheetReportRow("ts-1", "u-2", "E-002", "Ravi Teja", UserRole.EMPLOYEE, "Analyst",
                        "hr-a1", "Hari Kumar", LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 8), new BigDecimal("40"),
                        TimesheetStatus.SUBMITTED, List.of("PENDING_APPROVAL_3_DAYS"), LocalDateTime.of(2026, 11, 9, 9, 0),
                        null, null, null)),
                0, 25, 1, 1, new MyHrTimesheetReportSummary(1, 1, new BigDecimal("40"), 1, 0, 0, 0, 1),
                List.of(new MyHrTimesheetReportAttentionItem("PENDING_APPROVAL_3_DAYS", "PENDING_APPROVAL_3_DAYS", 1)),
                List.of(), List.of()));
        WaviTool report = WaviRecordTools.catalog(sources).stream()
                .filter(tool -> tool.name().equals(WaviRecordTools.GET_TIMESHEET_REPORT)).findFirst().orElseThrow();
        var validation = report.schema().validate(Map.of("period", "2026-11-01/2026-11-30"), TODAY);
        assertThat(validation.problem()).isNull();
        String text = report.execute(hr, validation.arguments(), new WaviTool.Context(TODAY)).text();

        assertThat(text).contains("PENDING APPROVAL 3 DAYS").doesNotContain("PENDING_APPROVAL_3_DAYS");
        // What would leave Waypoint passes the outbound guard.
        assertThat(WaviDataMinimizer.sensitiveShape(WaviDataMinimizer.withValuePlaceholders(text, new HashMap<>()))).isNull();
    }

    /**
     * Same mechanism (testing log 2026-12-14, outbound-guard EMAIL/PHONE/LINK): the organization's contact email, phone
     * and website were written into the settings result as plain text, so a Company Admin's settings question was
     * refused as a whole. They are now private values Waypoint fills in locally; nothing else in the result changes.
     */
    @Test
    void organizationSettingsWithContactDetailsCanBeSentToTheModel() {
        var admin = new WaviEvaluationWorld(WaviEvaluationWorld.ADMIN, new WaviEvaluationWorld.Options()).actor;
        WaviRecordTools.Sources sources = mock(WaviRecordTools.Sources.class);
        when(sources.organizationSettings(any())).thenReturn(new com.waypoint.dto.myhr.OrganizationSettingsResponse("org-1", "WPT",
                "hello@example.org", "Waypoint Test Org", "5125550100", "1 Main St", "Austin", "TX", "78701", null,
                "Software", "https://example.org", "12-3456789", null, "Anil Shah", null, null, null, null, null, null));
        WaviTool settings = WaviRecordTools.catalog(sources).stream()
                .filter(tool -> tool.name().equals(WaviRecordTools.GET_ORGANIZATION_SETTINGS)).findFirst().orElseThrow();
        var validation = settings.schema().validate(Map.of(), TODAY);
        assertThat(validation.problem()).isNull();
        String text = settings.execute(admin, validation.arguments(), new WaviTool.Context(TODAY)).text();

        assertThat(text).contains("Waypoint Test Org").contains("organization code WPT")
                .contains(WaviDataMinimizer.privateValue("hello@example.org"))
                .contains(WaviDataMinimizer.privateValue("5125550100"))
                .contains(WaviDataMinimizer.privateValue("https://example.org"));
        String outbound = WaviDataMinimizer.withValuePlaceholders(text, new HashMap<>());
        assertThat(outbound).doesNotContain("hello@example.org").doesNotContain("5125550100").doesNotContain("example.org");
        assertThat(WaviDataMinimizer.sensitiveShape(outbound)).isNull();
    }
}
