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
 * L'identifiant de registre d'un run dont l'image n'est pas dans le projet public {@code graal-runtime}
 * (lot L1, ADR 0083 §1, 2026-10-21).
 *
 * <p>L'identifiant est un SECRET DU LOCATAIRE (scellé, ADR 0015), désigné par la métadonnée
 * {@value TenantImages#KEY_REGISTRY_SECRET} que seul l'administrateur de la plateforme écrit ; jamais un
 * identifiant porté par le job (règle 9 de {@code backend/CLAUDE.md}). Il n'est remis qu'à une image que
 * l'allowlist du locataire autorise, et seulement si le {@code server} du secret est le registre de
 * l'image : sinon 400 {@code REGISTRY_SECRET_INVALID}, nommé, jamais un échec de pull muet.</p>
 *
 * <p>Au lancement, graal-api crée {@code <clé>-pull} ({@code kubernetes.io/dockerconfigjson}) avec une
 * {@code ownerReference} vers le Job, comme {@code <clé>-run-credentials} : le ramasse-miettes le supprime
 * avec le run, et c'est le seul Secret que les gabarits citent en {@code imagePullSecrets}.</p>
 *
 * <p><b>Images de runtime privées de la PLATEFORME</b> (2026-10-24, SECURITY.md §7.5) : une image de la
 * table des runtimes publiée sous {@code graal.runtime.private-image.prefix} (par exemple le projet
 * Harbor privé {@code graal-runtime-gpu} : licence NVIDIA, aucune redistribution publique) se tire avec
 * l'identifiant de la PLATEFORME ({@code graal.runtime.private-image.username} / {@code .password}, un
 * robot en lecture seule sur ce seul projet), remis par run dans le même {@code <clé>-pull}. Jamais pour une
 * image nommée par le job ({@code docker_image}, {@code options.image}) : celle-là reste au locataire. Le
 * préfixe posé sans identifiant répond 501 {@code runtime-image/private-pull}.</p>
 */
@Slf4j
@Component
public class RegistryPullSecret {

    /** Le registre, son compte et son mot de passe, tels que le secret scellé les porte. */
    public record Auth(String server, String username, String password) {
        /** Never the password in a log line or an exception message (review of #466). */
        @Override
        public String toString() {
            return "Auth[server=" + server + ", username=" + username + ", password=" + (password == null || password.isEmpty() ? "<vide>" : "***") + "]";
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
     * L'identifiant de la plateforme pour une image de runtime résolue sous le préfixe privé, vide sinon.
     * {@code runtimeImage} n'est QUE l'image de la table des runtimes (l'appelant ne la passe pas pour un job
     * qui nomme son image) ; un préfixe sans identifiant : 501 {@value #PRIVATE_PULL_FEATURE}.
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

    /** {@link #resolve(Tenant, Job)}, plus l'image de runtime résolue ({@code null} si le job nomme la sienne). */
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
     * Vide si aucune image du run n'en a besoin. 400 {@code IMAGE_NOT_ALLOWED_FOR_TENANT} (allowlist du
     * locataire) ou {@code REGISTRY_SECRET_INVALID} sinon.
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
     * L'identifiant de POUSSÉE d'une construction d'image du locataire (ADR 0097) : le secret scellé désigné par
     * {@code runtime-build-secret-id}, même format que celui de pull, et dont le {@code server} doit être le
     * registre de l'image cible. 400 {@code REGISTRY_SECRET_INVALID} sinon ; jamais un identifiant du job.
     */
    public Mono<Auth> pushAuth(Tenant tenant, String secretId, String target) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                .map(secret -> authOf(secret, secretId, List.of(target)))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.REGISTRY_SECRET_INVALID.wrapAsException(
                        "The runtime build secret " + secretId + " of this tenant does not exist")));
    }

    /** Le secret décodé et rapproché des images ; 400 nommé s'il est mal formé ou d'un autre registre. */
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

    /** Le contenu {@code .dockerconfigjson} : une entrée par registre, jamais plus. */
    static String dockerConfigJson(Auth auth) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("username", auth.username());
        entry.put("password", auth.password());
        entry.put("auth", Base64.getEncoder().encodeToString((auth.username() + ":" + auth.password()).getBytes(StandardCharsets.UTF_8)));
        return JSON.writeValueAsString(Map.of("auths", Map.of(auth.server(), entry)));
    }

    /** Crée {@code <clé>-pull}, possédé par le Job (le ramasse-miettes l'emporte avec lui). {@code create} seul. */
    static void create(KubernetesClient client, Tenant tenant, Job job, String runId, String namespace, String key, HasMetadata owner, Auth auth) {
        if (owner == null || owner.getMetadata() == null || owner.getMetadata().getUid() == null) {
            log.warn("Run {} : pas de propriétaire pour le Secret {}, il n'est pas créé", key, name(key));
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
