package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;
import java.util.regex.Pattern;

/**
 * A preliminary step of a one-off docker job (2026-10-26): an init container of the run's pod.
 *
 * <p>Why: a real processing sometimes chains tools that do not live in the same image — client360
 * produces its dbt artifacts in its image, then has them ingested by the OpenMetadata ingestion image, then
 * publishes
 * in its own. Separate workflow steps share no file; these steps do: {@code /tmp}
 * and {@code /workspace} are the pod's volumes. They run in order, each to completion, and the first one
 * that exits with an error stops the run (Kubernetes does not start the next one, nor the main container).</p>
 *
 * <p>Same guarantees as the main container: image subject to both allowlists (platform, tenant) and
 * pulled with {@code <key>-pull} if needed, PSA restricted, resources of the instance type, job secrets
 * exposed as
 * environment variables before {@code command} (the same POSIX fragment). {@code command} is the user's
 * code, executed by {@code /bin/sh -c} in THEIR image, like {@code options.command}.</p>
 */
@Data
public class DockerInitStep {

    /** At most: a pod already carries one or two platform init containers. */
    public static final int MAX_STEPS = 5;

    /** Short DNS name: it becomes {@code step-<name>}, the name of the init container. */
    public static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9]{0,28}[a-z0-9])?");

    private String name;
    private String image;
    private String command;
    /**
     * User of the step, if the image requires it (2026-10-26): OpenMetadata's `ingestion-base` only runs `metadata`
     * under its uid 1000, and the pod of a docker job runs under 10001. Never 0 (PSA restricted: runAsNonRoot);
     * the group stays that of the pod, the shared volumes too.
     */
    @JsonProperty("run_as_user")
    private Long runAsUser;

    /** The images of the steps, in order; empty without steps. */
    public static List<String> images(List<DockerInitStep> steps) {
        return steps == null ? List.of() : steps.stream().filter(s -> s != null && s.getImage() != null)
                .map(DockerInitStep::getImage).toList();
    }
}
