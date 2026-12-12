package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStorePort;
import graal.systems.system.DataStoreEndpoint;
import graal.systems.system.DataStoreInspection;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Le SPI d'un moteur de magasin géré (ADR 0120 §2) : UN bean par moteur implémenté, réunis par
 * {@link DataStoreEngineRegistry}. Ce que le moteur sait de lui-même — identité, image, ports, gabarit du StatefulSet,
 * secrets, adresses, connexion, inspection ; ce que la PLATEFORME en permet est dans la politique
 * ({@code DataStoreEnginePolicy}) et ce que le moteur PEUT dans {@code DataStoreEngines#capability}.
 *
 * <p>Un moteur sans bean (lot 2 : tous sauf Qdrant) répond 501 {@code datastore.<engine>}.</p>
 */
public interface DataStoreEngine {

    /** {@code qdrant}, {@code opensearch}, {@code neo4j}, {@code milvus}. */
    String id();

    /** Le motif du 501 {@code datastore.<engine>} (image absente, hors Harbor…), ou {@code null} si le moteur sert. */
    String unavailable();

    /** L'image du moteur ; à n'appeler que si {@link #unavailable()} est {@code null}. */
    String image();

    /** La version annoncée (étiquette de l'image). */
    String version();

    /** Les ports clients puis les ports entre pairs. */
    List<DataStorePort> ports();

    /** Le gabarit du StatefulSet, {@code datastore.<engine>.statefulset.yaml.ftl}. */
    String statefulSetTemplate();

    /** L'uid (et le fsGroup) de l'image : non-root. */
    int runAsUser();

    /** Ce que le gabarit du moteur lit en plus du modèle commun. */
    Map<String, Object> model(DataStore dataStore);

    /** Les secrets que graal-api tire à la création. */
    DataStoreCredentials newCredentials();

    /** Les clés du Secret du namespace du client (valeurs en clair, encodées par l'adaptateur). */
    Map<String, String> secretData(DataStoreCredentials credentials);

    /**
     * Les clés du Secret quand elles dépendent AUSSI du magasin (Ecphoria : les clés clientes déclarées dans ses options) ;
     * par défaut, {@link #secretData(DataStoreCredentials)}.
     */
    default Map<String, String> secretData(DataStore dataStore, DataStoreCredentials credentials) {
        return secretData(credentials);
    }

    /**
     * Le moteur sait-il recevoir des membres de plus sur un magasin DÉJÀ créé ? Vrai par défaut ; faux (Ecphoria : la
     * composition de son groupe Raft est posée au premier démarrage) : la montée répond 501
     * {@code datastore.<engine>.scale-up}.
     */
    default boolean scalesUp(DataStore dataStore) {
        return true;
    }

    /** Le certificat porte-t-il {@code clientAuth} (TLS mutuel entre pairs) ? */
    default boolean mutualTls() {
        return false;
    }

    /** Les adresses du magasin, {@code host} = {@code <service>.<namespace>.svc}. */
    List<DataStoreEndpoint> endpoints(DataStore dataStore, String host);

    /** Ce que le serveur pose sur les options à chaque lecture (Qdrant : {@code replication_factor}). */
    default void decorate(DataStore dataStore) {
    }

    /** Le type de la connexion gérée du magasin (ADR 0108) : le nom du moteur. */
    default String connectionType() {
        return id();
    }

    /** Le compte de la connexion gérée ; {@code null} pour un moteur à clé d'API (Qdrant). */
    default String readUsername() {
        return null;
    }

    /** Le port client principal (celui de la connexion gérée). */
    default int mainPort() {
        return ports().stream().filter(p -> !p.peer()).findFirst().map(DataStorePort::port).orElse(0);
    }

    /**
     * Ce que contient le magasin, lu avec le secret de LECTURE en TLS épinglé sur {@code certificate}. Par défaut : 501
     * {@code datastore.<engine>.inspect}.
     */
    default Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Mono.error(new FeatureDisabledException("datastore." + id() + ".inspect"));
    }

    // ── Lots 6 à 9 (2026-11-14) : ce qui dépend du MAGASIN (édition de Neo4j), comptes, liaisons, descente ──────

    /**
     * La fonction du 501 si CE magasin ne peut pas être servi alors que le moteur sert (Neo4j Enterprise sans image
     * Enterprise : {@code datastore.neo4j-enterprise}) ; {@code null} sinon.
     */
    default String unavailableFeature(DataStore dataStore) {
        return null;
    }

    /** L'image de CE magasin (Neo4j : celle de son édition). */
    default String image(DataStore dataStore) {
        return image();
    }

    /** La version de CE magasin. */
    default String version(DataStore dataStore) {
        return version();
    }

    /** Les ports de CE magasin (Neo4j Enterprise ajoute ses ports de cluster). */
    default List<DataStorePort> ports(DataStore dataStore) {
        return ports();
    }

    /** Les secrets de CE magasin (Neo4j Community : un seul compte, écriture = lecture). */
    default DataStoreCredentials newCredentials(DataStore dataStore) {
        return newCredentials();
    }

    /** Les groupes SUPPLÉMENTAIRES du pod (Milvus : 0, l'image ne se lit que par le groupe root) ; vide par défaut. */
    default List<Integer> supplementalGroups() {
        return List.of();
    }

    /** Le compte de lecture de CE magasin ({@code null} : clé d'API seule, Qdrant). */
    default String readUsername(DataStore dataStore) {
        return readUsername();
    }

    /** Le compte d'écriture de CE magasin ({@code null} : clé d'API seule, Qdrant). */
    default String writeUsername(DataStore dataStore) {
        return null;
    }

    /**
     * Neo4j Community n'a qu'un compte : le lire, c'est pouvoir écrire. Vrai : une liaison de LECTURE exige aussi
     * {@code /datastore/edit} de l'identité (ADR 0120 §5).
     */
    default boolean singleAccount(DataStore dataStore) {
        return false;
    }

    /** Le nom de l'adresse REST que le low-code joint ({@code <P>_BASE_URL}, ADR 0120 §4). */
    default String restEndpoint(DataStore dataStore) {
        return "rest";
    }

    /** Le moteur sait-il RETIRER un membre (drainage, lot 9) ? Faux par défaut : la descente répond 501. */
    default boolean scalesDown(DataStore dataStore) {
        return false;
    }

    /**
     * Vide le membre d'ordinal {@code ordinal} (le pod {@code <statefulset>-<ordinal>}) AVANT son retrait : ses données
     * vont aux autres membres, il ne porte plus rien. {@code adminSecret} : le compte d'administration (Qdrant : la clé
     * d'écriture). BLOQUANT dans un {@code Blocking.call}, borné par {@code timeout}.
     */
    default Mono<Void> drain(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal, java.time.Duration timeout) {
        return Mono.error(new FeatureDisabledException("datastore." + id() + ".scale-down"));
    }

    /** Oublie le membre retiré, une fois son pod parti (exclusions levées, pair ou serveur retiré du cluster). */
    default Mono<Void> forget(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal) {
        return Mono.empty();
    }
}
