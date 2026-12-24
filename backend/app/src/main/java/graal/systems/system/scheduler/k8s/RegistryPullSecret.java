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
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.system.Job;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.TenantImages;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The registry credential of a run whose image is not in the public {@code graal-runtime} project
 * (lot L1, ADR 0083 §1, 2026-10-21).
 *
 * <p>The credential is a TENANT SECRET (sealed, ADR 0015), designated by the metadata entry
 * {@value TenantImages#KEY_REGISTRY_SECRET} that only the platform administrator writes; never a
 * credential carried by the job (rule 9 of {@code backend/CLAUDE.md}). It is handed only to an image that
 * the tenant's allowlist permits, and only if the secret's {@code server} is the image's
 * registry: otherwise 400 {@code REGISTRY_SECRET_INVALID}, explicit, never a silent pull failure.</p>
 *
 * <p>At launch, graal-api creates {@code <key>-pull} ({@code kubernetes.io/dockerconfigjson}) with an
 * {@code ownerReference} to the Job, like {@code <key>-run-credentials}: the garbage collector deletes it
 * with the run, and it is the only Secret that the templates cite in {@code imagePullSecrets}.</p>
 *
 * <p><b>PLATFORM private runtime images</b> (2026-10-24, SECURITY.md §7.5): an image from the
 * runtime table published under {@code graal.runtime.private-image.prefix} (for example the private Harbor
 * project {@code graal-runtime-gpu}: NVIDIA license, no public redistribution) is pulled with
 * the PLATFORM's credential ({@code graal.runtime.private-image.username} / {@code .password}, a
 * read-only robot on that project only), handed over per run in the same {@code <key>-pull}. Never for an
 * image named by the job ({@code docker_image}, {@code options.image}): that one remains the tenant's business.
 * The
 * prefix set without a credential answers 501 {@code runtime-image/private-pull}.</p>
 */
@Slf4j
@Component
public class RegistryPullSecret {

