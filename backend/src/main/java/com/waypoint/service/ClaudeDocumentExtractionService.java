package com.waypoint.service;

import com.waypoint.dto.myhr.ParsedTimesheetResponse;
import com.waypoint.dto.myhr.TimesheetEntryResponse;
import com.waypoint.enums.TimesheetEntryType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Vision-based fallback for reading a timesheet document when the local, deterministic
 * parser (regex/table matching plus local Tesseract OCR) can't read it - most commonly a
 * scanned PDF or photographed image on a machine without Tesseract installed. Disabled
 * unless an API key is configured; never invents data the model didn't actually report.
 */
@Service
public class ClaudeDocumentExtractionService {
    private static final Logger log = LoggerFactory.getLogger(ClaudeDocumentExtractionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TOKENS = 4096;
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final RestClient restClient;
    private String apiKey;
    private final String apiUrl;
    private final String model;
    /** The shared cumulative cap (see ClaudeSpendConfiguration); no cap unless Spring supplies one. */
    private ClaudeSpendLimiter spendLimiter = ClaudeSpendLimiter.fromSettings(0, null);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shareSpendLimiter(ClaudeSpendLimiter shared) {
        if (shared != null) this.spendLimiter = shared;
    }

    public ClaudeDocumentExtractionService(
            RestClient.Builder restClientBuilder,
            @Value("${waypoint.myhr.timesheet-document-ai.api-key:}") String apiKey,
            @Value("${waypoint.myhr.timesheet-document-ai.api-url:https://api.anthropic.com/v1/messages}") String apiUrl,
            @Value("${waypoint.myhr.timesheet-document-ai.model:claude-sonnet-5}") String model) {
        this.restClient = restClientBuilder.build();
        this.apiKey = apiKey;
        this.apiUrl = apiUrl;
        this.model = model;
    }

    /**
     * Timesheet OCR's own Claude key (CLAUDE_TIMESHEET_OCR_API_KEY), so its usage shows separately from Wavy's in the
     * Claude Console. When it is unset or blank, OCR keeps using the key above, exactly as before.
     */
    @Value("${waypoint.myhr.timesheet-document-ai.dedicated-api-key:}")
    void useDedicatedApiKey(String dedicatedApiKey) {
        if (StringUtils.hasText(dedicatedApiKey)) this.apiKey = dedicatedApiKey.strip();
    }

    /**
     * Off switch that does not depend on the shared Claude key: this reader sends an uploaded scan to Claude and has no
     * organization-approval gate, so a deployment that sets CLAUDE_API_KEY for chat can still keep it off
     * ({@code waypoint.myhr.timesheet-document-ai.enabled=false}). Default true: existing behaviour is unchanged.
     */
    @org.springframework.beans.factory.annotation.Value("${waypoint.myhr.timesheet-document-ai.enabled:true}")
    private boolean enabled = true;

    void enabled(boolean value) {
        this.enabled = value;
    }

    public boolean isConfigured() {
        return enabled && StringUtils.hasText(apiKey);
    }

    public Optional<ParsedTimesheetResponse> extract(byte[] bytes, String fileName, String documentId, String dateOrder) {
        if (!isConfigured() || bytes == null || bytes.length == 0) return Optional.empty();
        String mediaType = mediaTypeFor(fileName);
        if (mediaType == null) return Optional.empty();

        try {
            String replyText = requestExtraction(bytes, mediaType, dateOrder);
            return replyText == null ? Optional.empty() : toResponse(replyText, fileName, documentId);
        } catch (ClaudeChatClient.ClaudeSpendLimitException capped) {
            // Fail closed: nothing was sent. The caller continues with the local parser's result.
            log.info("Claude document extraction skipped: the configured spending cap was reached or cannot be verified");
            return Optional.empty();
        } catch (RestClientException exception) {
            log.warn("Claude document extraction request failed for {}", fileName, exception);
            return Optional.empty();
        } catch (Exception exception) {
            log.warn("Claude document extraction response could not be read for {}", fileName, exception);
            return Optional.empty();
        }
    }

    /** Extracts spreadsheet cells to text before asking Claude; Claude does not receive raw XLSX bytes. */
    public Optional<ParsedTimesheetResponse> extractSpreadsheet(byte[] bytes, String fileName, String documentId, String dateOrder) {
        if (!isConfigured() || bytes == null || bytes.length == 0) return Optional.empty();
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            DataFormatter formatter = new DataFormatter();
            StringBuilder text = new StringBuilder();
            for (var sheet : workbook) {
                text.append("SHEET: ").append(sheet.getSheetName()).append('\n');
                for (var row : sheet) {
                    List<String> cells = new ArrayList<>();
                    row.forEach(cell -> cells.add(formatter.formatCellValue(cell)));
                    if (cells.stream().anyMatch(value -> !value.isBlank())) text.append(String.join(" | ", cells)).append('\n');
                }
            }
            if (text.length() == 0) return Optional.empty();
            String reply = requestTextExtraction(text.toString(), dateOrder);
            return reply == null ? Optional.empty() : toResponse(reply, fileName, documentId);
        } catch (Exception exception) {
            log.warn("Claude spreadsheet extraction failed for {}", fileName, exception);
            return Optional.empty();
        }
    }

