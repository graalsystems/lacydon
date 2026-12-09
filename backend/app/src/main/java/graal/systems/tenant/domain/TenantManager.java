package graal.systems.tenant.domain;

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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import graal.systems.tenant.adapter.TenantDataPurgeAdapter;
import graal.systems.tenant.adapter.TenantRegistryAdapter;
import graal.systems.tenant.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.cache.CacheMono;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantManager implements TenantManagerInputPort {

    /** Seule valeur que le legacy ait jamais posee sur un locataire cree (l'autre, `admin`, est celle du locataire plateforme). */
    static final String DEFAULT_TENANT_TYPE = "internal";

    /** Palier par defaut. Seul `sku` present dans le seed du contexte `graal` (s_system.quota). */
    static final String DEFAULT_TENANT_SKU = "basic";

    /**
     * Forme d'un identifiant de locataire fourni par l'appelant : un slug, parce qu'il devient un
     * en-tete {@code X-Tenant}, un segment d'URL ({@code /tenants/{id}}, garde par la chaine de
     * securite sur {@code [\\d|\\w|-]+}) et le prefixe de deux buckets S3 (minuscules, 3 a 63
     * caracteres, {@code <id>-libraries}). 2 a 50 caracteres pour laisser la place au suffixe.
     */
    static final Pattern TENANT_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,49}$");

    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final TenantIdentityAdapter tenantIdentityAdapter;
    private final List<TenantPlatformAdapter> tenantPlatformAdapters;
    /**
     * Facultatif (`ObjectProvider`) : sans implementation, la suppression se comporte comme avant.
     * Voir {@link graal.systems.tenant.adapter.TenantDataPurgeAdapter} — un locataire supprime
     * laissait ses utilisateurs derriere lui, et un locataire recree sous le MEME identifiant en
     * heritait : des comptes dont le realm n'existe plus, et une connexion qui echoue sans raison
     * visible.
     */
    private final ObjectProvider<TenantDataPurgeAdapter> tenantDataPurge;
    private final InstantFactory instantFactory;

    /**
     * Cache de resolution des locataires. Il est sur le chemin de CHAQUE requete authentifiee : la
     * chaine de securite resout le locataire pour savoir quel realm valide le jeton.
     *
     * <p><strong>Local au processus</strong> — mais plus son invalidation (audit R3.6). Avant, une
     * mise a jour ou une suppression n'invalidait que la replique qui l'executait, et
     * {@code expireAfterAccess(60 min)} sur un cache lu a CHAQUE requete ne faisait jamais expirer
     * un locataire actif : sur une autre replique, un locataire supprime restait resolu
     * indefiniment. Desormais :</p>
     * <ul>
     *   <li>l'invalidation est DIFFUSEE a toutes les repliques ({@link #CACHE_CHANNEL},
     *       {@link ReplicaBus}) ; a la reprise d'une ecoute interrompue ({@link ReplicaBus#RESYNC}),
     *       la replique vide tout son cache ;</li>
     *   <li>filet si un message se perd malgre tout : {@code expireAfterWrite(5 min)}, borne dure
     *       de la duree pendant laquelle une replique peut servir un locataire perime.</li>
     * </ul>
     */
    private Cache<String, Tenant> cache = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    /** Le canal d'invalidation du cache des locataires : charge utile = l'identifiant du locataire. */
    public static final String CACHE_CHANNEL = "graal_tenant_cache";

    private ReplicaBus replicaBus;

    /**
     * Facultatif pour les tests unitaires ; toujours present dans l'application
     * ({@code ReplicaClusterConfiguration}). On s'abonne ici : c'est le seul point ou le bus arrive.
     */
    @Autowired(required = false)
    void setReplicaBus(ReplicaBus replicaBus) {
        this.replicaBus = replicaBus;
        replicaBus.listen(CACHE_CHANNEL)
                .retryWhen(reactor.util.retry.Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(id -> {
                    if (ReplicaBus.RESYNC.equals(id)) {
                        this.cache.invalidateAll();
                    } else {
                        this.cache.invalidate(id);
                    }
                });
    }

    /** Invalide le locataire ici, puis sur toutes les repliques. */
    private Mono<Void> invalidate(String tenantId) {
        this.cache.invalidate(tenantId);
        if (this.replicaBus == null) {
            return Mono.empty();
        }
        return this.replicaBus.publish(CACHE_CHANNEL, tenantId)
                .onErrorResume(e -> {
                    log.warn("Invalidation du locataire {} non diffusee aux autres repliques ({}) : perime 5 min au plus",
                            tenantId, e.getMessage());
                    return Mono.empty();
                });
    }

    @Value("${s3.admin.type}")
    private String s3AdminType;

    @Override
    public Flux<Tenant> findTenants() {
        return this.tenantRegistryAdapter.findTenants();
    }

    @Override
    public Mono<Tenant> findTenantByTenantId(String id) {
        return CacheMono
                .lookup(key -> Mono.justOrEmpty(this.cache.getIfPresent(id))
                        .map(Signal::next), id)
                .onCacheMissResume(this.tenantRegistryAdapter.findTenantById(id))
                .andWriteWith((key, signal) -> Mono.fromRunnable(() ->
                        Optional.ofNullable(signal.get())
                                .ifPresent(value -> this.cache.put(id, value))));
    }

    private TenantPlatformAdapter getAdapter(String type) {
        TenantPlatformAdapter tenantPlatformAdapter = this.tenantPlatformAdapters.stream()
                .filter(e -> e.isSupported(type))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException());
        return tenantPlatformAdapter;
    }

    /**
     * First create the tenant on remote IDP then in registry
     *
     * @param tenant
     * @return
     */
    @Override
    public Mono<Tenant> createTenant(Tenant tenant) {
        // Les trois étapes des anciens `TODO 0/ 1/ 4/` sont faites, dans cet ordre, par provision() : le realm
        // (idp), puis la ligne (registre), puis les ressources de stockage — chacune défaite si une suivante
        // échoue. Ordre gardé par TenantManagerTest#provisionGoesIdpThenRegistryThenResources (2026-10-06).
        // ┌─ LES DEUX COLONNES NOT NULL QUE PERSONNE NE PEUT INVENTER ─────────────────────────┐
        // │ s_tenant.tenant a SEPT colonnes NOT NULL : id, type, name, sku, email, created,    │
        // │ updated. `type` et `sku` ont recu un defaut au S3 (J2 §4bis n°4) ; `created` et    │
        // │ `updated` viennent de l'horloge. Restent `name` et `email`, que seul l'appelant    │
        // │ connait — et que le contrat REST ne declare pas obligatoires.                      │
        // │                                                                                    │
        // │ Mesure du 2026-09-25, POST /tenants sans `email` :                                 │
        // │   [23502] null value in column "email" of relation "tenant" violates not-null …    │
        // │   -> 500, APRES la creation du realm Keycloak. La compensation le supprimait bien  │
        // │   (verifie : 0 realm orphelin), mais l'appelant recevait « 500 Server Error » pour │
        // │   un champ manquant. On refuse a l'entree, en NOMMANT le champ (ADR 0014 :         │
        // │   MISSING_PARAMETER remplit `errors[].field`), avant de toucher a Keycloak.        │
        // └────────────────────────────────────────────────────────────────────────────────────┘
        if (StringUtils.isBlank(tenant.getName())) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (StringUtils.isBlank(tenant.getEmail())) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("email"));
        }
        Instant now = this.instantFactory.now();
        tenant.setUpdated(now);
        tenant.setCreated(now);
        tenant.setRealm(RealmUtils.generateRealmName(tenant) + "-" + UUID.randomUUID());
        if (tenant.getMetadata() == null) {
            tenant.setMetadata(new Metadata());
        }
        // `type` est NOT NULL en base (changelog init-tenant-1-table) et le contrat REST ne
        // l'exige pas : un appelant qui l'omet faisait echouer l'insert APRES la creation du
        // realm Keycloak. Mesure du 2026-09-25 :
        //   ERROR: null value in column "type" of relation "tenant" violates not-null constraint
        // Le legacy n'a jamais utilise que deux valeurs (releve dans ses CSV de seed) : `admin`
        // pour le locataire plateforme, `internal` pour tous les autres. Aucun code ne lit ce
        // champ ; on reprend donc `internal` par defaut plutot que d'inventer un vocabulaire.
        if (StringUtils.isBlank(tenant.getType())) {
            tenant.setType(DEFAULT_TENANT_TYPE);
        }
        // Meme cause, meme colonne NOT NULL. `sku`, lui, EST lu : les quotas se selectionnent par
        // `scope = 'default' or (scope = 'sku' and sku = :sku)`
        // (R2dbcQuotaRepositoryAdapterImpl). Le seed du contexte `graal` pose 24 quotas `default`
        // et un seul quota par sku, celui de `basic` — releve en base le 2026-09-25. On prend donc
        // `basic` : le locataire recoit les 24 quotas communs PLUS celui de ce palier, ce qui est
        // exactement ce que la seule donnee de reference existante decrit. Le jour ou la
        // facturation revient, c'est ici que le palier se decide, pas dans la base.
        if (StringUtils.isBlank(tenant.getSku())) {
            tenant.setSku(DEFAULT_TENANT_SKU);
        }
        // ┌─ L'IDENTIFIANT DE L'APPELANT EST HONORE ───────────────────────────────────────────┐
        // │ Le legacy ecrasait toujours l'id par un UUID : la demo (docs/strategie/scenario-   │
        // │ demo-v0.md) veut `X-Tenant: energie-demo`, pas un UUID, et dev/smoke A5 envoyait   │
        // │ deja un id que personne ne lisait. Mesure le 2026-09-25 : POST /tenants            │
        // │ {"id":"energie-demo"} → 201 avec id=790b1838-…. Un id fourni et bien forme est     │
        // │ garde ; sinon UUID, comme avant. Et comme un id fourni PEUT exister deja, on le    │
        // │ verifie AVANT de creer quoi que ce soit : la compensation d'echec supprime la     │
        // │ ligne par id, elle aurait efface le locataire existant a la place du doublon.     │
        // └────────────────────────────────────────────────────────────────────────────────────┘
        if (StringUtils.isBlank(tenant.getId())) {
            tenant.setId(UUID.randomUUID().toString());
        } else if (!TENANT_ID.matcher(tenant.getId()).matches()) {
            return Mono.error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                    "Tenant id must match " + TENANT_ID.pattern() + " (got '" + tenant.getId() + "')"));
        }
        return this.tenantRegistryAdapter.findTenantById(tenant.getId())
                .flatMap(existing -> Mono.<Tenant>error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                        "Tenant " + tenant.getId() + " already exists")))
                .switchIfEmpty(Mono.defer(() -> provision(tenant)));
    }

    private Mono<Tenant> provision(Tenant tenant) {
        return this.tenantIdentityAdapter.createTenant(tenant)
                .onErrorStop()
                .flatMap(t -> this.tenantRegistryAdapter.createTenant(t))
                .flatMap(t -> {
                    TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
                    return adapter.createTenantResources(t)
                            .flatMap(s -> adapter.enrichMetadata(s));
                })
//                .flatMap(t -> Boolean.valueOf(t.getMetadata().any().get("create-resources").toString()) ? this.tenantPlatformAdapter.createTenantResources(t) : Mono.just(t))
//                .flatMap(t -> Boolean.valueOf(t.getMetadata().any().get("create-resources").toString()) ? this.tenantPlatformAdapter.enrichMetadata(t) : Mono.just(t))
                .flatMap(t -> this.tenantRegistryAdapter.updateTenant(t))
                // ┌─ LA COMPENSATION NE COMPENSAIT RIEN ───────────────────────────────────────┐
                // │ `onErrorContinue` appelait `deleteTenant(tenant)` et jetait le Mono rendu.  │
                // │ Un Mono non souscrit n'execute RIEN : le realm Keycloak restait en place    │
                // │ alors que la ligne en base n'existait pas. Observe le 2026-09-25 apres      │
                // │ l'echec sur `type` — le realm etait bien la, le locataire nulle part.       │
                // │                                                                              │
                // │ `onErrorResume` souscrit la suppression, puis REPROPAGE l'erreur : l'appelant│
                // │ voit toujours son echec, et les deux cotes restent d'accord. Si la           │
                // │ suppression echoue a son tour on la journalise et on rend quand meme         │
                // │ l'erreur d'origine, qui est la cause.                                        │
                // └──────────────────────────────────────────────────────────────────────────────┘
                .onErrorResume(error -> {
                    log.error("Creation du locataire {} echouee, annulation (realm {} + ligne en base)",
                            tenant.getId(), tenant.getRealm(), error);
                    // DEUX choses a defaire, pas une. La creation ecrit d'abord le realm, PUIS la
                    // ligne en base, PUIS les ressources S3 ; un echec a la troisieme etape laissait
                    // la ligne derriere lui. Observe le 2026-09-25 : un locataire en base dont le
                    // realm n'existait plus. Les deux suppressions ignorent l'absence de leur cible
                    // (l'echec a pu survenir avant l'une ou l'autre).
                    return this.tenantIdentityAdapter.deleteTenant(tenant)
                            .onErrorResume(cleanup -> {
                                log.error("Le realm {} n'a pas pu etre supprime : il reste orphelin",
                                        tenant.getRealm(), cleanup);
                                return Mono.empty();
                            })
                            .then(this.tenantRegistryAdapter.deleteTenantById(tenant.getId())
                                    .onErrorResume(cleanup -> {
                                        log.error("La ligne du locataire {} n'a pas pu etre supprimee : elle reste orpheline",
                                                tenant.getId(), cleanup);
                                        return Mono.empty();
                                    }))
                            .then(Mono.error(error));
                });
        //TODO create event-update identity
    }

    /**
     * Le stockage d'un locataire cree sans lui (adaptateur absent ou en echec a l'epoque, ou buckets
     * supprimes depuis) : {@code createTenantResources} sur le locataire tel qu'il est en base, puis
     * reecriture scellee (le registre scelle les cles nommees comme des secrets) et invalidation du
     * cache. Les adaptateurs sont idempotents : un bucket deja au locataire est garde, des cles qui
     * marchent ne sont pas reecrites (un run en cours les detient), un bucket d'un autre proprietaire
     * est refuse en le nommant. Le droit (administrateur de la plateforme) est verifie par l'API.
     */
    @Override
    public Mono<Tenant> reprovisionStorage(String tenantId) {
        return this.tenantRegistryAdapter.findTenantById(tenantId)
                .flatMap(t -> {
                    TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
                    return adapter.createTenantResources(t).flatMap(adapter::enrichMetadata);
                })
                .flatMap(t -> {
                    t.setUpdated(this.instantFactory.now());
                    return this.tenantRegistryAdapter.updateTenant(t);
                })
                .flatMap(t -> invalidate(tenantId).thenReturn(t));
    }

    @Override
    public Mono<Tenant> updateTenant(Tenant oldTenant, Tenant newTenant) {
        Instant now = this.instantFactory.now();
        newTenant.setUpdated(now);
        return this.tenantRegistryAdapter.updateTenant(newTenant)
                .flatMap(t -> invalidate(newTenant.getId()).thenReturn(t));
    }

    @Override
    public Mono<Tenant> deleteTenantByTenantId(String tenantId) {
        if (SharedConstants.ADMIN_TENANT.equals(tenantId)) {
            return Mono.error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException("Can delete admin tenant"));
        }
        return this.findTenantByTenantId(tenantId)
                // ┌─ L'ORDRE DE LA SUPPRESSION, ET POURQUOI IL COMPTE ──────────────────────────┐
                // │ Avant : realm PUIS ressources S3 PUIS ligne en base, sans compensation. Les │
                // │ ressources S3 echouaient (501 du coffre, avant l'ADR 0015), donc la chaine  │
                // │ s'arretait APRES la suppression du realm et AVANT celle de la ligne :       │
                // │ un locataire en base dont le realm n'existe plus — inutilisable, et plus    │
                // │ supprimable puisque chaque nouvelle tentative rejouait le meme echec.       │
                // │ Constate par le chantier 14 (docs/handoff/J3-14.md) sur `energie-demo`.     │
                // │                                                                             │
                // │ Maintenant : les ressources S3 d'abord, et en BEST-EFFORT — un bucket qui   │
                // │ survit est recuperable et visible, alors qu'un locataire a moitie supprime  │
                // │ ne l'est pas. Puis le realm, puis la ligne. Si la ligne echoue apres la     │
                // │ suppression du realm, on le dit en ERROR avec les deux identifiants : c'est │
                // │ le seul etat qu'on ne peut plus defaire (un realm ne se recree pas a        │
                // │ l'identique, ses clients et leurs secrets sont perdus).                     │
                // └─────────────────────────────────────────────────────────────────────────────┘
                .flatMap(t -> deleteResources(t)
                        .onErrorResume(error -> {
                            log.warn("Les ressources S3 du locataire {} n'ont pas pu etre supprimees ;"
                                    + " la suppression continue, les buckets restent a nettoyer a la main",
                                    t.getId(), error);
                            return Mono.empty();
                        })
                        // Les lignes des AUTRES modules d'abord : tant que la ligne du locataire
                        // existe, elles sont encore atteignables et rattachables. Apres, elles sont
                        // orphelines et plus personne ne sait a qui elles appartenaient.
                        .then(Mono.defer(() -> {
                            TenantDataPurgeAdapter purge = this.tenantDataPurge.getIfAvailable();
                            return purge == null ? Mono.<Void>empty() : purge.purge(t);
                        }))
                        .then(this.tenantIdentityAdapter.deleteTenant(t))
                        .then(this.tenantRegistryAdapter.deleteTenantById(t.getId())
                                .onErrorResume(error -> {
                                    log.error("INCOHERENCE : le realm {} du locataire {} est supprime mais sa ligne"
                                            + " s_tenant.tenant n'a pas pu l'etre. Le locataire est inutilisable :"
                                            + " supprimer la ligne a la main.", t.getRealm(), t.getId(), error);
                                    return Mono.error(error);
                                }))
                        // ┌─ LE LOCATAIRE SUPPRIME RESTAIT RESOLU PENDANT UNE HEURE ────────────┐
                        // │ `updateTenant` invalidait le cache, la suppression NON. Mesure du    │
                        // │ 2026-09-25 (dev/smoke A9, chantier 11) : DELETE /tenants/{id} → 202, │
                        // │ puis GET /tenants/{id}?attribute=realm → 200 avec le realm d'un      │
                        // │ realm qui n'existe plus. Ce n'est pas qu'un smoke rouge : ce cache   │
                        // │ est celui que la CHAINE DE SECURITE interroge a chaque requete, donc │
                        // │ les jetons du locataire supprime continuaient d'etre acceptes (leur  │
                        // │ realm Keycloak etant supprime, la validation echouait ensuite — mais │
                        // │ par accident, pas par decision).                                     │
                        // └──────────────────────────────────────────────────────────────────────┘
                        .then(Mono.defer(() -> invalidate(t.getId())))
                        .thenReturn(t))
                ;
    }

    private Mono<Void> deleteResources(Tenant tenant) {
        TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
        return adapter.deleteTenantResources(tenant)
                .then();
    }
}
