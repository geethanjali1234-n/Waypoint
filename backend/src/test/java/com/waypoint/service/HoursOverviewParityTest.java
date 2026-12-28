package com.waypoint.service;

import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.dto.myhr.TimesheetResponse;
import com.waypoint.enums.TimesheetStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hours Overview parity: Wavy's TimesheetEffectiveHours.computeViewHours must give the Timesheets page's results
 * (consolidatePeriodEntries in TimesheetsPage.jsx) for identical records. The same fixture,
 * hours-overview/parity-fixture.json, is run by frontend/src/test/pages/myhr/HoursOverviewParity.test.jsx.
 */
class HoursOverviewParityTest {

    private static LocalDateTime time(JsonNode record, String field) {
        JsonNode value = record.get(field);
        return value == null || value.isNull() ? null : LocalDateTime.parse(value.asString());
    }

    @Test
    void wavyComputesTheSameHoursOverviewAsTheTimesheetsPageForEverySharedCase() throws Exception {
        JsonNode fixture;
        try (InputStream in = getClass().getResourceAsStream("/hours-overview/parity-fixture.json")) {
            fixture = new ObjectMapper().readTree(in);
        }
        int cases = 0;
        for (JsonNode testCase : fixture.get("cases")) {
            String name = testCase.get("name").asString();
            List<TimesheetResponse> records = new ArrayList<>();
            for (JsonNode record : testCase.get("records")) {
                List<TimesheetEntryResponse> entries = new ArrayList<>();
                for (JsonNode entry : record.get("entries")) {
                    entries.add(new TimesheetEntryResponse(LocalDate.parse(entry.get("workDate").asString()), null,
                            entry.get("hoursWorked").decimalValue(), null));
                }
                records.add(new TimesheetResponse(record.get("id").asString(), "u-1", "E-1", "Test", null, null, null,
                        null, null, null, entries, null, List.of(), TimesheetStatus.valueOf(record.get("status").asString()),
                        time(record, "submittedAt"), time(record, "createdAt"), time(record, "updatedAt"), null, null,
                        null, null));
            }
            var result = TimesheetEffectiveHours.computeViewHours(records, LocalDate.parse(testCase.get("from").asString()),
                    LocalDate.parse(testCase.get("to").asString()));
            JsonNode expect = testCase.get("expect");
            assertThat(result.total()).as(name).isEqualByComparingTo(expect.get("total").decimalValue());
            assertThat(result.workedDays()).as(name).isEqualTo(expect.get("workedDays").asInt());
            for (Map.Entry<String, JsonNode> day : expect.get("days").properties()) {
                assertThat(result.hoursOn(LocalDate.parse(day.getKey()))).as(name + " " + day.getKey())
                        .isEqualByComparingTo(day.getValue().decimalValue());
            }
            cases++;
        }
        assertThat(cases).isGreaterThanOrEqualTo(9);
    }
}
