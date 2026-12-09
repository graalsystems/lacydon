package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Map;

/**
 * ADR 0114, lot K2 (PR 3, chemin d'un run) : ce que la lecture d'une connexion kerbérisée POUR UN RUN
 * ({@code DataConnectionManager#internalFindConnections}) pose EN MÉMOIRE sur elle, jamais écrit ni rendu
 * ({@code DataConnection#getKerberosProjection()}, transitoire, {@code @JsonIgnore}).
 *
 * <ul>
 *   <li>{@code identity} : l'identité Kerberos du projet que la connexion désigne ({@code kerberos_identity_id}, identité
 *       EXPLICITE), {@code null} pour une connexion d'avant ({@code kerberos_principal} ou {@code kerberos_managed},
 *       identité IMPLICITE) ;</li>
 *   <li>{@code realm} : le realm de l'identité explicite — déclaré ({@code s_system.kerberos_realm}) ou projection du KDC
 *       géré ({@link KerberosRealm#isManaged()}) ; {@code null} pour une identité implicite (son realm est celui de
 *       {@code kerberos_principal}, ses KDC ceux de {@code kerberos_kdcs}) ;</li>
 *   <li>{@code serviceRealms} : les realms des principaux de SERVICE de la connexion, quand ce n'est pas le realm de
 *       l'identité, résolus par (locataire, nom) parmi les realms déclarés et celui du KDC géré — un service d'un realm
 *       inconnu n'y est pas (le run ne sait ni son KDC ni son chemin : le journal le dit).</li>
 * </ul>
 *
 * <p>Aucun secret : {@code identity.secretId} nomme le secret (keytab ou mot de passe), qui ne s'ouvre qu'au lancement
 * sous l'IDENTITÉ du job ({@code LowCodeSecrets#kerberosSecret}).</p>
 */
public record KerberosProjection(KerberosIdentity identity, KerberosRealm realm, List<KerberosRealm> serviceRealms) {

    public KerberosProjection {
        serviceRealms = serviceRealms == null ? List.of() : List.copyOf(serviceRealms);
    }

    /** Une identité désignée par {@code kerberos_identity_id}. */
    public boolean explicit() {
        return this.identity != null;
    }

    /** La source de la clé : {@code keytab}, {@code password}, {@code managed} ; {@code null} pour une identité implicite. */
    public String source() {
        return this.identity == null ? null : this.identity.getSource();
    }

    public boolean password() {
        return KerberosIdentity.PASSWORD.equals(source());
    }

    /**
     * ADR 0114, lot K3 : la clé (keytab ou jetons) reste dans un Secret du namespace de l'infrastructure de l'identité,
     * jamais lu par graal ; monté par le kubelet dans un conteneur de la plateforme.
     */
    public boolean clusterSecret() {
        return KerberosIdentity.CLUSTER_SECRET.equals(source());
    }

    /** Lot K3b : des jetons de délégation Hadoop fournis par le client — ni {@code kinit}, ni sidecar, ni {@code krb5.conf}. */
    public boolean delegationTokens() {
        return clusterSecret() && KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(this.identity.getContent());
    }

    /** Les realms à rendre au {@code krb5.conf} en plus de celui de l'identité, par nom. */
    public Map<String, KerberosRealm> serviceRealmsByName() {
        Map<String, KerberosRealm> out = new java.util.LinkedHashMap<>();
        this.serviceRealms.forEach(r -> out.putIfAbsent(r.getName(), r));
        return out;
    }

    @Override
    public String toString() {
        return "KerberosProjection[identity=" + (this.identity == null ? null : this.identity.getId())
                + ", realm=" + (this.realm == null ? null : this.realm.getName())
                + ", serviceRealms=" + this.serviceRealms.stream().map(KerberosRealm::getName).toList() + "]";
    }
}
