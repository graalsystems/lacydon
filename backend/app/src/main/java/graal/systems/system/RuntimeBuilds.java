package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The build of a runtime image BY THE TENANT (ADR 0097, 2026-10-27; debt 53 reopened): what
 * the domain and the scheduler share, without Spring.
 *
 * <h2>The method</h2>
 * <p>No Dockerfile. A platform BASE image (a logical name from the runtimes table, e.g. {@code python}) plus
 * ONE dependency layer: a non-root init container, in the base image itself, installs the pip packages
 * declared by the version ({@code name==version}, wheels only) in the image's user site; the platform's
 * container turns it into a tar archive and appends it to the base with {@code crane append}
 * (go-containerregistry), with no daemon, no root, no privilege — PSA {@code restricted}. The image is
 * pushed to the tenant's repository ({@value #KEY_REPOSITORY}) and pinned by digest in the version.</p>
 *
 * <h2>What the tenant does not choose</h2>
 * <ul>
 *   <li>the base: a key of {@code graal.runtime.build.bases}, never an image reference;</li>
 *   <li>the destination repository and its credential: tenant metadata that only the platform
 *       administrator writes ({@value #KEY_REPOSITORY}, {@value #KEY_SECRET});</li>
 *   <li>the package index: the platform's ({@code graal.runtime.build.pip-index-url}, for example
 *       an Artifact Keeper cache);</li>
 *   <li>the command: no script, no {@code apt}, no build from source
 *       ({@code --only-binary=:all:}: no {@code setup.py} is executed).</li>
 * </ul>
 */
public final class RuntimeBuilds {

    /** The repository where the platform pushes the tenant's built images, e.g. {@code registry.example.com/graal-builds/acme}. */
    public static final String KEY_REPOSITORY = "runtime-build-repository";
    /** The id of the tenant secret (sealed, ADR 0015) that carries {@code {"server","username","password"}} of the push robot. */
    public static final String KEY_SECRET = "runtime-build-secret-id";

    /** The metadata of the build run: the specification computed by the domain, read by the scheduler. */
    public static final String RUN_METADATA = "runtime_build";
    /** The results published by the push container ({@code GRAAL_RUN_RESULTS} line). */
    public static final String RESULT_IMAGE = "image";
    public static final String RESULT_DIGEST = "digest";
    public static final String RESULT_BASE_DIGEST = "base_digest";

    /** The package manager of v1; conda and R: ADR 0097, "what remains". */
    public static final String MANAGER_PIP = "pip";

    public static final int MAX_DEPENDENCIES = 200;

    /** PEP 508 distribution name (with optional extras), with no operator, URL or option. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,98}[A-Za-z0-9])?(?:\\[[A-Za-z0-9._,-]{1,100}\\])?");
    /** EXACT PEP 440 version (allowed characters only): pinning is mandatory, no ranges. */
    private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.+!_-]{0,62}");
    /** Repository prefix: {@code host[:port]/path}, lowercase (grammar of OCI references). */
    private static final Pattern REPOSITORY = Pattern.compile("[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?(/[a-z0-9]+([._-][a-z0-9]+)*)+");

    private RuntimeBuilds() {
    }

    /**
     * Marks, in the Reactor context, a launch made BY {@code RuntimeManager}: only this path creates the
     * build job and launches its runs. A {@code POST /jobs} of type {@code runtime}, or a
     * {@code POST /jobs/{id}/runs} on the build job, does not have this marker (no HTTP client can
     * set it) and gets 400 {@code JOB_INVALID}.
     */
    public record InternalLaunch() {
    }

    public static final String NOT_A_PUBLIC_JOB = "a runtime build job is created by POST /runtimes and run by PATCH /runtimes/{runtime_id}/builds";

    /** The destination repository declared for this tenant, without trailing slash; empty if it has none. */
    public static Optional<String> repository(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_REPOSITORY);
        if (value == null || value.toString().isBlank()) {
            return Optional.empty();
        }
        String repository = value.toString().strip();
        while (repository.endsWith("/")) {
            repository = repository.substring(0, repository.length() - 1);
        }
        return Optional.of(repository);
    }

    /** The id of the tenant's push secret, empty if it has none. */
    public static Optional<String> secretId(Tenant tenant) {
        Object value = metadata(tenant).get(KEY_SECRET);
        return value == null || value.toString().isBlank() ? Optional.empty() : Optional.of(value.toString().strip());
    }

    private static Map<String, Object> metadata(Tenant tenant) {
        return tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
    }

    /** True if the repository is a well-formed OCI reference (prefix, with no tag or digest). */
    public static boolean isRepository(String repository) {
        return repository != null && repository.length() <= 200 && REPOSITORY.matcher(repository).matches();
    }

    /**
     * The dependencies of a version, validated: 1 to {@value #MAX_DEPENDENCIES} packages, PEP 508 names with no
     * operator, EXACT versions, no duplicates. Otherwise an explicit 400 {@code RUNTIME_BUILD_INVALID}.
     */
    public static List<Dependency> validate(List<Dependency> dependencies) {
        if (dependencies == null || dependencies.isEmpty()) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("a version declares at least one dependency (pip package name and exact version)");
        }
        if (dependencies.size() > MAX_DEPENDENCIES) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("a version declares at most " + MAX_DEPENDENCIES + " dependencies");
        }
        Set<String> seen = new java.util.HashSet<>();
        List<Dependency> valid = new ArrayList<>();
        for (Dependency dependency : dependencies) {
            String name = dependency == null || dependency.getReference() == null ? "" : dependency.getReference().strip();
            String version = dependency == null || dependency.getVersion() == null ? "" : dependency.getVersion().strip();
            if (!NAME.matcher(name).matches()) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency reference \"" + abbreviate(name)
                        + "\" is not a pip package name (letters, digits, . _ -, optional [extras]; no operator, URL or option)");
            }
            if (!VERSION.matcher(version).matches()) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency " + name + " needs an EXACT version (e.g. 2.2.3), not \""
                        + abbreviate(version) + "\"");
            }
            String key = name.replaceAll("\\[.*", "").toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
            if (!seen.add(key)) {
                throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("dependency " + name + " is declared twice");
            }
            Dependency clean = new Dependency();
            clean.setId(dependency.getId());
            clean.setReference(name);
            clean.setVersion(version);
            valid.add(clean);
        }
        return valid;
    }

    private static String abbreviate(String value) {
        return value.length() > 40 ? value.substring(0, 40) + "…" : value;
    }

    /** The lines of the requirements file: {@code name==version}, one per package, in the declared order. */
    public static List<String> requirements(List<Dependency> dependencies) {
        return validate(dependencies).stream().map(d -> d.getReference() + "==" + d.getVersion()).toList();
    }

    /**
     * {@code <tenant repository>/runtime-<runtime id>}: the name NEVER comes from the caller. The tag is the id
     * of the build run, set by the scheduler ({@link #tagged}).
     */
    public static String target(String repository, String runtimeId) {
        return repository + "/runtime-" + runtimeId.toLowerCase(Locale.ROOT);
    }

    /** {@code <target repository>:<run id>}. */
    public static String tagged(String targetRepository, String runId) {
        return targetRepository + ":" + runId;
    }

    public static final String SPEC_TARGET_REPOSITORY = "target_repository";
    public static final String SPEC_BASE_IMAGE = "base_image";
    public static final String SPEC_REQUIREMENTS = "requirements";

    /** The specification of a build, as the domain puts it in the run metadata. */
    public static Map<String, Object> spec(String runtimeId, String versionId, String base, String baseImage, String targetRepository, List<String> requirements) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("runtime_id", runtimeId);
        spec.put("version_id", versionId);
        spec.put("manager", MANAGER_PIP);
        spec.put("base", base);
        spec.put(SPEC_BASE_IMAGE, baseImage);
        spec.put(SPEC_TARGET_REPOSITORY, targetRepository);
        spec.put(SPEC_REQUIREMENTS, List.copyOf(requirements));
        return spec;
    }

    /** The specification of a build run, or empty if the run carries none. */
    @SuppressWarnings("unchecked")
    public static Optional<Map<String, Object>> specOf(JobRun run) {
        if (run == null || run.getMetadata() == null) {
            return Optional.empty();
        }
        Object spec = run.getMetadata().any().get(RUN_METADATA);
        return spec instanceof Map<?, ?> map ? Optional.of((Map<String, Object>) map) : Optional.empty();
    }

    /**
     * The image a build run published: the target repository of the specification, pinned by the
     * published sha256 digest. Empty if either is missing or if the digest is malformed (nothing inconsistent
     * is copied).
     */
    public static Optional<String> builtImage(Map<String, Object> spec, Map<String, Object> results) {
        if (spec == null || results == null) {
            return Optional.empty();
        }
        Object repository = spec.get(SPEC_TARGET_REPOSITORY);
        Object digest = results.get(RESULT_DIGEST);
        if (!(repository instanceof String r) || !isRepository(r) || !(digest instanceof String d) || !d.matches("sha256:[0-9a-f]{64}")) {
            return Optional.empty();
        }
        return Optional.of(r + "@" + d);
    }
}
