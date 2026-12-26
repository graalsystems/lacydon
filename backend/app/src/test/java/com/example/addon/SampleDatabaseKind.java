package com.example.addon;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.DatabaseKind;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * A kind of database as a module would declare it: MariaDB under another identifier, so that it is played against a
 * real server. The record lets a test change one part of the description, the malicious ones included.
 */
public record SampleDatabaseKind(String id, String label, String driverClass, DatabaseName databaseName,
                                 Set<Use> uses, Set<Encryption> encryptions,
                                 Function<Encryption, String> addresses, Map<Encryption, Integer> ports)
        implements DatabaseKind {

    public static final String ID = "sample-maria";

    private static final String BASE = "jdbc:mariadb://{host}:{port}/[{database}]?allowLocalInfile=false&allowMultiQueries=false"
            + "&connectTimeout=10000&sslMode=";

    public static SampleDatabaseKind mariadb() {
        return new SampleDatabaseKind(ID, "Sample database", "org.mariadb.jdbc.Driver", DatabaseName.OPTIONAL,
                EnumSet.allOf(Use.class), EnumSet.allOf(Encryption.class),
                mode -> BASE + switch (mode) {
                    case DISABLE -> "disable";
                    case REQUIRE -> "trust";
                    case VERIFY -> "verify-full";
                },
                Map.of(Encryption.DISABLE, 3306, Encryption.REQUIRE, 3306, Encryption.VERIFY, 3307));
    }

    public SampleDatabaseKind withId(String other) {
        return new SampleDatabaseKind(other, label, driverClass, databaseName, uses, encryptions, addresses, ports);
    }

    public SampleDatabaseKind withDriver(String other) {
        return new SampleDatabaseKind(id, label, other, databaseName, uses, encryptions, addresses, ports);
    }

    public SampleDatabaseKind withUses(Set<Use> other) {
        return new SampleDatabaseKind(id, label, driverClass, databaseName, other, encryptions, addresses, ports);
    }

    /** One address for every mode. */
    public SampleDatabaseKind withAddress(DatabaseName database, String address) {
        return new SampleDatabaseKind(id, label, driverClass, database, uses, encryptions, mode -> address, ports);
    }

    @Override
    public String driverInstructions() {
        return "Put the driver jar in the drivers directory and restart.";
    }

    @Override
    public boolean verified() {
        return false;
    }

    @Override
    public int defaultPort(Encryption encryption) {
        return this.ports.get(encryption);
    }

    @Override
    public String address(Encryption encryption) {
        return this.addresses.apply(encryption);
    }
}
