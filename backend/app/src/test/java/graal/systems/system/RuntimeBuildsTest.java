package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0097 : ce que le domaine et l'ordonnanceur partagent pour une construction d'image du locataire. */
class RuntimeBuildsTest {

    private static Dependency d(String name, String version) {
        Dependency d = new Dependency();
        d.setReference(name);
        d.setVersion(version);
        return d;
    }

    private static void assertInvalid(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(InternalException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo("RUNTIME_BUILD_INVALID"));
    }

    @Test
    @DisplayName("Exigences : nom==version, dans l'ordre déclaré, extras admis")
    void requirements() {
        assertThat(RuntimeBuilds.requirements(List.of(d("pandas", "2.2.3"), d("apache-beam[gcp]", "2.60.0"), d(" tabulate ", " 0.9.0 "))))
                .containsExactly("pandas==2.2.3", "apache-beam[gcp]==2.60.0", "tabulate==0.9.0");
    }

    @ParameterizedTest(name = "nom refusé : {0}")
    @ValueSource(strings = {"", "-r", "--index-url", "pandas>=2", "pandas==2", "git+https://x/y", "pandas;os_name=='nt'",
            "../etc", "pandas --extra-index-url http://evil", "a b"})
    void namesThatAreNotPackageNamesAreRefused(String name) {
        assertInvalid(() -> RuntimeBuilds.validate(List.of(d(name, "1.0.0"))));
    }

    @ParameterizedTest(name = "version refusée : {0}")
    @ValueSource(strings = {"", ">=2", "~=2.0", "*", "2.0; python_version<'3'", "2.0 --pre", "latest", "2.0\n--index-url x"})
    void versionsThatAreNotExactAreRefused(String version) {
        assertInvalid(() -> RuntimeBuilds.validate(List.of(d("pandas", version))));
    }

    @Test
    @DisplayName("Aucune dépendance, trop de dépendances, un doublon (casse et séparateurs normalisés) : refusés")
    void boundsAndDuplicates() {
        assertInvalid(() -> RuntimeBuilds.validate(List.of()));
        assertInvalid(() -> RuntimeBuilds.validate(null));
        List<Dependency> many = new ArrayList<>();
        for (int i = 0; i <= RuntimeBuilds.MAX_DEPENDENCIES; i++) {
            many.add(d("p" + i, "1.0"));
        }
        assertInvalid(() -> RuntimeBuilds.validate(many));
        assertInvalid(() -> RuntimeBuilds.validate(List.of(d("Typing_Extensions", "4.12.2"), d("typing-extensions", "4.12.2"))));
    }

    @Test
    @DisplayName("Le dépôt du locataire : métadonnée de l'administrateur, sans barre finale ; grammaire OCI vérifiée")
    void repositoryOfTheTenant() {
        Tenant tenant = new Tenant();
        tenant.setMetadata(new Metadata());
        assertThat(RuntimeBuilds.repository(tenant)).isEmpty();
        tenant.getMetadata().set(RuntimeBuilds.KEY_REPOSITORY, " registry.example.com/graal-builds/acme// ");
        assertThat(RuntimeBuilds.repository(tenant)).contains("registry.example.com/graal-builds/acme");
        assertThat(RuntimeBuilds.isRepository("registry.example.com/graal-builds/acme")).isTrue();
        assertThat(RuntimeBuilds.isRepository("k3d-graalbuild-registry:5000/graal-builds/acme")).isTrue();
        assertThat(RuntimeBuilds.isRepository("Harbor/X")).isFalse();
        assertThat(RuntimeBuilds.isRepository("registry.example.com/a:tag")).isFalse();
        assertThat(RuntimeBuilds.isRepository("registry.example.com")).isFalse();
        assertThat(RuntimeBuilds.target("registry.example.com/graal-builds/acme", "AB-12"))
                .isEqualTo("registry.example.com/graal-builds/acme/runtime-ab-12");
    }

    @Test
    @DisplayName("L'image construite : le dépôt cible épinglé par un digest sha256 bien formé, sinon rien")
    void builtImage() {
        Map<String, Object> spec = RuntimeBuilds.spec("rt", "v", "python", "b", "registry.example.com/graal-builds/acme/runtime-rt", List.of("a==1"));
        String digest = "sha256:" + "0123456789abcdef".repeat(4);
        assertThat(RuntimeBuilds.builtImage(spec, Map.of("digest", digest)))
                .contains("registry.example.com/graal-builds/acme/runtime-rt@" + digest);
        assertThat(RuntimeBuilds.builtImage(spec, Map.of("digest", "sha256:abc"))).isEmpty();
        assertThat(RuntimeBuilds.builtImage(spec, Map.of("digest", digest + "\nX"))).isEmpty();
        assertThat(RuntimeBuilds.builtImage(spec, Map.of())).isEmpty();
        assertThat(RuntimeBuilds.builtImage(null, Map.of("digest", digest))).isEmpty();
    }
}
