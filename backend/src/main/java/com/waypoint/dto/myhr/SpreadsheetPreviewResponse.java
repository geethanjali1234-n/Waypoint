package com.waypoint.dto.myhr;

import java.util.List;

/** Read-only cell text of a spreadsheet's visible sheets, for showing an Excel document in the browser. */
public record SpreadsheetPreviewResponse(List<Sheet> sheets) {

    /** One visible sheet; {@code truncated} is true when rows or columns beyond the preview limits were left out. */
    public record Sheet(String name, List<List<String>> rows, boolean truncated) {
    }
}
