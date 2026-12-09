package graal.systems.common.config;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.collect.Lists;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@ConfigurationProperties(prefix = "platform.default")
@Data
public class PlatformDefaultConfig {

    /**
     * Metadonnees posees par defaut sur CHAQUE locataire lu ({@code R2dbcTenantRegistryAdapterImpl},
     * les trois {@code *TenantPlatformAdapter}).
     *
     * <p>S3 — <strong>initialisee, et ce n'est pas un detail</strong>. La valeur venait de
     * {@code platform-tenant.yml}, un fichier que le monolithe ne charge plus : la carte etait donc
     * {@code null}, et le premier {@code getMetadatas().get(key)} levait un
     * {@code NullPointerException}. Mesure sur l'image, contre une vraie base :
     * {@code GET /api/v1/tenants/graal-admin?attribute=realm} → <strong>500</strong>,
     * « Cannot invoke "java.util.Map.get(Object)" because the return value of
     * PlatformDefaultConfig.getMetadatas() is null ». Aucun locataire ne pouvait etre lu, ni par la
     * page de login, ni par le resolveur d'emetteur — donc aucun appel authentifie non plus.</p>
     *
     * <p>Une carte vide veut dire « aucun defaut de plateforme » : chaque locataire garde ses
     * propres metadonnees. Pour en poser, {@code platform.default.metadatas.<cle>}.</p>
     */
    private Map<String, String> metadatas = new HashMap<>();

    public static final List<String> METADATA_KEYS = Lists.newArrayList(
            // Le lac (`datalake-blob-storage-*`) n'est PAS posé à la lecture (2026-10-30) : un `type=s3` sur un
            // locataire sans bucket enverrait DataManager et les gabarits hadoop sur un bucket absent. Ses réglages
            // (`platform.default.metadatas.datalake-*`) sont écrits sur le locataire par l'adaptateur de stockage
            // qui crée `<id>-datalake` (TenantBuckets) : le type présent dit que le lac existe.
            "vault-endpoint",
            "vault-token",
            "libraries-blob-storage-type",
            "libraries-blob-storage-access-id",
            "libraries-blob-storage-access-secret",
            "libraries-blob-storage-region",
            "libraries-blob-storage-path-style-access",
            "libraries-blob-storage-ssl",
            "libraries-blob-storage-endpoint-internal",
            "libraries-blob-storage-endpoint",
            "projects-blob-storage-type",
            "projects-blob-storage-access-id",
            "projects-blob-storage-access-secret",
            "projects-blob-storage-region",
            "projects-blob-storage-path-style-access",
            "projects-blob-storage-ssl",
            "projects-blob-storage-endpoint-internal",
            "projects-blob-storage-endpoint",
            "api-endpoint",
            "api-endpoint-internal",
            "metastore-endpoint",
            "streaming-endpoint",
            "logging-type",
            "logging-endpoint",
            "logging-username",
            "logging-password",
            "metric-storage-type",
            "metric-storage-query-endpoint-internal",
            "metric-storage-write-endpoint",
            "metric-storage-username",
            "metric-storage-password",
//            "registry-type",
//            "registry-endpoint",
//            "registry-endpoint-internal",
//            "registry-endpoint-options",
//            "registry-username", "registry-password",
            "notification-mail-from",
            "notification-mail-username",
            "notification-mail-password",
            "notification-mail-host",
            "notification-mail-port"
    );
}