    /** The registry, its account and its password, as the sealed secret carries them. */
    public record Auth(String server, String username, String password) {
        /** Never the password in a log line or an exception message (review of #466). */
        @Override
        public String toString() {
            return "Auth[server=" + server + ", username=" + username + ", password=" + (password == null || password.isEmpty() ? "<empty>" : "***") + "]";
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SecretManagerInputPort secretManagerInputPort;
    private final String issuers;
    private final String publicPrefix;
    private final String privatePrefix;
    private final String privateUsername;
    private final String privatePassword;

    public static final String PRIVATE_PULL_FEATURE = "runtime-image/private-pull";

    public RegistryPullSecret(SecretManagerInputPort secretManagerInputPort,
                              @Value("${keycloak.issuers:}") String issuers,
                              @Value("${" + TenantImages.PUBLIC_PROPERTY + ":" + TenantImages.PUBLIC_DEFAULT + "}") String publicPrefix,
                              @Value("${graal.runtime.private-image.prefix:}") String privatePrefix,
                              @Value("${graal.runtime.private-image.username:}") String privateUsername,
                              @Value("${graal.runtime.private-image.password:}") String privatePassword) {
        this.secretManagerInputPort = secretManagerInputPort;
        this.issuers = issuers;
        this.publicPrefix = publicPrefix;
        this.privatePrefix = privatePrefix == null ? "" : privatePrefix.strip();
        this.privateUsername = privateUsername == null ? "" : privateUsername.strip();
        this.privatePassword = privatePassword == null ? "" : privatePassword.strip();
    }

    /**
     * The platform credential for a runtime image resolved under the private prefix, empty otherwise.
     * {@code runtimeImage} is ONLY the image from the runtime table (the caller does not pass it for a job
     * that names its own image); a prefix without a credential: 501 {@value #PRIVATE_PULL_FEATURE}.
     */
    Optional<Auth> platformAuth(String runtimeImage) {
        if (this.privatePrefix.isEmpty() || runtimeImage == null
                || !runtimeImage.startsWith(this.privatePrefix.endsWith("/") ? this.privatePrefix : this.privatePrefix + "/")) {
            return Optional.empty();
        }
        if (this.privateUsername.isEmpty() || this.privatePassword.isEmpty()) {
            throw new FeatureDisabledException(PRIVATE_PULL_FEATURE);
        }
        return Optional.of(new Auth(TenantImages.registryOf(runtimeImage), this.privateUsername, this.privatePassword));
    }

    /** {@link #resolve(Tenant, Job)}, plus the resolved runtime image ({@code null} if the job names its own). */
    public Mono<Optional<Auth>> resolve(Tenant tenant, Job job, String runtimeImage) {
        Optional<Auth> platform;
        try {
            TenantImages.check(job, tenant, this.publicPrefix);
            platform = platformAuth(runtimeImage);
        } catch (RuntimeException refused) {
            return Mono.error(refused);
        }
        return platform.isPresent() ? Mono.just(platform) : resolve(tenant, job);
    }

    public String publicPrefix() {
        return this.publicPrefix;
    }

    /**
     * Empty if no image of the run needs one. Otherwise 400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT} (tenant
     * allowlist) or {@code REGISTRY_SECRET_INVALID}.
     */
    public Mono<Optional<Auth>> resolve(Tenant tenant, Job job) {
        try {
            TenantImages.check(job, tenant, this.publicPrefix);
        } catch (RuntimeException refused) {
            return Mono.error(refused);
        }
        List<String> needing = TenantImages.needingCredentials(job, null, tenant, this.publicPrefix);
        if (needing.isEmpty()) {
            return Mono.just(Optional.empty());
        }
        String id = TenantImages.registrySecretId(tenant);
        if (id == null) {
            return Mono.error(() -> StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException(
                    "Image " + needing.get(0) + " needs a registry credential, but the tenant declares no " + TenantImages.KEY_REGISTRY_SECRET));
        }
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, id), tenant.getId(), this.issuers)
                .map(secret -> authOf(secret, id, needing))
                .map(Optional::of)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException(
                        "The registry secret " + id + " of this tenant does not exist")));
    }

    /**
     * The PUSH credential of a tenant's image build (ADR 0097): the sealed secret designated by
     * {@code runtime-build-secret-id}, same format as the pull one, and whose {@code server} must be the
     * registry of the target image. Otherwise 400 {@code REGISTRY_SECRET_INVALID}; never a credential from the job.
     */
    public Mono<Auth> pushAuth(Tenant tenant, String secretId, String target) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                .map(secret -> authOf(secret, secretId, List.of(target)))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException(
                        "The runtime build secret " + secretId + " of this tenant does not exist")));
    }

    /** The secret decoded and reconciled with the images; explicit 400 if it is malformed or from another registry. */
    static Auth authOf(Secret secret, String id, List<String> images) {
        Auth auth;
        try {
            JsonNode node = JSON.readTree(new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8));
            auth = new Auth(text(node, "server"), text(node, "username"), text(node, "password"));
        } catch (RuntimeException e) {
            throw StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException("The registry secret " + id + " must hold the JSON {\"server\",\"username\",\"password\"}");
        }
        if (auth.server().isBlank() || auth.username().isBlank() || auth.password().isBlank()) {
            throw StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException("The registry secret " + id + " must hold the JSON {\"server\",\"username\",\"password\"}");
        }
        for (String image : images) {
            if (!auth.server().equalsIgnoreCase(TenantImages.registryOf(image))) {
                throw StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException(
                        "The registry secret " + id + " is for " + auth.server() + ", not for the registry of image " + image);
            }
        }
        return auth;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isString() ? "" : value.asString().strip();
    }

    static String name(String key) {
        return key + "-pull";
    }

    /** The {@code .dockerconfigjson} content: one entry per registry, never more. */
    static String dockerConfigJson(Auth auth) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("username", auth.username());
        entry.put("password", auth.password());
        entry.put("auth", Base64.getEncoder().encodeToString((auth.username() + ":" + auth.password()).getBytes(StandardCharsets.UTF_8)));
        return JSON.writeValueAsString(Map.of("auths", Map.of(auth.server(), entry)));
    }

    /** Creates {@code <key>-pull}, owned by the Job (garbage collected along with it). {@code create} only. */
    static void create(KubernetesClient client, Tenant tenant, Job job, String runId, String namespace, String key, HasMetadata owner, Auth auth) {
        if (owner == null || owner.getMetadata() == null || owner.getMetadata().getUid() == null) {
            log.warn("Run {}: no owner for Secret {}, it is not created", key, name(key));
            return;
        }
        io.fabric8.kubernetes.api.model.Secret secret = new SecretBuilder()
                .withNewMetadata()
                .withNamespace(namespace)
                .withName(name(key))
                .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                .addToLabels(KubernetesUtils.PROJECT_ID, job.getProjectId())
                .addToLabels(KubernetesUtils.JOB_ID, job.getId())
                .addToLabels(KubernetesUtils.RUN_ID, runId)
                .addNewOwnerReference()
                .withApiVersion(owner.getApiVersion())
                .withKind(owner.getKind())
                .withName(owner.getMetadata().getName())
                .withUid(owner.getMetadata().getUid())
                .endOwnerReference()
                .endMetadata()
                .withType("kubernetes.io/dockerconfigjson")
                .withStringData(Map.of(".dockerconfigjson", dockerConfigJson(auth)))
                .build();
        client.secrets().inNamespace(namespace).resource(secret).create();
    }
}
