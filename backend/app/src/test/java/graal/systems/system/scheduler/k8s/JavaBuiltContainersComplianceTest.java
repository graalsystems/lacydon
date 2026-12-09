package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.fabric8.kubernetes.api.model.SecurityContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les conteneurs que l'ordonnanceur construit <strong>en Java</strong>, pas en FreeMarker.
 *
 * <h2>Le trou que ce test ferme</h2>
 * <p>{@code TemplateComplianceTest} rend les gabarits et verifie le {@code securityContext} de
 * chaque conteneur. Il ne voit donc <strong>que les gabarits</strong>. Cinq conteneurs sont
 * construits directement avec un {@code ContainerBuilder} de fabric8 —
 * {@code prepare-s3} (init-container), {@code flink-main-container} (deux fois),
 * {@code spark-driver}, {@code spark-executor} — et <strong>aucun ne portait de
 * {@code securityContext}</strong>. Ils echappaient a la fois a l'admission (jusqu'a l'execution)
 * et au test.</p>
 *
 * <p>Mesure du 2026-09-26 sur k3d, en lancant le job de demonstration (son code vient de S3, donc
 * l'init-container {@code prepare-s3} existe) :</p>
 * <pre>
 *   Warning FailedCreate  pods "…-job-bc629" is forbidden: violates PodSecurity
 *   "restricted:latest": allowPrivilegeEscalation != false (container "prepare-s3" must set
 *   securityContext.allowPrivilegeEscalation=false), unrestricted capabilities
 * </pre>
 * <p>Le Job restait {@code Running} <strong>sans aucun pod</strong>, pour toujours, et l'API
 * n'avait rien a dire. C'etait l'acte 4 de la demonstration.</p>
 *
 * <p>Depuis le 2026-09-29 (D1), {@code spark-driver} et {@code spark-executor} ne sont plus construits :
 * Spark tourne en mode local, dans le conteneur principal de {@code job.yaml.ftl}, que
 * {@code TemplateComplianceTest} verifie. Depuis le 2026-10-06 (ADR 0044), les deux
 * {@code flink-main-container} non plus : Flink tourne en mode local, de la même façon.</p>
 */
class JavaBuiltContainersComplianceTest {

    /** Les conteneurs construits en Java dans l'ordonnanceur — la liste est verifiee, pas supposee. */
    private static final List<String> ATTENDUS = List.of(
            "prepare-s3");

    private static final Path SOURCE = Path.of(System.getProperty("rootroot.basedir", ".."),
            "app/src/main/java/graal/systems/system/scheduler/k8s/"
                    + "KubernetesJobSchedulerAdapter.java");

    @Test
    @DisplayName("le securityContext Java est celui que PSA restricted exige")
    void theSecurityContextIsRestricted() {
        SecurityContext security = KubernetesJobSchedulerAdapter.restrictedContainerSecurityContext();

        assertThat(security.getAllowPrivilegeEscalation()).isFalse();
        assertThat(security.getPrivileged()).isFalse();
        assertThat(security.getCapabilities().getDrop()).containsExactly("ALL");
        assertThat(security.getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
    }

    @Test
    @DisplayName("CHAQUE ContainerBuilder du Java pose le securityContext, init-containers compris")
    void everyJavaBuiltContainerCarriesIt() throws IOException {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        // On lit la SOURCE et non un objet rendu : construire un vrai Job Spark ou Flink demande un
        // client Kubernetes, un catalogue de types d'instance et un locataire complet. Ce que ce
        // test doit garantir tient en une phrase — aucun `ContainerBuilder` sans securityContext —
        // et c'est exactement ce que la source dit.
        Pattern conteneur = Pattern.compile(
                "new ContainerBuilder\\(\\)\\s*\\.withName\\(\"([^\"]+)\"\\)\\s*(\\.\\w+)");
        Matcher matcher = conteneur.matcher(source);

        List<String> trouves = new ArrayList<>();
        List<String> sans = new ArrayList<>();
        while (matcher.find()) {
            trouves.add(matcher.group(1));
            if (!".withSecurityContext".equals(matcher.group(2))) {
                sans.add(matcher.group(1) + " (suivi de " + matcher.group(2) + ")");
            }
        }

        assertThat(trouves).as("conteneurs construits en Java").containsExactlyInAnyOrderElementsOf(
                List.of("prepare-s3"));
        assertThat(sans).as("conteneurs Java sans securityContext — PSA restricted refusera le pod")
                .isEmpty();
        assertThat(ATTENDUS).allSatisfy(nom -> assertThat(trouves).contains(nom));
    }
}
