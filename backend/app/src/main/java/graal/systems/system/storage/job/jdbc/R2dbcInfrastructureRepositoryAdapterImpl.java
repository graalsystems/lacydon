package graal.systems.system.storage.job.jdbc;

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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcInfrastructureRepositoryAdapterImpl implements InfrastructureRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Infrastructure> infrastructureMapper = (row, meta) -> {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(row.get("id", String.class));
        infrastructure.setName(row.get("name", String.class));
        infrastructure.setDescription(row.get("description", String.class));
        infrastructure.setLatitude(row.get("latitude", BigDecimal.class));
        infrastructure.setLongitude(row.get("longitude", BigDecimal.class));
        infrastructure.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        infrastructure.setCountry(row.get("country", String.class));
        infrastructure.setLocation(row.get("location", String.class));
        infrastructure.setType(row.get("type", String.class));
        infrastructure.setTarget(JsonUtils.parseJson(getObjectMapper(), KubeconfigSealing.open(tenantSecretStore(), getObjectMapper(), row.get("tenant_id", String.class), "infrastructure", row.get("id", String.class), row.get("target", String.class)), new TypeReference<>() {
        }));
        infrastructure.setUpdated(row.get("updated", Instant.class));
        infrastructure.setCreated(row.get("created", Instant.class));
        infrastructure.setAllowedInstanceTypes(JsonUtils.parseJson(getObjectMapper(), row.get("allowed_instance_types", String.class), new TypeReference<>() {
        }));
        // 2026-10-30 : les clés nommées comme un secret sont scellées en base, ouvertes ici (InfrastructureMetadataSecrets).
        infrastructure.setMetadata(InfrastructureMetadataSecrets.open(tenantSecretStore(), row.get("tenant_id", String.class), row.get("id", String.class),
                JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
                })));
        infrastructure.setLocked(row.get("locked", Boolean.class));
        // 2026-10-24 : une colonne absente (lecture d'avant la migration) vaut « de confiance », comme son défaut.
        Boolean trusted = meta.contains("trusted") ? row.get("trusted", Boolean.class) : null;
        infrastructure.setTrusted(trusted == null || trusted);
        if (infrastructure.getTarget() instanceof graal.systems.core.KubernetesTarget kubernetes) {
            // Le client d'une cible non fiable rejoue la politique d'adresse et épingle l'IP (DefaultKubernetesClientFactory).
            kubernetes.setUntrusted(!infrastructure.isTrusted());
        }
        return infrastructure;
    };

    private final DatabaseClient databaseClient;
    /** Le coffre des locataires : scelle le kubeconfig de {@code target} (dette 39). Absent si son module est coupé. */
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.core.adapter.TenantSecretStore> tenantSecretStoreProvider;

    private graal.systems.core.adapter.TenantSecretStore tenantSecretStore() {
        return this.tenantSecretStoreProvider.getIfAvailable();
    }

    /** Les métadonnées telles qu'elles partent en base : clés secrètes scellées (création et PATCH, 2026-10-30). */
    private graal.systems.core.Metadata metadataForStorage(Tenant tenant, Infrastructure infrastructure) {
        return InfrastructureMetadataSecrets.forStorage(tenantSecretStore(), tenant != null ? tenant.getId() : null,
                infrastructure.getId(), infrastructure.getMetadata());
    }
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    /**
     * ⚠️ CETTE MISE A JOUR N'ECRIVAIT QUE 8 DES 16 COLONNES QUE LA CREATION POSE.
     *
     * <p>Manquaient {@code location}, {@code country}, {@code labels} et — le plus couteux —
     * {@code target}, c'est-a-dire le mode de connexion et le kubeconfig. Or le {@code then()}
     * suivi de {@code thenReturn(infrastructure)} rendait l'objet <strong>en memoire</strong> :
     * l'appelant recevait donc <strong>200 avec la valeur qu'il venait de demander</strong>, et la
     * base gardait l'ancienne. Mesure du 2026-09-27, sur la meme ressource :</p>
     *
     * <pre>
     * PATCH /infrastructures/{id}  replace /description  -> 200 "SONDE"  puis GET -> "SONDE"   ✔
     * PATCH /infrastructures/{id}  replace /location     -> 200 "SONDE"  puis GET -> l'ancienne ✘
     * PATCH /infrastructures/{id}  replace /target/…     -> 200 patchee  puis GET -> l'ancienne ✘
     * </pre>
     *
     * <p>C'est le membre le plus trompeur de la famille de la dette 29 de {@code backend/CLAUDE.md}
     * (un code de succes pour une operation qui n'a pas eu lieu), parce que la reponse
     * <strong>affiche</strong> la valeur qu'on croit avoir ecrite. Et ce n'est pas generique : la
     * meme sonde sur {@code PATCH /projects/{id}} persiste correctement — c'etait bien cette
     * requete-la, pas l'infrastructure JSON-Patch en general.</p>
     *
     * <p>Conséquence vécue : {@code dev/k3d/platform/up.sh} conseille de « recreer l'infrastructure »
     * du seed quand le ServiceAccount change, et la seule voie qui marche est {@code DELETE} puis
     * {@code POST} — un PATCH du kubeconfig n'ecrivait rien tout en disant l'avoir fait.</p>
     *
     * <p>{@code id}, {@code tenant_id}, {@code type} et {@code created} restent hors de la mise a
     * jour, et c'est voulu : ce sont l'identite et le perimetre de propriete de la ligne.</p>
     */
    public Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        String sql = """
                update s_system.infrastructure set 
                name = :name,
                description = :description, 
                latitude = :latitude, 
                longitude = :longitude, 
                location = :location,
                country = :country,
                labels = :labels,
                target = :target,
                metadata = :metadata,
                updated = :updated,
                allowed_instance_types = :allowed_instance_types,
                locked = :locked,
                trusted = :trusted,
                cluster_fingerprint = :cluster_fingerprint
                where\s""" + writeScope(tenant) + """
                 and id = :id
                """;
        org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("name", fromOrEmpty(infrastructure.getName(), String.class))
                .bind("description", fromOrEmpty(infrastructure.getDescription(), String.class))
                .bind("latitude", fromOrEmpty(infrastructure.getLatitude(), BigDecimal.class))
                .bind("longitude", fromOrEmpty(infrastructure.getLongitude(), BigDecimal.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, metadataForStorage(tenant, infrastructure), new TypeReference<>() {
                }), String.class))
                .bind("updated", infrastructure.getUpdated())
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .bind("locked", infrastructure.isLocked())
                .bind("trusted", infrastructure.isTrusted())
                // Revue sécurité de #954, mineur 2 : l'empreinte du cluster, recalculée à CHAQUE écriture (cible en clair ici).
                .bind("cluster_fingerprint", fromOrEmpty(graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget()), String.class))
                .bind("location", fromOrEmpty(infrastructure.getLocation(), String.class))
                .bind("country", fromOrEmpty(infrastructure.getCountry(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "infrastructure", infrastructure.getId(), JsonUtils.toJson(this.objectMapper, infrastructure.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("id", infrastructure.getId());
        if (tenant != null) {
            spec = spec.bind("tenant_id", tenant.getId());
        }
        return spec
                // ⚠️ ON COMPTE LES LIGNES. Le `then().thenReturn(infrastructure)` d'avant rendait
                // l'objet meme quand le `where` ne trouvait rien — donc 200 sur l'infrastructure
                // d'un autre locataire, avec le corps qu'on avait envoye. Un Mono vide ici donne un
                // 404 INFRASTRUCTURE_NOT_FOUND propre : le `switchIfEmpty` existe deja dans
                // `InfrastructureHandler.updateInfrastructure`.
                .fetch()
                .rowsUpdated()
                .flatMap(lignes -> lignes > 0 ? Mono.just(infrastructure) : Mono.empty())
                ;
    }

    @Override
    public Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return this.databaseClient
                .sql("""
                        insert into s_system.infrastructure (
                            id,
                            tenant_id,
                            type,
                            name,
                            description,
                            latitude, 
                            longitude, 
                            location,
                            country,
                            labels,
                            target,
                            created, 
                            updated,
                            metadata,
                            allowed_instance_types,
                            locked,
                            trusted,
                            cluster_fingerprint
                        ) values (
                            :id,
                            :tenant_id,
                            :type,
                            :name, 
                            :description,
                            :latitude, 
                            :longitude, 
                            :location,
                            :country,
                            :labels,
                            :target,
                            :created, 
                            :updated,
                            :metadata,
                            :allowed_instance_types,
                            :locked,
                            :trusted,
                            :cluster_fingerprint
                        )
                        """)
                .bind("id", infrastructure.getId())
                .bind("tenant_id", fromOrEmpty(tenant != null ? tenant.getId(): null, String.class))
                .bind("type", fromOrEmpty(infrastructure.getType(), String.class))
                .bind("name", fromOrEmpty(infrastructure.getName(), String.class))
                .bind("description", fromOrEmpty(infrastructure.getDescription(), String.class))
                .bind("latitude", fromOrEmpty(infrastructure.getLatitude(), BigDecimal.class))
                .bind("longitude", fromOrEmpty(infrastructure.getLongitude(), BigDecimal.class))
                // CINQUIEME occurrence de la meme faute dans ce depot (apres tenant.sku,
                // tenant.type, job.identity_id et jobrun.name) : `bind(nom, null)` n'est PAS une
                // liaison a NULL, le pilote R2DBC leve
                //   IllegalArgumentException: Value for parameter country must not be null.
                // Mesure du 2026-09-26 : POST /api/v1/infrastructures sans `country` -> 500
                // anonyme, alors que le contrat ne rend ce champ obligatoire nulle part.
                // Un champ facultatif s'ecrit NULL ; il ne fait pas tomber la requete.
                .bind("country", fromOrEmpty(infrastructure.getCountry(), String.class))
                .bind("location", fromOrEmpty(infrastructure.getLocation(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "infrastructure", infrastructure.getId(), JsonUtils.toJson(this.objectMapper, infrastructure.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("created", infrastructure.getCreated())
                .bind("updated", infrastructure.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, metadataForStorage(tenant, infrastructure), new TypeReference<>() {
                }), String.class))
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, infrastructure.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .bind("locked", infrastructure.isLocked())
                .bind("trusted", infrastructure.isTrusted())
                .bind("cluster_fingerprint", fromOrEmpty(graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget()), String.class))
                .then()
                .thenReturn(infrastructure);
    }

    /**
     * La suppression porte sur le périmètre d'écriture ({@link #writeScope}), et dit si une ligne est
     * partie : {@code false} devient un 404 propre plutôt qu'un 202 muet.
     *
     * <p>Historique : le 2026-09-26, {@code DELETE} d'une infrastructure globale rendait 202 sans rien
     * supprimer (lecture plus large que l'écriture). Le correctif d'alors avait élargi la suppression
     * aux globales — pour un locataire aussi, donc un Tenant Administrator supprimait l'infrastructure
     * de la plateforme. Le 2026-10-03, l'écriture d'une globale est réservée à l'administrateur de la
     * plateforme ({@code InfrastructureManager}), et un locataire qui la vise reçoit 404.</p>
     */
    @Override
    public Mono<Boolean> deleteInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("delete from s_system.infrastructure where " + writeScope(tenant) + " and id = :id")
                .bind("id", infrastructure.getId());
        if (tenant != null) {
            spec = spec.bind("tenant_id", tenant.getId());
        }
        return spec.fetch().rowsUpdated().map(rows -> rows > 0);
    }

    /**
     * Le périmètre d'ÉCRITURE (2026-10-03, balayage des écritures muettes). La lecture voit les
     * infrastructures du locataire ET les globales (un locataire lance ses jobs sur une infrastructure
     * de la plateforme) ; l'écriture, non. Avant, update et delete acceptaient aussi les globales pour
     * un locataire : un Tenant Administrator modifiait ou supprimait l'infrastructure de la PLATEFORME
     * (mesuré par WritesAreRealTest : 200 et 202, écrits). Avec un locataire : ses lignes privées
     * seulement ; sans locataire (administrateur de la plateforme) : les globales seulement.
     */
    static String writeScope(Tenant tenant) {
        return tenant != null
                ? "(tenant_id = :tenant_id and type = 'private')"
                : "coalesce(trim(tenant_id), '') = ''";
    }

    /** Le propriétaire : {@code tenant_id} de la ligne, chaîne vide pour une globale, vide si absente. */
    @Override
    public Mono<String> findOwnerTenantId(String id) {
        return this.databaseClient
                .sql("select coalesce(trim(tenant_id), '') as owner from s_system.infrastructure where id = :id")
                .bind("id", id)
                .map((row, metadata) -> row.get("owner", String.class))
                .one();
    }

    @Override
    public Mono<Long> countWorkloads(String id) {
        return this.databaseClient
                .sql("""
                        select (select count(*) from s_system.workspace where infrastructure_id = :id)
                             + (select count(*) from s_system.endpoint where infrastructure_id = :id)
                             + (select count(*) from s_system.stream where infrastructure_id = :id)
                             + (select count(*) from s_system.datawarehouse where infrastructure_id = :id) as n
                        """)
                .bind("id", id)
                .map((row, metadata) -> row.get("n", Long.class))
                .one();
    }

    /** Une ligne lue pour {@link #namespaceSharing} : jamais le kubeconfig, seulement le namespace en clair et l'empreinte. */
    private record NamespaceRow(String id, String owner, String namespace, String fingerprint) {
    }

    @Override
    public Mono<graal.systems.system.KerberosClusterSecrets.NamespaceSharing> namespaceSharing(Infrastructure infrastructure, String namespace) {
        // Lu en Java, pas par `cast(target as jsonb)` : une ligne au `target` illisible ferait échouer toute la requête. Seul
        // le champ `namespace`, en clair, est lu ; le kubeconfig (scellé) n'est jamais ouvert ici. Revue sécurité de #954,
        // mineur 2 : le couple (cluster, namespace), cluster comparé par `cluster_fingerprint` (posée à chaque écriture ;
        // absente d'une ligne jamais réécrite depuis la colonne = même cluster, par prudence).
        String computed = graal.systems.system.KerberosClusterSecrets.clusterFingerprint(infrastructure.getTarget());
        return this.databaseClient
                .sql("select id, coalesce(trim(tenant_id), '') as owner, target, cluster_fingerprint from s_system.infrastructure where target is not null")
                .map((row, metadata) -> new NamespaceRow(row.get("id", String.class), row.get("owner", String.class),
                        namespaceOf(String.valueOf(row.get("target", String.class))), row.get("cluster_fingerprint", String.class)))
                .all()
                .collectList()
                .map(rows -> {
                    NamespaceRow self = rows.stream().filter(r -> infrastructure.getId().equals(r.id())).findFirst().orElse(null);
                    String own = computed != null ? computed : self == null ? null : self.fingerprint();
                    String owner = self == null ? "" : self.owner();
                    long same = 0;
                    long others = 0;
                    for (NamespaceRow r : rows) {
                        if (r.id().equals(infrastructure.getId()) || !namespace.equals(r.namespace())
                                || !graal.systems.system.KerberosClusterSecrets.sameCluster(own, r.fingerprint())) {
                            continue;
                        }
                        if (!owner.isEmpty() && owner.equals(r.owner())) {
                            same++;
                        } else {
                            others++;
                        }
                    }
                    return new graal.systems.system.KerberosClusterSecrets.NamespaceSharing(same, others);
                });
    }

    /** Le {@code namespace} en clair d'un {@code target} JSON, ou {@code null} (vide, illisible). */
    String namespaceOf(String target) {
        try {
            tools.jackson.databind.JsonNode node = this.objectMapper.readTree(target);
            tools.jackson.databind.JsonNode ns = node == null ? null : node.get("namespace");
            String value = ns == null || !ns.isString() ? null : ns.asString().trim();
            return value == null || value.isEmpty() ? null : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public Flux<Infrastructure> findInfrastructures(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure where (tenant_id = :tenant_id and type = 'private') or coalesce(trim(tenant_id), '') = ''")
                .bind("tenant_id", tenant.getId())
                .map(this.infrastructureMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure where ((tenant_id = :tenant_id and type = 'private') or coalesce(trim(tenant_id), '') = '') and id = :id")
                .bind("tenant_id", fromOrEmpty(tenant != null ? tenant.getId(): null, String.class))
                .bind("id", id)
                .map(this.infrastructureMapper)
                .one();
    }
}
