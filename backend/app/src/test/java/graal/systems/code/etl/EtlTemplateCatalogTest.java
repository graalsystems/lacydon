package graal.systems.code.etl;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shipped gallery (2026-10-06): all its templates load, none is discarded; and a badly formed
 * template is discarded with its reason, without preventing the others from being served.
 */
class EtlTemplateCatalogTest {

    @Test
    @DisplayName("the shipped gallery: two templates, none discarded, each with its parameters and one example per parameter")
    void shippedCatalog() {
        EtlTemplateCatalog catalog = new EtlTemplateCatalog();
        List<LowCodeTemplate> templates = catalog.findTemplates().collectList().block();
        assertThat(catalog.rejected()).isEmpty();
        assertThat(templates).extracting(t -> t.name() + "@" + t.version())
                .containsExactlyInAnyOrder("filter-parquet-s3@1.0.0", "average-per-group-s3@1.0.0");
        for (LowCodeTemplate template : templates) {
            assertThat(template.description()).isNotBlank();
            assertThat(template.parameters()).isNotEmpty()
                    .allSatisfy(p -> assertThat(p.example()).as(template.name() + "." + p.name()).isNotNull());
        }
    }

    @Test
    @DisplayName("a malformed template is discarded and named; the others serve")
    void malformedTemplatesAreRejected() {
        EtlTemplateCatalog catalog = new EtlTemplateCatalog("classpath*:lowcode-test-templates/*/*/metadata.json");
        assertThat(catalog.findTemplates().map(LowCodeTemplate::name).collectList().block()).containsExactly("good");
        assertThat(catalog.rejected()).hasSize(2);
        assertThat(String.join("\n", catalog.rejected()))
                .contains("unknown")
                .contains("badly-named/2.0.0");
    }
}
