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
 * The containers the scheduler builds <strong>in Java</strong>, not in FreeMarker.
 *
 * <h2>The hole this test closes</h2>
 * <p>{@code TemplateComplianceTest} renders the templates and checks each container's
 * {@code securityContext}. So it sees <strong>only the templates</strong>. Five containers are
 * built directly with a fabric8 {@code ContainerBuilder} —
 * {@code prepare-s3} (init container), {@code flink-main-container} (twice),
 * {@code spark-driver}, {@code spark-executor} — and <strong>none carried a
 * {@code securityContext}</strong>. They escaped both admission (until run time)
 * and the test.</p>
 *
 * <p>Measurement of 2026-09-26 on k3d, launching the demo job (its code comes from S3, so
 * the {@code prepare-s3} init container exists):</p>
 * <pre>
 *   Warning FailedCreate  pods "…-job-bc629" is forbidden: violates PodSecurity
 *   "restricted:latest": allowPrivilegeEscalation != false (container "prepare-s3" must set
 *   securityContext.allowPrivilegeEscalation=false), unrestricted capabilities
 * </pre>
 * <p>The Job stayed {@code Running} <strong>without any pod</strong>, forever, and the API
 * had nothing to say. It was act 4 of the demo.</p>
 *
 * <p>Since 2026-09-29 (D1), {@code spark-driver} and {@code spark-executor} are no longer built:
 * Spark runs in local mode, in the main container of {@code job.yaml.ftl}, which
 * {@code TemplateComplianceTest} checks. Since 2026-10-06 (ADR 0044), neither are the two
 * {@code flink-main-container}: Flink runs in local mode, the same way.</p>
 */
class JavaBuiltContainersComplianceTest {

    /** The containers built in Java in the scheduler — the list is verified, not assumed. */
    private static final List<String> EXPECTED = List.of(
            "prepare-s3");

    private static final Path SOURCE = Path.of(System.getProperty("rootroot.basedir", ".."),
            "app/src/main/java/graal/systems/system/scheduler/k8s/"
                    + "KubernetesJobSchedulerAdapter.java");

    @Test
    @DisplayName("the Java securityContext is the one PSA restricted requires")
    void theSecurityContextIsRestricted() {
        SecurityContext security = KubernetesJobSchedulerAdapter.restrictedContainerSecurityContext();

        assertThat(security.getAllowPrivilegeEscalation()).isFalse();
        assertThat(security.getPrivileged()).isFalse();
        assertThat(security.getCapabilities().getDrop()).containsExactly("ALL");
        assertThat(security.getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
    }

    @Test
    @DisplayName("EVERY ContainerBuilder in the Java code sets the securityContext, init-containers included")
    void everyJavaBuiltContainerCarriesIt() throws IOException {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        // We read the SOURCE and not a rendered object: building a real Spark or Flink Job requires a
        // Kubernetes client, an instance type catalog and a complete tenant. What this
        // test must guarantee fits in one sentence — no `ContainerBuilder` without securityContext —
        // and that is exactly what the source says.
        Pattern container = Pattern.compile(
                "new ContainerBuilder\\(\\)\\s*\\.withName\\(\"([^\"]+)\"\\)\\s*(\\.\\w+)");
        Matcher matcher = container.matcher(source);

        List<String> found = new ArrayList<>();
        List<String> without = new ArrayList<>();
        while (matcher.find()) {
            found.add(matcher.group(1));
            if (!".withSecurityContext".equals(matcher.group(2))) {
                without.add(matcher.group(1) + " (followed by " + matcher.group(2) + ")");
            }
        }

        assertThat(found).as("containers built in Java").containsExactlyInAnyOrderElementsOf(
                List.of("prepare-s3"));
        assertThat(without).as("Java containers without a securityContext — PSA restricted will refuse the pod")
                .isEmpty();
        assertThat(EXPECTED).allSatisfy(displayName -> assertThat(found).contains(displayName));
    }
}
