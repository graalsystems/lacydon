package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.RuntimeBuilds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0097 : l'ordonnanceur ne croit la spécification d'un run de construction qu'après l'avoir recoupée — la base
 * avec la TABLE des images, le dépôt avec les métadonnées du LOCATAIRE, les exigences revalidées.
 */
class RuntimeBuildRunTest {

    private static final String REPOSITORY = "registry.example.com/graal-builds/energie-demo";
    private static final RuntimeBuildRun.Settings SETTINGS = RuntimeBuildRun.Settings.of(
            "https://packages.build.operateur.com/pypi/pypi-org/simple/", "python", "linux/amd64", "4Gi", "");
    private static final RuntimeImageResolver IMAGES = TestRuntimeImages.of(Map.of(
            "python", "registry.example.com/graal-runtime/python:245e@sha256:" + "c".repeat(64)));

    private Tenant tenant;
    private JobRun run;

    @BeforeEach
    void before() {
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setMetadata(new Metadata());
        this.tenant.getMetadata().set(RuntimeBuilds.KEY_REPOSITORY, REPOSITORY);
        this.run = new JobRun();
        this.run.setId("run-1");
        this.run.setMetadata(new Metadata());
    }

    private void spec(String base, String repository, List<String> requirements) {
        this.run.getMetadata().set(RuntimeBuilds.RUN_METADATA, RuntimeBuilds.spec("rt-1", "v1", base,
                "registry.example.com/graal-runtime/python:245e@sha256:" + "c".repeat(64), repository, requirements));
    }

    private static void assertInvalid(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(InternalException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo("RUNTIME_BUILD_INVALID"));
    }

    @Test
    @DisplayName("Le modèle : base de la table, cible = dépôt du locataire + id du run, exigences revalidées, egress borné")
    void model() {
        spec("python", REPOSITORY + "/runtime-rt-1", List.of("pandas==2.2.3"));
        Map<String, Object> model = RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES);
        assertThat(model).containsEntry("target", REPOSITORY + "/runtime-rt-1:run-1")
                .containsEntry("registry", "registry.example.com")
                .containsEntry("requirements", "pandas==2.2.3\n")
                .containsEntry("insecure", false)
                .containsEntry("pipTrustedHost", "");
        assertThat(RuntimeBuildRun.destinations(model)).containsExactly("registry.example.com:443", "packages.build.operateur.com:443");
        assertThat(RuntimeBuildRun.fqdns(RuntimeBuildRun.destinations(model))).containsExactly("registry.example.com", "packages.build.operateur.com");
    }

    @Test
    @DisplayName("Une spécification qui vise le dépôt d'un AUTRE locataire, ou une base hors liste : 400, rien de rendu")
    void forgedSpecificationsAreRefused() {
        spec("python", "registry.example.com/graal-builds/un-autre/runtime-rt-1", List.of("pandas==2.2.3"));
        assertInvalid(() -> RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES));
        spec("jupyter", REPOSITORY + "/runtime-rt-1", List.of("pandas==2.2.3"));
        assertInvalid(() -> RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES));
        spec("python", REPOSITORY + "/runtime-rt-1", List.of("--index-url=http://evil/simple"));
        assertInvalid(() -> RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES));
        this.run.getMetadata().any().remove(RuntimeBuilds.RUN_METADATA);
        assertInvalid(() -> RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES));
    }

    @Test
    @DisplayName("Sans index pip ou sans dépôt du locataire : 501 runtime-build")
    void disabled() {
        spec("python", REPOSITORY + "/runtime-rt-1", List.of("pandas==2.2.3"));
        assertThatThrownBy(() -> RuntimeBuildRun.model(this.tenant, this.run,
                RuntimeBuildRun.Settings.of("", "python", null, null, null), IMAGES)).isInstanceOf(FeatureDisabledException.class);
        this.tenant.getMetadata().any().remove(RuntimeBuilds.KEY_REPOSITORY);
        assertThatThrownBy(() -> RuntimeBuildRun.model(this.tenant, this.run, SETTINGS, IMAGES)).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("Boucle locale : registre HTTP déclaré « insecure », index HTTP en trusted-host, ports explicites")
    void localLoop() {
        this.tenant.getMetadata().set(RuntimeBuilds.KEY_REPOSITORY, "k3d-graalbuild-registry:5000/graal-builds/energie-demo");
        spec("python", "k3d-graalbuild-registry:5000/graal-builds/energie-demo/runtime-rt-1", List.of("tabulate==0.9.0"));
        Map<String, Object> model = RuntimeBuildRun.model(this.tenant, this.run,
                RuntimeBuildRun.Settings.of("http://graalbuild-pypi:8080/simple/", "python", "linux/amd64", "1Gi", "k3d-graalbuild-registry:5000"),
                TestRuntimeImages.of(Map.of("python", "k3d-graalbuild-registry:5000/graal-runtime/python:3.11")));
        assertThat(model).containsEntry("insecure", true).containsEntry("pipTrustedHost", "graalbuild-pypi");
        assertThat(RuntimeBuildRun.destinations(model)).containsExactly("k3d-graalbuild-registry:5000", "graalbuild-pypi:8080");
        assertThat(RuntimeBuildRun.fqdns(RuntimeBuildRun.destinations(model))).isEmpty();
    }
}