    private String mediaTypeFor(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        return null;
    }

    private String requestExtraction(byte[] bytes, String mediaType, String dateOrder) {
        String base64 = Base64.getEncoder().encodeToString(bytes);
        String blockType = mediaType.equals("application/pdf") ? "document" : "image";

        var fileBlock = JSON.createObjectNode();
        fileBlock.put("type", blockType);
        var source = fileBlock.putObject("source");
        source.put("type", "base64");
        source.put("media_type", mediaType);
        source.put("data", base64);

        var textBlock = JSON.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", prompt(dateOrder));

        var content = JSON.createArrayNode();
        content.add(fileBlock);
        content.add(textBlock);

        var message = JSON.createObjectNode();
        message.put("role", "user");
        message.set("content", content);

        var messages = JSON.createArrayNode();
        messages.add(message);

        var requestBody = JSON.createObjectNode();
        requestBody.put("model", model);
        requestBody.put("max_tokens", MAX_TOKENS);
        requestBody.set("messages", messages);

        // Reserve the worst case against the shared ledger BEFORE sending (in-flight requests count immediately), then
        // settle from the response's usage. Images are downscaled by the API, so their input is bounded; a PDF is
        // estimated from its size (deliberately high). An unknown cost can only make the cap stricter.
        ClaudeSpendLimiter.Prices rates = ClaudeSpendLimiter.Prices.forModel(model);
        double reserved = 0;
        if (spendLimiter.enabled()) {
            long fileTokens = "image".equals(blockType) ? 6_000 : bytes.length / 10L + 1_000;
            long textTokens = prompt(dateOrder).length() / 2L + 200;
            reserved = spendLimiter.reserve(rates.worstCase((int) Math.min(Integer.MAX_VALUE, fileTokens + textTokens), MAX_TOKENS));
        }
        JsonNode response;
        try {
            response = restClient.post()
                    .uri(apiUrl)
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (org.springframework.web.client.RestClientResponseException rejected) {
            int code = rejected.getStatusCode().value();
            // A rejected request (4xx other than timeout/rate limit) was not processed: nothing was spent.
            if (code >= 400 && code < 500 && code != 408 && code != 429) spendLimiter.release(reserved);
            throw rejected;
        }
        if (response != null && response.path("usage").isObject()) {
            JsonNode usage = response.path("usage");
            spendLimiter.settle(reserved, new ClaudeChatClient.RouteUsage(usage.path("input_tokens").asInt(0),
                    usage.path("output_tokens").asInt(0), usage.path("cache_creation_input_tokens").asInt(0),
                    usage.path("cache_read_input_tokens").asInt(0)), rates);
        } // a response without usage leaves the worst-case reservation in place

        if (response == null) return null;
        JsonNode contentArray = response.path("content");
        if (!contentArray.isArray() || contentArray.isEmpty()) return null;
        for (JsonNode block : contentArray) {
            if ("text".equals(block.path("type").asString())) return block.path("text").asString();
        }
        return null;
    }

    private String requestTextExtraction(String spreadsheetText, String dateOrder) {
        String prompt = prompt(dateOrder) + "\nThe following text was extracted from an Excel workbook. Interpret dates and hours from its rows:\n" + spreadsheetText;
        var body = JSON.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", MAX_TOKENS);
        var messages = body.putArray("messages");
        var message = messages.addObject();
        message.put("role", "user");
        var content = message.putArray("content");
        content.addObject().put("type", "text").put("text", prompt);
        try {
            JsonNode response = restClient.post().uri(apiUrl).header("x-api-key", apiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(JsonNode.class);
            if (response == null || !response.path("content").isArray()) return null;
            for (JsonNode block : response.path("content")) if ("text".equals(block.path("type").asText())) return block.path("text").asText();
            return null;
        } catch (RestClientException exception) {
            log.warn("Claude spreadsheet request failed", exception);
            return null;
        }
    }

    private String prompt(String dateOrder) {
        String order = "DMY".equals(dateOrder) ? "day/month/year" : "month/day/year";
        return """
                You are reading an employee timesheet document. Extract every day that shows \
                recorded work hours. Respond with ONLY a JSON array, no markdown code fences, \
                no commentary, in exactly this shape:
                [{"date":"YYYY-MM-DD","hours":8,"description":""}]

                Rules:
                - Include every dated row with explicit hours, including 0, 0.00 and 00:00. Return these as numeric 0.
                - Preserve Holiday in the description when the document labels the date Holiday, including in the payout column.
                - Omit dates with blank or unreadable hours. Never fill gaps between dates.
                - For a month calendar, include only the days of the month named in the calendar heading. \
                Omit the leading and trailing days that belong to the previous or next month.
                - In a calendar cell, the day number and the hours are separate values. Never report the day number as hours.
                - Never invent, estimate, or guess a date or hour value that is not clearly printed or written in the document.
                - Interpret any two-part numeric date in the document as """ + order + """
                 order.
                - "hours" must be a plain decimal number (e.g. 8 or 7.5), not a time range or clock time.
                - "description" is optional free text for that row if present, otherwise an empty string.
                - If you cannot reliably read any dates and hours from this document at all, respond with exactly: []
                """;
    }

    private Optional<ParsedTimesheetResponse> toResponse(String replyText, String fileName, String documentId) {
        String cleaned = replyText.strip();
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("```\\s*$", "").strip();
        }
        JsonNode parsed;
        try {
            parsed = JSON.readTree(cleaned);
        } catch (Exception exception) {
            int start = cleaned.indexOf('[');
            int end = cleaned.lastIndexOf(']');
            if (start < 0 || end <= start) return Optional.empty();
            try {
                parsed = JSON.readTree(cleaned.substring(start, end + 1));
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }
        if (!parsed.isArray() || parsed.isEmpty()) return Optional.empty();

        LocalDate today = LocalDate.now();
        TreeMap<LocalDate, TimesheetEntryResponse> byDate = new TreeMap<>();
        for (JsonNode row : parsed) {
            LocalDate date = parseDate(row.path("date").asString(null));
            BigDecimal hours = parseHours(row.path("hours"));
            if (date == null || hours == null || date.isAfter(today)) continue;
            if (hours.compareTo(BigDecimal.ZERO) < 0 || hours.compareTo(BigDecimal.valueOf(24)) > 0) continue;
            String description = row.path("description").asString("").strip();
            TimesheetEntryType type = TimesheetEntryType.WORK;
            if (hours.signum() == 0) {
                if ("Holiday".equalsIgnoreCase(description)) type = TimesheetEntryType.HOLIDAY;
                else if (description.isBlank() || "None".equalsIgnoreCase(description)) type = TimesheetEntryType.NON_WORKING_DAY;
            }
            byDate.put(date, new TimesheetEntryResponse(
                    date, date.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.US),
                    hours.setScale(2, RoundingMode.HALF_UP), type, description));
        }
        if (byDate.isEmpty()) return Optional.empty();

        if (ChronoUnit.DAYS.between(byDate.firstKey(), byDate.lastKey()) >= 31) keepOnlyFullMonth(byDate);
        LocalDate start = byDate.firstKey();
        LocalDate end = byDate.lastKey();
        if (ChronoUnit.DAYS.between(start, end) >= 31) {
            log.warn("Claude document extraction discarded: the dates span more than 31 days");
            return Optional.empty();
        }

        List<TimesheetEntryResponse> entries = List.copyOf(byDate.values());
        BigDecimal total = entries.stream().map(TimesheetEntryResponse::hoursWorked).reduce(BigDecimal.ZERO, BigDecimal::add);

        String message = "Extracted " + byDate.size() + " day(s) using AI document reading. "
                + "Verify every date and hour against the attached document before submitting.";
        return Optional.of(new ParsedTimesheetResponse(documentId, fileName, start, end,
                total.setScale(2, RoundingMode.HALF_UP), entries, "SUCCESS", message));
    }

    /**
     * A month calendar also prints the neighbouring months' days in its first and last weeks (e.g. Oct 26 - Dec 6
     * around November). When exactly one month has every day present, only that month is kept; otherwise the
     * dates are left alone and the caller rejects the oversized range.
     */
    private void keepOnlyFullMonth(TreeMap<LocalDate, TimesheetEntryResponse> byDate) {
        List<YearMonth> fullMonths = byDate.keySet().stream().map(YearMonth::from).distinct()
                .filter(month -> byDate.subMap(month.atDay(1), true, month.atEndOfMonth(), true).size()
                        == month.lengthOfMonth())
                .toList();
        if (fullMonths.size() != 1) return;
        YearMonth month = fullMonths.getFirst();
        byDate.keySet().removeIf(date -> !YearMonth.from(date).equals(month));
    }

    private LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (Exception exception) {
            return null;
        }
    }

    private BigDecimal parseHours(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        try {
            if (node.isNumber()) return node.decimalValue();
            return new BigDecimal(node.asString().strip());
        } catch (Exception exception) {
            return null;
        }
    }
}
