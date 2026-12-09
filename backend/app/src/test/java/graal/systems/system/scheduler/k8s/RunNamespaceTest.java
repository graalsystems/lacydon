package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.k8s.NamespaceUtils;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le namespace d'exécution est <strong>reçu</strong>, jamais créé.
 *
 * <p>{@code getOrCreateNamespace} calculait {@code "tenant-" + tenant.getId()} et <strong>créait le
 * Namespace</strong>. Sur le paved road, les trois gestes sont impossibles : {@code Namespace} est
 * cluster-scoped, les droits du scheduler sont bornés au seul {@code graal-run}, et ce namespace ne
 * doit recevoir aucun Secret. Première exécution d'un job : 403 garanti.</p>
 */
class RunNamespaceTest {

    private NamespaceUtils namespaceUtils;
    private Tenant tenant;

    @BeforeEach
    void before() {
        this.namespaceUtils = new NamespaceUtils();
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
    }

    @Test
    @DisplayName("le namespace configuré est utilisé tel quel, pour tous les locataires")
    void theConfiguredNamespaceWins() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant)).isEqualTo("graal-run");

        Tenant autre = new Tenant();
        autre.setId("un-autre");
        assertThat(this.namespaceUtils.getRunNamespace(autre)).isEqualTo("graal-run");
    }

    @Test
    @DisplayName("sans configuration, repli sur le nom du legacy — mais toujours sans le créer")
    void withoutConfigurationTheLegacyNameIsUsedButNeverCreated() {
        this.namespaceUtils.setRunNamespace("");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant)).isEqualTo("tenant-energie-demo");
    }

    @Test
    @DisplayName("le watcher d'événements reconnaît le namespace d'exécution configuré")
    void theEventWatcherRecognisesTheConfiguredNamespace() {
        this.namespaceUtils.setRunNamespace("graal-run");

        // Le filtre historique était `startsWith("tenant-")`. Avec un namespace unique et configuré,
        // il est faux pour TOUS les événements : le watcher ignorerait tout, et aucun run ne
        // changerait jamais d'état.
        assertThat(this.namespaceUtils.isRunNamespace("graal-run")).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("tenant-energie-demo")).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace("graal")).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace(null)).isFalse();
    }

    @Test
    @DisplayName("sans configuration, le watcher garde la convention du legacy")
    void withoutConfigurationTheWatcherKeepsTheLegacyConvention() {
        this.namespaceUtils.setRunNamespace(null);

        assertThat(this.namespaceUtils.isRunNamespace("tenant-energie-demo")).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("graal-run")).isFalse();
    }

    // --- 2026-10-23 : le namespace de la cible -------------------------------------------------

    private static KubernetesTarget target(String namespace) {
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        return target;
    }

    @Test
    @DisplayName("une cible qui nomme son namespace l'emporte sur graal.run.namespace ; vide ou absente : le configuré")
    void theTargetNamespaceWinsWhenSet() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target("equipe-data"))).isEqualTo("equipe-data");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target(" equipe-data "))).isEqualTo("equipe-data");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target(null))).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target("  "))).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, null)).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(null, target("equipe-data"))).isEqualTo("equipe-data");
    }

    @Test
    @DisplayName("le watcher d'une cible à namespace n'accepte que CE namespace, pas graal-run")
    void theWatcherOfATargetAcceptsOnlyItsNamespace() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.isRunNamespace("equipe-data", target("equipe-data"))).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("graal-run", target("equipe-data"))).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace(null, target("equipe-data"))).isFalse();
        // Sans namespace propre : la règle d'avant.
        assertThat(this.namespaceUtils.isRunNamespace("graal-run", target(null))).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("equipe-data", target(null))).isFalse();
    }

    @Test
    @DisplayName("un namespace est un label DNS-1123 de 63 caractères au plus")
    void aNamespaceIsADns1123Label() {
        assertThat(NamespaceUtils.isValidNamespace("graal-run")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("a")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("0equipe-2")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("a".repeat(63))).isTrue();

        assertThat(NamespaceUtils.isValidNamespace("a".repeat(64))).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("Graal-Run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("-graal")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal-")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal.run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal_run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace(null)).isFalse();
    }
}
