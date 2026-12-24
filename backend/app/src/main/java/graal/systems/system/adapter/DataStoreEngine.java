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
 * The SPI of a managed data store engine (ADR 0120 §2): ONE bean per implemented engine, gathered by
 * {@link DataStoreEngineRegistry}. What the engine knows about itself — identity, image, ports, StatefulSet
 * template, secrets, addresses, connection, inspection; what the PLATFORM allows of it is in the policy
 * ({@code DataStoreEnginePolicy}) and what the engine CAN do in {@code DataStoreEngines#capability}.
 *
 * <p>An engine without a bean (lot 2: all except Qdrant) answers 501 {@code datastore.<engine>}.</p>
 */
public interface DataStoreEngine {

    /** {@code qdrant}, {@code opensearch}, {@code neo4j}, {@code milvus}. */
    String id();

    /**
     * The reason for the 501 {@code datastore.<engine>} (image absent, outside Harbor…), or {@code null} if the
     * engine serves.
     */
    String unavailable();

    /** The engine image; only call it if {@link #unavailable()} is {@code null}. */
    String image();

    /** The announced version (image tag). */
    String version();

    /** The client ports then the peer ports. */
    List<DataStorePort> ports();

    /** The StatefulSet template, {@code datastore.<engine>.statefulset.yaml.ftl}. */
    String statefulSetTemplate();

    /** The uid (and fsGroup) of the image: non-root. */
    int runAsUser();

    /** What the engine template reads in addition to the common model. */
    Map<String, Object> model(DataStore dataStore);

    /** The secrets graal-api generates at creation. */
    DataStoreCredentials newCredentials();

    /** The keys of the Secret of the customer's namespace (values in clear text, encoded by the adapter). */
    Map<String, String> secretData(DataStoreCredentials credentials);

    /**
     * The keys of the Secret when they ALSO depend on the data store (Ecphoria: the client keys declared in its
     * options); by default, {@link #secretData(DataStoreCredentials)}.
     */
    default Map<String, String> secretData(DataStore dataStore, DataStoreCredentials credentials) {
        return secretData(credentials);
    }

    /**
     * Can the engine receive more members on an ALREADY created data store? True by default; false (Ecphoria:
     * the composition of its Raft group is set at first startup): scaling up answers 501 {@code
     * datastore.<engine>.scale-up}.
     */
    default boolean scalesUp(DataStore dataStore) {
        return true;
    }

    /** Does the certificate carry {@code clientAuth} (mutual TLS between peers)? */
    default boolean mutualTls() {
        return false;
    }

    /** The addresses of the data store, {@code host} = {@code <service>.<namespace>.svc}. */
    List<DataStoreEndpoint> endpoints(DataStore dataStore, String host);

    /** What the server sets on the options at each read (Qdrant: {@code replication_factor}). */
    default void decorate(DataStore dataStore) {
    }

    /** The type of the managed connection of the data store (ADR 0108): the engine name. */
    default String connectionType() {
        return id();
    }

    /** The account of the managed connection; {@code null} for an API key engine (Qdrant). */
    default String readUsername() {
        return null;
    }

    /** The main client port (that of the managed connection). */
    default int mainPort() {
        return ports().stream().filter(p -> !p.peer()).findFirst().map(DataStorePort::port).orElse(0);
    }

    /**
     * What the data store contains, read with the READ secret over TLS pinned on {@code certificate}. By
     * default: 501 {@code datastore.<engine>.inspect}.
     */
    default Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Mono.error(new FeatureDisabledException("datastore." + id() + ".inspect"));
    }

    // ── Lots 6 to 9 (2026-11-14): what depends on the DATA STORE (Neo4j edition), accounts, bindings, scale-down ──

    /**
     * The feature of the 501 if THIS data store cannot be served while the engine serves (Neo4j Enterprise
     * without an Enterprise image: {@code datastore.neo4j-enterprise}); {@code null} otherwise.
     */
    default String unavailableFeature(DataStore dataStore) {
        return null;
    }

    /** The image of THIS data store (Neo4j: that of its edition). */
    default String image(DataStore dataStore) {
        return image();
    }

    /** The version of THIS data store. */
    default String version(DataStore dataStore) {
        return version();
    }

    /** The ports of THIS data store (Neo4j Enterprise adds its cluster ports). */
    default List<DataStorePort> ports(DataStore dataStore) {
        return ports();
    }

    /** The secrets of THIS data store (Neo4j Community: a single account, write = read). */
    default DataStoreCredentials newCredentials(DataStore dataStore) {
        return newCredentials();
    }

    /** The SUPPLEMENTAL groups of the pod (Milvus: 0, the image can only be read by the root group); empty by default. */
    default List<Integer> supplementalGroups() {
        return List.of();
    }

    /** The read account of THIS data store ({@code null}: API key only, Qdrant). */
    default String readUsername(DataStore dataStore) {
        return readUsername();
    }

    /** The write account of THIS data store ({@code null}: API key only, Qdrant). */
    default String writeUsername(DataStore dataStore) {
        return null;
    }

    /**
     * Neo4j Community has only one account: reading it means being able to write. True: a READ binding also
     * requires {@code /datastore/edit} of the identity (ADR 0120 §5).
     */
    default boolean singleAccount(DataStore dataStore) {
        return false;
    }

    /** The name of the REST address the low-code joins ({@code <P>_BASE_URL}, ADR 0120 §4). */
    default String restEndpoint(DataStore dataStore) {
        return "rest";
    }

    /** Can the engine REMOVE a member (draining, lot 9)? False by default: scaling down answers 501. */
    default boolean scalesDown(DataStore dataStore) {
        return false;
    }

    /**
     * Empties the member of ordinal {@code ordinal} (pod {@code <statefulset>-<ordinal>}) BEFORE it is removed:
     * its data goes to the other members, it no longer carries anything. {@code adminSecret}: the administration
     * account (Qdrant: the write key). BLOCKING in a {@code Blocking.call}, bounded by {@code timeout}.
     */
    default Mono<Void> drain(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal, java.time.Duration timeout) {
        return Mono.error(new FeatureDisabledException("datastore." + id() + ".scale-down"));
    }

    /** Forgets the removed member, once its pod is gone (exclusions lifted, peer or server removed from the cluster). */
    default Mono<Void> forget(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal) {
        return Mono.empty();
    }
}
