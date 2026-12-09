package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;

import java.util.Map;
import java.util.Set;

/**
 * Les secrets que la plateforme TIENT : écrits dans le coffre du locataire par graal-api, jamais rendus à personne.
 * La clé racine d'un KDC géré (ADR 0114, lot KG1) : qui la lit fabrique n'importe quel ticket du realm ; et le mot de
 * passe du compte de migration d'une base gérée ({@link #DATAWAREHOUSE_MIGRATION_LABEL}, 2026-11-12). {@code /secret/read} ne l'ouvre donc pas — ni par {@code /secrets}, ni en la citant dans les secrets d'un job,
 * les identifiants d'une image ou une connexion — et {@code /secret/edit} ou {@code /secret/delete} ne la remplacent
 * ni ne la retirent : seul le gestionnaire du KDC le fait ({@code internalOpenHeldSecret}, {@code internalDeleteHeldSecret}).
 * Reconnu par son label, posé à la création et immuable ({@code SecretManager#IMMUTABLE_LABELS}).
 */
public final class HeldSecrets {

    /** Le label de la clé racine d'un KDC géré : sa valeur est l'id du KDC. */
    public static final String KDC_ROOT_LABEL = "kerberos_kdc";

    /**
     * Le label du mot de passe du compte de MIGRATION d'une base gérée ({@code graal_migrate}, qui écrit ; ADR 0100,
     * addendum du 2026-11-12) : sa valeur est l'id de l'entrepôt. Il ne part qu'au Secret d'un run
     * {@code database-migration} dont l'IDENTITÉ a {@code /datawarehouse/edit} sur l'entrepôt : {@code /secret/read} sur
     * le locataire ne doit pas suffire à écrire dans la base.
     */
    public static final String DATAWAREHOUSE_MIGRATION_LABEL = "datawarehouse_migration";

    /**
     * Le label du compte (ou de la clé) d'ÉCRITURE d'un magasin géré (ADR 0120) : sa valeur est l'id du magasin. Il n'est
     * remis qu'aux identités qui ont {@code /datastore/edit} sur le magasin. Pour un moteur à compte UNIQUE (Neo4j
     * Community), il porte ce compte — le superutilisateur — et aucun secret de lecture n'existe (revue du 2026-11-14).
     */
    public static final String DATASTORE_WRITE_LABEL = "datastore_write";

    /**
     * Le label du compte (ou de la clé) en LECTURE SEULE d'un magasin géré (revue de sécurité du 2026-11-14) : sa valeur
     * est l'id du magasin. Scellé ordinaire avant, il s'obtenait par {@code /secret/read} seul (en le citant dans les
     * secrets d'un job), sans {@code /datastore/read} : un Tenant Developer, qui n'a aucun droit {@code /datastore/*},
     * le lisait. Il n'est remis qu'aux identités qui ont {@code /datastore/read} sur le magasin
     * ({@code DataStoreManager#internalRunAccount}) ; graal-api l'ouvre seul pour l'inspection. La connexion gérée n'en
     * porte aucune copie.
     */
    public static final String DATASTORE_READ_LABEL = "datastore_read";

    /**
     * Le label du compte d'ADMINISTRATION d'un magasin géré (ADR 0120, lots 6 à 8 : {@code admin} d'OpenSearch,
     * {@code neo4j} d'Enterprise, {@code root} de Milvus) : sa valeur est l'id du magasin. Remis à PERSONNE : graal-api
     * seul l'ouvre, pour le drainage d'une descente d'échelle (lot 9).
     */
    public static final String DATASTORE_ADMIN_LABEL = "datastore_admin";

    public static final Set<String> LABELS = Set.of(KDC_ROOT_LABEL, DATAWAREHOUSE_MIGRATION_LABEL, DATASTORE_WRITE_LABEL,
            DATASTORE_READ_LABEL, DATASTORE_ADMIN_LABEL);

    private HeldSecrets() {
    }

    public static boolean isHeld(Secret secret) {
        return secret != null && isHeld(secret.getLabels());
    }

    public static boolean isHeld(Map<String, String> labels) {
        return labels != null && LABELS.stream().anyMatch(labels::containsKey);
    }

    /** Pour le message d'erreur : ce que le secret protège, jamais sa valeur. */
    public static String holder(Secret secret) {
        if (secret.getLabels() != null && secret.getLabels().containsKey(KDC_ROOT_LABEL)) {
            return "root key of the managed Kerberos KDC " + secret.getLabels().get(KDC_ROOT_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATAWAREHOUSE_MIGRATION_LABEL)) {
            return "migration account of the managed data warehouse " + secret.getLabels().get(DATAWAREHOUSE_MIGRATION_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_WRITE_LABEL)) {
            return "write account of the managed data store " + secret.getLabels().get(DATASTORE_WRITE_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_READ_LABEL)) {
            return "read-only account of the managed data store " + secret.getLabels().get(DATASTORE_READ_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_ADMIN_LABEL)) {
            return "administration account of the managed data store " + secret.getLabels().get(DATASTORE_ADMIN_LABEL);
        }
        return "platform";
    }
}
