package com.waypoint.service;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WaviEvidenceMetadataTest {
    @Test
    void explicitCompletenessTakesPrecedenceOverLegacyResultCode() {
        WaviTool tool = mock(WaviTool.class);
        when(tool.dataClass()).thenReturn(WaviTool.DataClass.PERSONAL);
        var result = new WaviToolResult(WaviToolResult.Kind.ANSWER, "some records", List.of(),
                "ANSWERED", null, List.of(), new WaviToolResult.Evidence(WaviToolResult.Completeness.PARTIAL, 25));
        assertThat(WaviAgentLoop.status(tool, result)).isEqualTo("PARTIAL");
        assertThat(result.evidence().matchingRecords()).isEqualTo(25);
    }

    @Test
    void invalidRecordCountsCannotBecomeEvidence() {
        assertThatThrownBy(() -> new WaviToolResult.Evidence(WaviToolResult.Completeness.COMPLETE, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
