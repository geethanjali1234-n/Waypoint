package com.waypoint.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wavy answers "what documents can I request?" from WaviRequestableDocuments.TYPES, which mirrors the Request
 * Documents form's own type list. This fails when the two drift apart, so the assistant never lists a type the form
 * doesn't offer or omits one it does.
 */
class WaviRequestableDocumentsCatalogTest {

    private static final Path CATALOG = Path.of("..", "frontend", "src", "pages", "myhr", "features", "documentRequests",
            "selfServiceDocumentCatalog.js");

    @Test
    void theAssistantsTypeListIsTheRequestFormsTypeListInTheSameOrder() throws Exception {
        assertThat(CATALOG).as("the frontend catalog sits beside the backend module").exists();
        String source = Files.readString(CATALOG);
        int start = source.indexOf("export const SELF_SERVICE_DOCUMENT_TYPES = [");
        int end = source.indexOf("];", start);
        assertThat(start).isNotNegative();
        Matcher entry = Pattern.compile("\\['([A-Z0-9_]+)', '([^']+)'\\]").matcher(source.substring(start, end));
        List<List<String>> form = new ArrayList<>();
        while (entry.find()) form.add(List.of(entry.group(1), entry.group(2)));
        List<List<String>> assistant = WaviRequestableDocuments.TYPES.stream()
                .map(type -> List.of(type.id(), type.label())).toList();
        assertThat(assistant).isEqualTo(form);
        // The router's "type" argument can name exactly these types, in the same order.
        assertThat(java.util.Arrays.stream(WaviTools.RequestableType.values()).map(Enum::name).toList())
                .isEqualTo(form.stream().map(List::getFirst).toList());
    }

    @Test
    void namedTypesAreRecognisedByLabelOrCommonNameWithoutGuessingOthers() {
        assertThat(WaviRequestableDocuments.named("Can I request I-140?").id()).isEqualTo("I140");
        assertThat(WaviRequestableDocuments.named("is a perm doc something I can ask for").id()).isEqualTo("PERM");
        assertThat(WaviRequestableDocuments.named("I need my relieving letter").id()).isEqualTo("EXPERIENCE_LETTER");
        assertThat(WaviRequestableDocuments.named("can i get a salary certificate").id()).isEqualTo("SALARY_VERIFICATION");
        assertThat(WaviRequestableDocuments.named("request the signed i983").id()).isEqualTo("I983");
        // Not a form type: nothing is matched, so nothing is promised.
        assertThat(WaviRequestableDocuments.named("Can I request an H-1B extension?")).isNull();
        assertThat(WaviRequestableDocuments.named("What documents can I request?")).isNull();
    }
}
