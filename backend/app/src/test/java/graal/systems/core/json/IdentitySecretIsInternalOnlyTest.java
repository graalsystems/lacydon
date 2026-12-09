// SPDX-License-Identifier: Apache-2.0
package graal.systems.core.json;

import graal.systems.core.Identity;
import graal.systems.core.Views;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0015 : le secret d'une Identity — le mot de passe d'un agent MCP — ne sort qu'en vue
 * {@code Internal}. Et le piège qui a rendu ce contrôle nécessaire deux fois.
 */
class IdentitySecretIsInternalOnlyTest {

    private static Identity identity() {
        Identity identity = new Identity();
        identity.setId("c007347b");
        identity.setName("agent-mcp");
        identity.setSecret("le-secret-de-l-agent");
        return identity;
    }

    private static JsonMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    void la_vue_public_masque_le_secret_la_vue_internal_le_rend() {
        JsonMapper mapper = mapper();
        assertThat(mapper.writerWithView(Views.Public.class).writeValueAsString(identity()))
                .contains("agent-mcp").doesNotContain("le-secret-de-l-agent");
        assertThat(mapper.writerWithView(Views.Internal.class).writeValueAsString(identity()))
                .contains("le-secret-de-l-agent");
    }

    /**
     * Les neuf modules appellent chacun {@code SharedJacksonConfigurer.configure} avant d'ajouter
     * leurs mixins : le configurateur passe donc plusieurs fois sur le meme constructeur. Il doit
     * etre idempotent, sinon la protection depend de l'ordre des beans.
     */
    @Test
    void le_configurateur_est_idempotent() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        SharedJacksonConfigurer.configure(builder);
        assertThat(builder.build().writerWithView(Views.Public.class).writeValueAsString(identity()))
                .doesNotContain("le-secret-de-l-agent");
    }

    /**
     * <strong>Le piege, mesure le 2026-09-26.</strong> La meme annotation avait d'abord ete posee
     * dans un second mixin, cote {@code iam/api}. Elle etait vraie en test unitaire et FAUSSE dans
     * l'application : {@code addMixIn} REMPLACE l'association pour une classe, et comme chaque
     * module rappelle {@code SharedJacksonConfigurer}, le mixin de {@code shared/core} reprenait
     * la main des qu'un autre module etait configure apres {@code iam}. Le secret sortait en vue
     * Public sur {@code GET /identities/{id}}.
     *
     * <p>Ce test refuse donc qu'un second {@code addMixIn(Identity.class, …)} apparaisse ailleurs
     * dans le depot : il n'y a qu'une seule place pour cette decision.</p>
     */
    @Test
    void un_seul_mixin_pour_Identity_dans_tout_le_depot() throws IOException {
        // user.dir = le repertoire du module (shared/core) ; on remonte jusqu'a backend/, reconnu
        // a son ENV.md — le meme reperage que LiquibaseNeverDropsFirstTest.
        Path backend = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (backend != null && !Files.exists(backend.resolve("ENV.md"))) {
            backend = backend.getParent();
        }
        assertThat(backend).as("racine de backend/ introuvable (repere : ENV.md)").isNotNull();

        List<Path> fautifs;
        try (Stream<Path> fichiers = Files.walk(backend)) {
            fautifs = fichiers
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("/target/"))
                    // Ce fichier-ci porte le motif dans son propre filtre : il s'exclut.
                    .filter(p -> !p.getFileName().toString().equals("IdentitySecretIsInternalOnlyTest.java"))
                    .filter(p -> contient(p, "builder.addMixIn(Identity.class"))
                    .toList();
        }
        assertThat(fautifs)
                .as("un seul addMixIn(Identity.class, …), dans SharedJacksonConfigurer — lire le javadoc de ce test")
                .hasSize(1);
        assertThat(fautifs.get(0).getFileName().toString()).isEqualTo("SharedJacksonConfigurer.java");
    }

    private static boolean contient(Path fichier, String motif) {
        try {
            return Files.readString(fichier).contains(motif);
        } catch (IOException e) {
            return false;
        }
    }
}
