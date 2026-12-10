package com.waypoint.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OPT-IN, OFFLINE validation of an external evaluation dataset (docs/wavi-eval/AUTHORING_GUIDE.md). It only reads the
 * file: no model, no provider, no ledger, no harness run. Not part of the normal suite (the name does not end in Test).
 * <pre>
 *   mvnw -o test -Dtest=WaviAgentEvalDatasetValidation -Dwavi.dataset.validate=&lt;path&gt;
 *        [-Dwavi.dataset.allow-placeholders=true]   (the template only)
 *        [-Dwavi.dataset.expect-sha256=&lt;hex&gt;]          (verify a sealed file)
 * </pre>
 * It prints the turn counts per persona and the SHA-256 to put in the ".seal" file.
 */
@EnabledIfSystemProperty(named = "wavi.dataset.validate", matches = ".+")
class WaviAgentEvalDatasetValidation {

    @Test
    void validatesTheDatasetAndPrintsItsChecksum() throws Exception {
        Path file = Path.of(System.getProperty("wavi.dataset.validate"));
        String expected = System.getProperty("wavi.dataset.expect-sha256");
        WaviAgentEvalDataset.Dataset dataset = WaviAgentEvalDataset.load(file, expected == null || expected.isBlank() ? null : expected);
        Map<String, Integer> perPersona = new LinkedHashMap<>();
        dataset.questions().forEach(question -> perPersona.merge(question.person().role().name(), 1, Integer::sum));
        long placeholders = dataset.questions().stream().filter(question -> question.text().startsWith("TODO")).count();
        if (!Boolean.getBoolean("wavi.dataset.allow-placeholders")) {
            assertThat(placeholders).as("turns whose text is still a TODO placeholder").isZero();
        }
        String seal = WaviAgentEvalDataset.sealOf(file);
        if (seal != null) assertThat(seal).as("the .seal file next to the dataset").isEqualToIgnoringCase(dataset.sha256());
        String report = "WAVI_DATASET_VALID name=" + dataset.name() + " conversations=" + dataset.conversations()
                + " turns=" + dataset.turns() + " perPersona=" + perPersona + " placeholders=" + placeholders
                + " sha256=" + dataset.sha256();
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "wavi-dataset-validation.txt"), report + "\n");
    }
}
