package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les options d'Ecphoria (ADR 0120, contrat C4) : ce que la validation accepte et, surtout, ce qu'elle REFUSE en 400
 * {@code DATASTORE_INVALID} qui nomme le champ — un rôle inconnu, une empreinte qui n'est pas 64 chiffres hexadécimaux
 * minuscules, des noms en double, un namespace qui n'est pas une étiquette DNS, des {@code pod_labels} vides (un
 * sélecteur vide ouvrirait tout le namespace).
 */
public class EcphoriaDataStoreOptionsTest {

    public static final String SHA = "a".repeat(64);

    public static EcphoriaDataStoreOptions.ClientKey key(String name, String role, String sha) {
        EcphoriaDataStoreOptions.ClientKey k = new EcphoriaDataStoreOptions.ClientKey();
        k.setName(name);
        k.setRole(role);
        k.setSha256(sha);
        return k;
    }

    public static EcphoriaDataStoreOptions.ExternalClient external(String namespace, Map<String, String> labels) {
        EcphoriaDataStoreOptions.ExternalClient c = new EcphoriaDataStoreOptions.ExternalClient();
        c.setNamespace(namespace);
        c.setPodLabels(labels);
        return c;
    }

    public static EcphoriaDataStoreOptions keys(EcphoriaDataStoreOptions.ClientKey... keys) {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        o.setClientKeys(List.of(keys));
        return o;
    }

    public static EcphoriaDataStoreOptions externals(EcphoriaDataStoreOptions.ExternalClient... clients) {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        o.setExternalClients(List.of(clients));
        return o;
    }

    static void refused(EcphoriaDataStoreOptions options, String field) {
        assertThatThrownBy(options::validate).isInstanceOf(InternalException.class).hasMessageContaining("DATASTORE_INVALID")
                .hasMessageContaining(field);
    }

    @Test
    @DisplayName("des options vides, ou toutes remplies et bien formées, sont acceptées et normalisées")
    void validOptionsAreAccepted() {
        new EcphoriaDataStoreOptions().validate();
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        EcphoriaDataStoreOptions.Embedding e = new EcphoriaDataStoreOptions.Embedding();
        e.setProvider("Ollama");
        e.setModel("nomic-embed-text");
        e.setDimension(768);
        e.setUrl("http://ollama.ai.svc:11434");
        o.setEmbedding(e);
        o.setLexicalProfile("Multilingual");
        o.setClientKeys(List.of(key("client", "Service", SHA), key("backfill", "writer", "0123456789abcdef".repeat(4))));
        o.setExternalClients(List.of(external("app-prod", Map.of("app", "client-api", "app.kubernetes.io/component", "worker"))));
        o.validate();
        assertThat(o.getEmbedding().getProvider()).isEqualTo("ollama");
        assertThat(o.getLexicalProfile()).isEqualTo("multilingual");
        assertThat(o.getClientKeys()).extracting(EcphoriaDataStoreOptions.ClientKey::getRole).containsExactly("service", "writer");
        assertThat(o.engine()).isEqualTo("ecphoria");
        assertThat(DataStoreEngines.emptyOptions("ecphoria")).isInstanceOf(EcphoriaDataStoreOptions.class);
        assertThat(DataStoreEngines.family("ecphoria")).isEqualTo("search");
    }

    @ParameterizedTest(name = "le rôle {0} est refusé")
    @ValueSource(strings = {"root", "agent", "", "write", "readonly"})
    void anUnknownRoleIsRefused(String role) {
        refused(keys(key("k", role, SHA)), "client_keys[0].role");
    }

    @ParameterizedTest(name = "le rôle {0} est admis")
    @ValueSource(strings = {"reader", "writer", "service", "admin"})
    void everyDeclaredRoleIsAccepted(String role) {
        keys(key("k", role, SHA)).validate();
    }

