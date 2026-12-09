package graal.systems.system.domain;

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

import graal.systems.system.LowCodeCredentials;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.Quotas;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Les secrets d'un locataire, scelles par le port {@link TenantSecretStore}
 * (<a href="../../../../../../../../../../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md">ADR 0015</a>).
 *
 * <h2>Ce qui a change le 2026-09-26</h2>
 * <p>Ce gestionnaire ecrivait et lisait dans <strong>HashiCorp Vault</strong>, par
 * {@code VaultRepositoryAdapterFactory}. Vault a ete retire avec l'ancienne plateforme : la
 * fabrique rendait donc <strong>501 {@code feature_disabled / tenant-secret-store}</strong> pour
 * tout locataire, et avec elle <strong>toute la fonction secrets</strong> — {@code POST /secrets},
 * mais aussi {@code POST /buckets}, qui commence par creer deux secrets (les identifiants S3 du
 * bucket). Mesure du 2026-09-26, etape « bucket » du seed de demonstration :
 * {@code 501 feature_disabled : La fonction « tenant-secret-store » n'est pas activee}.</p>
 *
 * <p>Le port existait deja et sa valeur par defaut est le chiffrement en base (AES-256-GCM, cle
 * par locataire derivee de {@code GRAAL_SECRETS_SALT_KEY} par HKDF). Il suffisait de l'utiliser :
 * la colonne {@code s_system.secret.data} porte desormais la forme scellee {@code enc:v1:…} au
 * lieu du clair, et {@code open} rend telle quelle une valeur qu'il ne reconnait pas — donc les
 * lignes ecrites <strong>avant</strong> ce changement se lisent encore. Un locataire dont les
 * metadonnees designent un Vault continue de passer par Vault
 * ({@code RoutingTenantSecretStore}).</p>
 *
 * <p>Le clair ne franchit que deux frontieres : l'appelant qui cree le secret, et l'appelant qui
 * le lit avec la permission {@code /secret/read}. Rien n'est journalise.</p>
 *
 * <h2>Le coffre externe du locataire (ADR 0095, 2026-10-27)</h2>
 * <p>La valeur passe par {@link TenantSecretValues} : dans le coffre externe du locataire s'il en a designe un
 * (la colonne ne garde que la reference {@code ext:v1:…}), scellee en base sinon. Toute ecriture ou lecture du
 * coffre externe a lieu APRES le controle de droit, jamais avant.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SecretManager implements SecretManagerInputPort {

    private final SecretRepositoryAdapter secretRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final TenantSecretValues values;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;
    private final graal.systems.system.adapter.BucketRepositoryAdapter bucketRepositoryAdapter;

    @Override
    public Flux<Secret> findSecrets(Tenant tenant) {
        return this.secretRepositoryAdapter.findSecrets(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.SECRET_READ));
    }

    @Override
    public Mono<Secret> findSecretById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_READ,
                this.secretRepositoryAdapter.findSecretById(tenant, id)
                        .flatMap(secret -> refuseHeld(secret).then(Mono.defer(() -> open(tenant, secret)))));
    }

    @Override
    public Mono<Secret> findSecretMetadataById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_READ,
                this.secretRepositoryAdapter.findSecretById(tenant, id));
    }

    @Override
    public Mono<Secret> updateSecret(Tenant tenant, Secret oldSecret, Secret newSecret) {
        // Revue de sécurité du 2026-10-02 : les droits étaient vérifiés sur oldSecret, mais l'écriture
        // visait newSecret.getId(), venu du patch — `replace /id` réécrivait un AUTRE secret, labels
        // compris. L'id (et la création) restent ceux du secret vérifié, et les labels qui DÉSIGNENT
        // un secret (son bucket, son projet) ne se changent pas par un PATCH.
        keepImmutable(oldSecret, newSecret);
        // La valeur en clair ne survit pas a l'appel : on scelle AVANT d'ecrire. Une valeur deja
        // scellee (relecture puis re-ecriture du meme objet) n'est pas scellee deux fois. ADR 0095 : le
        // scellement peut ECRIRE dans le coffre externe, il a donc lieu APRES le controle de droit.
        String clair = newSecret.getData();
        String previous = oldSecret.getData();
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, oldSecret.getId(), CommonActions.SECRET_EDIT,
                refuseHeld(oldSecret)
                        .then(refuseManagedValueChange(tenant, oldSecret, clair))
                        .then(Mono.defer(() -> seal(tenant, newSecret).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())))
                        .flatMap(sealed -> {
                            newSecret.setData(sealed.orElse(null));
                            return this.secretRepositoryAdapter.updateSecret(tenant, newSecret)
                                    .flatMap(j -> forgetReplaced(tenant, previous, sealed.orElse(null)).thenReturn(j));
                        })
                        .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
                        .map(j -> {
                            j.setData(clair);
                            return j;
                        })
        );
    }

    @Override
    public Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids) {
        // ADR 0095 : le droit d'abord, la valeur ensuite (l'ouvrir peut appeler le coffre externe).
        return this.secretRepositoryAdapter.findSecretsByIds(tenant, ids)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.SECRET_READ))
                .concatMap(secret -> refuseHeld(secret).then(Mono.defer(() -> open(tenant, secret))));
    }

    @Override
    public Mono<Secret> createSecret(Tenant tenant, Secret secret) {
        // Revue de sécurité du 2026-10-02 (6) : rattacher un secret à un projet le rend remissible aux
        // runs low-code de CE projet ; comme pour un bucket, il faut pouvoir modifier ce projet. Et sa
        // destination (lowcode-host) a une forme canonique (3, 16) : la comparaison est exacte.
        if (secret.getLabels() != null && secret.getLabels().containsKey(LowCodeCredentials.SECRET_HOST_LABEL)
                && !LowCodeCredentials.isCanonicalHost(secret.getLabels().get(LowCodeCredentials.SECRET_HOST_LABEL))) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "labels." + LowCodeCredentials.SECRET_HOST_LABEL, "<fqdn or ip>:<port>, lowercase, port without leading zero",
                    secret.getLabels().get(LowCodeCredentials.SECRET_HOST_LABEL)));
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(LowCodeCredentials.SECRET_API_HOST_LABEL)
                && !LowCodeCredentials.isCanonicalHost(secret.getLabels().get(LowCodeCredentials.SECRET_API_HOST_LABEL))) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "labels." + LowCodeCredentials.SECRET_API_HOST_LABEL, "<fqdn or ip>:<port>, lowercase, port without leading zero",
                    secret.getLabels().get(LowCodeCredentials.SECRET_API_HOST_LABEL)));
        }
        String project = secret.getLabels() == null ? null : secret.getLabels().get(LowCodeCredentials.PROJECT_LABEL);
        Mono<Secret> created = Mono.defer(() -> internalCreateSecret(tenant, secret));
        if (graal.systems.system.HeldSecrets.isHeld(secret)) {
            // Seule la plateforme pose ce label (ADR 0114) : à la main, il ferait un secret que personne ne lit ni ne retire.
            created = ReactiveSecurityContextHolder.getContext()
                    .map(c -> SystemAuthentications.isSystem(c.getAuthentication()))
                    .defaultIfEmpty(false)
                    .flatMap(system -> system ? internalCreateSecret(tenant, secret)
                            : Mono.error(StandardErrorCodes.SECRET_HELD.wrapAsException("(new)", "labels reserved to the platform " + graal.systems.system.HeldSecrets.LABELS)));
        }
        return project == null ? created
                : this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, project, CommonActions.PROJECT_EDIT, created);
    }

    private Mono<Secret> internalCreateSecret(Tenant tenant, Secret secret) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.SECRET_CREATE,
                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.SECRETS_MAX, 1)
                        .flatMap(b -> {
                            if (b.getT1()) {
                                Instant now = this.instantFactory.now();
                                secret.setUpdated(now);
                                secret.setCreated(now);
                                secret.setId(UUID.randomUUID().toString());

                                // Le clair est rendu a l'appelant (BucketManager en a besoin pour
                                // signer ses requetes S3) et ne part PAS en base.
                                String clair = secret.getData();
                                return seal(tenant, secret).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                                        .flatMap(sealed -> {
                                            secret.setData(sealed.orElse(null));
                                            // Une valeur deja ecrite dans le coffre externe ne doit pas y rester orpheline.
                                            return this.secretRepositoryAdapter.createSecret(tenant, secret)
                                                    .onErrorResume(e -> forgetQuietly(tenant, sealed.orElse(null)).then(Mono.error(e)));
                                        })
                                        .onErrorStop()
                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, 1).thenReturn(p))
                                        .map(p -> {
                                            p.setData(clair);
                                            return p;
                                        });
                            }
                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("secrets", b.getT2(), b.getT3(), b.getT4()));
                        }));
    }

    @Override
    public Mono<Secret> deleteSecretById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_DELETE,
                this.secretRepositoryAdapter.findSecretById(tenant, id)
                        .flatMap(s -> refuseHeld(s).thenReturn(s))
                        .flatMap(s -> this.secretRepositoryAdapter.deleteSecret(tenant, s).thenReturn(s))
                        .flatMap(s -> {
                                    // Sans effet quand la valeur scellee vit en base ; supprime la valeur du
                                    // coffre externe du locataire (ADR 0095), sans faire echouer la suppression.
                                    return forgetQuietly(tenant, s.getData())
                                            .thenReturn(s)
                                            .then(this.searchOperationAdapter.delete(tenant, s))
                                            .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, -1))
                                            .thenReturn(s);
                                }
                        ));
    }

    /**
     * La cle de scellement d'un secret. Elle doit etre <strong>stable</strong> et
     * <strong>propre au secret</strong> : le magasin chiffre la lie a la valeur scellee (donnee
     * additionnelle authentifiee), donc une valeur ne se dechiffre pas sous une autre cle. L'id
     * convient — le nom, non : il est modifiable par {@code PATCH}.
     */
    /** Labels posés à la création, qui rattachent un secret à ce qu'il protège : jamais changés par un PATCH. */
    static final java.util.Set<String> IMMUTABLE_LABELS = java.util.Set.of(
            LowCodeCredentials.SECRET_BUCKET_LABEL, LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL,
            LowCodeCredentials.SECRET_API_HOST_LABEL, graal.systems.system.HeldSecrets.KDC_ROOT_LABEL,
            graal.systems.system.HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL,
            // ADR 0114, lot K2 (PR 3) : le mot de passe d'une identité Kerberos et le realm d'une clé d'identité ne
            // changent pas de nature sous elle (relus au lancement par LowCodeSecrets#kerberosSecret).
            LowCodeCredentials.SECRET_PASSWORD_LABEL, LowCodeCredentials.SECRET_REALM_LABEL,
            // Revue sécurité de K2/K4 (2026-11-25, mineur 6) : la keytab aussi. Retiré par PATCH, le label faisait d'une keytab
            // un secret ordinaire, remis en LOWCODE_SECRET_* (LowCodeSecrets#secret ne refuse une clé Kerberos que par lui).
            LowCodeCredentials.SECRET_KEYTAB_LABEL);

    static void keepImmutable(Secret oldSecret, Secret newSecret) {
        newSecret.setId(oldSecret.getId());
        newSecret.setCreated(oldSecret.getCreated());
        java.util.Map<String, String> labels = new java.util.HashMap<>(newSecret.getLabels() == null ? java.util.Map.of() : newSecret.getLabels());
        labels.keySet().removeAll(IMMUTABLE_LABELS);
        if (oldSecret.getLabels() != null) {
            oldSecret.getLabels().forEach((k, v) -> {
                if (IMMUTABLE_LABELS.contains(k)) {
                    labels.put(k, v);
                }
            });
        }
        newSecret.setLabels(labels);
    }

    /**
     * Les clés d'un bucket MANAGÉ sont générées par la plateforme et posées sur l'utilisateur S3 qu'elle crée :
     * en remplacer la valeur ici ferait dériver le secret de l'utilisateur réel, en silence. Refus nommé
     * (2026-10-05). Les secrets d'un bucket EXTERNE (S3, GCP : les identifiants de l'utilisateur) se remplacent.
     */
    private Mono<Void> refuseManagedValueChange(Tenant tenant, Secret oldSecret, String newValue) {
        String bucketId = oldSecret.getLabels() == null ? null : oldSecret.getLabels().get("bucket");
        if (newValue == null || bucketId == null) {
            return Mono.empty();
        }
        return this.bucketRepositoryAdapter.findBucketByBucketId(tenant, bucketId)
                .filter(bucket -> bucket.getUri() instanceof graal.systems.system.ManagedS3Uri)
                .flatMap(bucket -> Mono.<Void>error(StandardErrorCodes.SECRET_MANAGED.wrapAsException(
                        oldSecret.getId(), "keys of managed bucket " + bucketId)));
    }

    /** Un secret tenu par la plateforme ne s'ouvre, ne se remplace ni ne se retire par les chemins ordinaires. */
    private static Mono<Void> refuseHeld(Secret secret) {
        return graal.systems.system.HeldSecrets.isHeld(secret)
                ? Mono.error(StandardErrorCodes.SECRET_HELD.wrapAsException(secret.getId(), graal.systems.system.HeldSecrets.holder(secret)))
                : Mono.empty();
    }

    @Override
    public Mono<Secret> internalOpenHeldSecret(Tenant tenant, String id) {
        return this.secretRepositoryAdapter.findSecretById(tenant, id)
                .filter(graal.systems.system.HeldSecrets::isHeld)
                .flatMap(secret -> open(tenant, secret));
    }

    @Override
    public Mono<Secret> internalDeleteHeldSecret(Tenant tenant, String id) {
        return this.secretRepositoryAdapter.findSecretById(tenant, id)
                .filter(graal.systems.system.HeldSecrets::isHeld)
                .flatMap(s -> this.secretRepositoryAdapter.deleteSecret(tenant, s).thenReturn(s))
                .flatMap(s -> forgetQuietly(tenant, s.getData())
                        .then(this.searchOperationAdapter.delete(tenant, s))
                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, -1))
                        .thenReturn(s));
    }

    /** La forme stockee de la valeur (scellee en base ou reference externe) ; vide si le secret n'en porte pas. */
    private Mono<String> seal(Tenant tenant, Secret secret) {
        String data = secret.getData();
        if (data == null) {
            return Mono.empty();
        }
        if (this.values.isSealed(data)) {
            return Mono.just(data);
        }
        return this.values.seal(tenant, secret.getId(), data);
    }

    private Mono<Secret> open(Tenant tenant, Secret secret) {
        return this.values.open(tenant, secret.getId(), secret.getData())
                .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .map(clear -> {
                    secret.setData(clear.orElse(null));
                    return secret;
                });
    }

    /** L'ancienne valeur externe, remplacee par une autre reference (ou rescellee en base) : elle quitte le coffre. */
    private Mono<Void> forgetReplaced(Tenant tenant, String previous, String next) {
        // next nul : le PATCH ne remplace pas la valeur (la colonne garde l'ancienne, coalesce) — on ne l'oublie surtout pas
        if (next == null || !TenantSecretValues.isExternal(previous) || previous.equals(next)) {
            return Mono.empty();
        }
        return forgetQuietly(tenant, previous);
    }

    private Mono<Void> forgetQuietly(Tenant tenant, String stored) {
        return this.values.forget(tenant, stored)
                .onErrorResume(e -> {
                    log.warn("Locataire {} : une valeur n'a pas pu etre supprimee de son coffre externe ({}) ; elle y reste",
                            tenant.getId(), e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                                    ? ie.getError().getCode() : e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }
}
