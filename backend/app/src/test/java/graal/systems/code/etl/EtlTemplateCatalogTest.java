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
 * La galerie livrée (2026-10-06) : tous ses gabarits se chargent, aucun n'est écarté ; et un gabarit mal
 * formé est écarté avec son motif, sans empêcher les autres de servir.
 */
class EtlTemplateCatalogTest {

    @Test
    @DisplayName("la galerie livrée : deux gabarits, aucun écarté, chacun avec ses paramètres et un exemple par paramètre")
    void shippedCatalog() {
        EtlTemplateCatalog catalog = new EtlTemplateCatalog();
        List<LowCodeTemplate> templates = catalog.findTemplates().collectList().block();
        assertThat(catalog.rejected()).isEmpty();
        assertThat(templates).extracting(t -> t.name() + "@" + t.version())
                .containsExactlyInAnyOrder("filtrer-parquet-s3@1.0.0", "moyenne-par-groupe-s3@1.0.0");
        for (LowCodeTemplate template : templates) {
            assertThat(template.description()).isNotBlank();
            assertThat(template.parameters()).isNotEmpty()
                    .allSatisfy(p -> assertThat(p.example()).as(template.name() + "." + p.name()).isNotNull());
        }
    }

    @Test
    @DisplayName("un gabarit mal formé est écarté et nommé ; les autres servent")
    void malformedTemplatesAreRejected() {
        EtlTemplateCatalog catalog = new EtlTemplateCatalog("classpath*:lowcode-test-templates/*/*/metadata.json");
        assertThat(catalog.findTemplates().map(LowCodeTemplate::name).collectList().block()).containsExactly("bon");
        assertThat(catalog.rejected()).hasSize(2);
        assertThat(String.join("\n", catalog.rejected()))
                .contains("inconnu")
                .contains("mal-nomme/2.0.0");
    }
}