    @ParameterizedTest(name = "l'empreinte « {0} » est refusée")
    @ValueSource(strings = {"", "abc", "A111111111111111111111111111111111111111111111111111111111111111", "g111111111111111111111111111111111111111111111111111111111111111",
            "11111111111111111111111111111111111111111111111111111111111111111", "sha256:1111111111111111111111111111111111111111111111111111111111111111"})
    void aBadDigestIsRefused(String sha) {
        refused(keys(key("k", "reader", sha)), "client_keys[0].sha256");
    }

    @Test
    @DisplayName("une empreinte absente, un nom absent, mal formé ou en double sont refusés")
    void namesAndMissingFieldsAreRefused() {
        refused(keys(key("k", "reader", null)), "client_keys[0].sha256");
        refused(keys(key(null, "reader", SHA)), "client_keys[0].name");
        refused(keys(key("Not Valid", "reader", SHA)), "client_keys[0].name");
        refused(keys(key("-a", "reader", SHA)), "client_keys[0].name");
        refused(keys(key("same", "reader", SHA), key("same", "writer", SHA)), "'same' is already used");
    }

    @Test
    @DisplayName("des pod_labels vides ou absents sont REFUSÉS : un sélecteur vide ouvrirait tout le namespace")
    void emptyPodLabelsAreRefused() {
        refused(externals(external("client", Map.of())), "external_clients[0].pod_labels is required");
        refused(externals(external("client", null)), "external_clients[0].pod_labels is required");
        assertThatThrownBy(() -> externals(external("client", Map.of())).validate()).hasMessageContaining("whole namespace");
    }

    @ParameterizedTest(name = "le namespace « {0} » est refusé")
    @ValueSource(strings = {"", "Client", "a_b", "-a", "a-", "a.b", "a/b", " ", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void aNamespaceMustBeADnsLabel(String namespace) {
        refused(externals(external(namespace, Map.of("app", "x"))), "external_clients[0].namespace");
    }

    @Test
    @DisplayName("des labels de pods mal formés sont refusés (nom, valeur, nombre)")
    void badLabelsAreRefused() {
        refused(externals(external("ns", Map.of("bad key", "x"))), "pod_labels has an invalid label name");
        refused(externals(external("ns", Map.of("app", "a b"))), "pod_labels['app']");
        refused(externals(external("ns", Map.of("app", "x".repeat(64)))), "pod_labels['app']");
        java.util.Map<String, String> many = new java.util.HashMap<>();
        for (int i = 0; i < 11; i++) {
            many.put("l" + i, "v");
        }
        refused(externals(external("ns", many)), "at most 10 labels");
        externals(external("ns", Map.of("app.kubernetes.io/name", "x", "tier", ""))).validate();
    }

    @Test
    @DisplayName("fournisseur de vecteurs, dimension, adresse et profil lexical : bornés")
    void embeddingAndLexicalProfileAreBounded() {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        o.setLexicalProfile("klingon");
        refused(o, "options.lexical_profile");
        EcphoriaDataStoreOptions p = new EcphoriaDataStoreOptions();
        EcphoriaDataStoreOptions.Embedding e = new EcphoriaDataStoreOptions.Embedding();
        e.setProvider("cohere");
        p.setEmbedding(e);
        refused(p, "options.embedding.provider");
        e.setProvider("ollama");
        e.setDimension(0);
        refused(p, "options.embedding.dimension");
        e.setDimension(384);
        e.setUrl("ftp://x");
        refused(p, "options.embedding.url");
        e.setUrl("http://x\"y");
        refused(p, "options.embedding.url");
        e.setUrl("http://ollama:11434");
        p.validate();
        e.setProvider("none");
        refused(p, "meaningless with provider none");
    }

    @Test
    @DisplayName("trop de clés ou de clients externes sont refusés")
    void countsAreBounded() {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        java.util.List<EcphoriaDataStoreOptions.ClientKey> many = new java.util.ArrayList<>();
        for (int i = 0; i <= EcphoriaDataStoreOptions.MAX_CLIENT_KEYS; i++) {
            many.add(key("k" + i, "reader", SHA));
        }
        o.setClientKeys(many);
        refused(o, "client_keys holds at most");
    }
}
