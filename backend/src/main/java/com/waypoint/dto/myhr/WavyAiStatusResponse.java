package com.waypoint.dto.myhr;

import java.util.List;

/** Whether Wavy AI is enabled for the admin's organization, with its enable/disable history (newest first). */
public record WavyAiStatusResponse(boolean enabled, List<ExternalProcessingApprovalResponse> history) {

    public WavyAiStatusResponse {
        history = history == null ? List.of() : List.copyOf(history);
    }
}
