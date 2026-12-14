package com.waypoint.service;

import com.waypoint.dto.myhr.SpreadsheetPreviewResponse;
import com.waypoint.exception.BusinessException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.SheetVisibility;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Service;

/**
 * Reads .xlsx and .xls workbooks into plain cell text so reviewers can see them in the browser.
 * Like timesheet extraction, formulas are never evaluated (cached results only) and hidden sheets,
 * rows and columns are left out, so the preview shows what the file shows when opened in Excel.
 */
@Service
public class SpreadsheetPreviewService {

    static final int MAX_SHEETS = 10;
    static final int MAX_ROWS = 500;
    static final int MAX_COLUMNS = 50;

    public static boolean isSpreadsheet(String fileName, byte[] content) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".xlsx") || lower.endsWith(".xlsm") || lower.endsWith(".xls")) {
            return true;
        }
        // OLE2 (.xls) signature; zip-based .xlsx is only trusted together with its extension above.
        return content != null && content.length >= 8
                && (content[0] & 0xFF) == 0xD0 && (content[1] & 0xFF) == 0xCF
                && (content[2] & 0xFF) == 0x11 && (content[3] & 0xFF) == 0xE0;
    }

    public SpreadsheetPreviewResponse preview(byte[] content) {
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            DataFormatter formatter = new DataFormatter(Locale.US);
            formatter.setUseCachedValuesForFormulaCells(true);
            List<SpreadsheetPreviewResponse.Sheet> sheets = new ArrayList<>();
            for (int index = 0; index < workbook.getNumberOfSheets() && sheets.size() < MAX_SHEETS; index++) {
                if (workbook.getSheetVisibility(index) != SheetVisibility.VISIBLE) {
                    continue;
                }
                sheets.add(sheet(workbook.getSheetAt(index), formatter));
            }
            return new SpreadsheetPreviewResponse(sheets);
        } catch (IOException | RuntimeException exception) {
            throw new BusinessException("This spreadsheet could not be read for preview. Download the original to open it.");
        }
    }

    private static SpreadsheetPreviewResponse.Sheet sheet(Sheet sheet, DataFormatter formatter) {
        List<List<String>> rows = new ArrayList<>();
        boolean truncated = false;
        for (Row row : sheet) {
            if (row.getZeroHeight()) {
                continue;
            }
            if (rows.size() >= MAX_ROWS) {
                truncated = true;
                break;
            }
            List<String> cells = new ArrayList<>();
            int last = Math.max(row.getLastCellNum(), 0);
            if (last > MAX_COLUMNS) {
                truncated = true;
                last = MAX_COLUMNS;
            }
            for (int column = 0; column < last; column++) {
                if (sheet.isColumnHidden(column)) {
                    continue;
                }
                Cell cell = row.getCell(column);
                cells.add(cell == null ? "" : formatter.formatCellValue(cell).trim());
            }
            while (!cells.isEmpty() && cells.get(cells.size() - 1).isEmpty()) {
                cells.remove(cells.size() - 1);
            }
            rows.add(cells);
        }
        while (!rows.isEmpty() && rows.get(rows.size() - 1).isEmpty()) {
            rows.remove(rows.size() - 1);
        }
        return new SpreadsheetPreviewResponse.Sheet(sheet.getSheetName(), rows, truncated);
    }
}
