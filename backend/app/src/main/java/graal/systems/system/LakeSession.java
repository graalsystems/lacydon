package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * On whose behalf graal-api opens a session on the SQL engine of a tenant (ADR 0133). It connects with an account of the
 * engine and gives this name as the session user; the engine repeats it in each question it asks about the session.
 *
 * <p>{@code lake~user~8f1c…}: a query of a person. Nobody but graal-api can choose such a name: the engine only accepts it
 * from the accounts whose passwords graal-api holds.</p>
 */
public record LakeSession(Use use, Principal principal, String id) {

    /** What the session is for. */
    public enum Use {
        /** To read tables. */
        READ("lake"),
        /** To know what a query would read, before it runs: decided like a read, but nothing is read. */
        PLAN("plan"),
        /** To run a statement composed by graal-api that writes into the schema of the tenant. */
        WRITE("lakew");

        private final String prefix;

        Use(String prefix) {
            this.prefix = prefix;
        }
    }

    public enum Principal {
        /** A person, by the identifier their assignments carry. */
        USER,
        /** A person who administers the platform: every right, no assignment. */
        ADMIN,
        /** A service identity, by the identifier its assignments carry. */
        CLIENT,
        /** The platform itself: every right, no assignment. */
        SYSTEM,
        /** An unattended SQL job. */
        JOB
    }

    /** No {@code ~}, no space, nothing that has a meaning in a header or in a rule of the engine. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._@:-]{1,200}");

    /**
     * The property every plan is opened with, always {@code false}: the engine then plans without the statistics of the
     * tables of the lake. They count and bound every row, also the ones hidden from the reader, and a plan shows what the
     * engine deduced from them.
     */
    public static final String PLAN_STATISTICS = "iceberg.statistics_enabled";

    /** The maintenance of the tables: the only session of the platform itself that writes. */
    public static final LakeSession MAINTENANCE = new LakeSession(Use.WRITE, Principal.SYSTEM, "maintenance");

    public LakeSession {
        if (use == null || principal == null || id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("not an identifier the engine can carry");
        }
    }

    /** The session user, as the engine repeats it. */
    public String user() {
        return this.use.prefix + "~" + this.principal.name().toLowerCase(Locale.ROOT) + "~" + this.id;
    }

    /** The same reader, for another use. */
    public LakeSession forUse(Use other) {
        return new LakeSession(other, this.principal, this.id);
    }

    /** Empty when the name is not exactly one that {@link #user()} writes. */
    public static Optional<LakeSession> parse(String user) {
        String[] parts = user == null ? new String[0] : user.split("~", -1);
        if (parts.length != 3 || !ID.matcher(parts[2]).matches()) {
            return Optional.empty();
        }
        for (Use use : Use.values()) {
            for (Principal principal : Principal.values()) {
                LakeSession session = new LakeSession(use, principal, parts[2]);
                if (session.user().equals(user)) {
                    return Optional.of(session);
                }
            }
        }
        return Optional.empty();
    }
}
