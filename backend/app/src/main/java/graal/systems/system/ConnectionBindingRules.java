package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules of the connections BOUND to a job (ADR 0109, 2026-11-05) — shape of the bindings, supported
 * types, names of
 * the run's variables. Shared by the writing of the job ({@code JobManager}, 400 {@code JOB_INVALID}) and the
 * launch
 * ({@code scheduler.k8s.ConnectionBindings}): a name is computed only here.
 *
 * <h2>The names</h2>
 * <p>{@code <prefix><sep><SUFFIX>}, where the separator is {@code __} if the prefix already contains {@code
 * __} (convention
 * of dlt's configuration paths: {@code DESTINATION__POSTGRES} gives {@code DESTINATION__POSTGRES__CREDENTIALS},
 * the DSN that dlt reads), {@code _} otherwise ({@code SOURCE_PG} gives {@code SOURCE_PG_PASSWORD}). Suffixes
 * by family:
 * {@link #DATABASE_SUFFIXES}, {@link #HTTP_SUFFIXES}, {@link #S3_SUFFIXES}.</p>
 *
 * <h2>Why the reserved prefixes and the forbidden nesting</h2>
 * <p>A binding's variables are set AFTER those of the user and the platform: without these two rules,
 * an {@code AWS} prefix would replace the low-code S3 keys, a {@code GRAAL} prefix the run's variables, and two
 * bindings {@code A} and {@code A_BASE} would both produce {@code A_BASE_URL}.</p>
 */
public final class ConnectionBindingRules {

    /** At most 16 bindings per job (like the cited connections, {@link RunConnections#MAX}). */
    public static final int MAX = 16;
    public static final String PREFIX_PATTERN = "^[A-Z][A-Z0-9_]{0,47}$";
    private static final Pattern PREFIX = Pattern.compile(PREFIX_PATTERN);

    /** The prefixes of the platform's and the pod tools' variables: a binding prefix does not take them. */
    public static final List<String> RESERVED = List.of("GRAAL", "LOWCODE", "OTEL", "AWS", "KRB5", "HADOOP", "SPARK",
            "JDK", "JAVA", "PYTHON", "LIQUIBASE", "POD", "NODE", "VIDEO");

    /** What a variable carries: a clear value in the Job, a value of the run's Secret, a mounted file. */
    public enum Kind { PLAIN, SECRET, FILE }

    public static final List<String> DATABASE_SUFFIXES = List.of("TYPE", "ROLE", "HOST", "PORT", "DATABASE", "SCHEMA", "USER",
            "SSLMODE", "SSLROOTCERT", "PASSWORD", "URL", "CREDENTIALS", "JDBC_URL");
    /**
     * {@code URL} carries the same value as {@code BASE_URL} (2026-11-06: client360 reads {@code BOOND_API_URL},
     * {@code WEBFLOW_API_URL}…; a {@code BOOND_API} prefix provides them). The OAuth modes (ADR 0112) add
     * {@code TOKEN_URL}, {@code CLIENT_ID}, {@code SCOPE} (in clear), the paths
     * {@code TOKEN_FILE} and {@code AUTH_HEADER_FILE}, and {@code TOKEN_EXPIRES_AT}, exported from its file like
     * {@code TOKEN} and {@code AUTH_HEADER}.
     */
    public static final List<String> HTTP_SUFFIXES = List.of("TYPE", "ROLE", "BASE_URL", "URL", "USER", "PASSWORD", "TOKEN",
            "AUTH_HEADER_NAME", "AUTH_HEADER", "TOKEN_URL", "CLIENT_ID", "SCOPE", "TOKEN_FILE", "AUTH_HEADER_FILE", "TOKEN_EXPIRES_AT");
    public static final List<String> S3_SUFFIXES = List.of("TYPE", "ROLE", "ENDPOINT_URL", "BUCKET", "REGION", "PATH", "URL",
            "ACCESS_KEY_ID", "SECRET_ACCESS_KEY");

    /**
     * An {@code ecphoria} store (extended ADR 0109, ADR 0126): the REST address, the key of THE binding (never the
     * administration one), the store's fixed tenant and, only if the address is https, the root certificate to pin.
     */
    public static final List<String> ECPHORIA_SUFFIXES = List.of("TYPE", "ROLE", "BASE_URL", "API_KEY", "TENANT", "SSLROOTCERT");

    private ConnectionBindingRules() {
    }

    /**
     * The types a binding can hand to a run: databases, {@code http}, {@code s3} and {@code ecphoria}. The other
     * managed stores (neo4j, milvus, qdrant, opensearch) are only bound implicitly, through a low-code DAG.
     */
    public static boolean supports(String type) {
        return type != null && (DataConnection.DATABASES.contains(type) || DataConnection.HTTP.equals(type) || DataConnection.S3.equals(type)
                || DataConnection.ECPHORIA.equals(type));
    }

    public static String separator(String prefix) {
        return prefix.contains("__") ? "__" : "_";
    }

    public static String name(String prefix, String suffix) {
        return prefix + separator(prefix) + suffix;
    }

    /** All the names that a binding of this type CAN produce (depending on the connection's fields, some stay absent). */
    public static List<String> names(String type, String prefix) {
        List<String> suffixes = DataConnection.HTTP.equals(type) ? HTTP_SUFFIXES
                : DataConnection.S3.equals(type) ? S3_SUFFIXES
                : DataConnection.ECPHORIA.equals(type) ? ECPHORIA_SUFFIXES
                : DataConnection.DATABASES.contains(type) ? DATABASE_SUFFIXES : List.of();
        List<String> names = new ArrayList<>(suffixes.size());
        suffixes.forEach(s -> names.add(name(prefix, s)));
        return names;
    }

    /** The connections the job cites ({@code connections}) and those it BINDS, without duplicates, in this order. */
    public static List<String> connectionIds(Options options) {
        if (options == null) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        if (options.getConnections() != null) {
            ids.addAll(options.getConnections());
        }
        if (options.getConnectionBindings() != null) {
            options.getConnectionBindings().stream().filter(b -> b != null && b.getConnectionId() != null)
                    .forEach(b -> ids.add(b.getConnectionId()));
        }
        return List.copyOf(ids);
    }

    /**
     * The shape of the bindings, without reading anything: at most {@value #MAX}, a connection, a {@code source} or
     * {@code destination} role, a {@value #PREFIX_PATTERN} prefix outside {@link #RESERVED}, unique, and that no
     * other
     * one extends ({@code A} and {@code A_B}: refused). 400 {@code JOB_INVALID} that names the binding.
     */
    public static void validate(List<ConnectionBinding> bindings) {
        if (bindings == null || bindings.isEmpty()) {
            return;
        }
        if (bindings.size() > MAX) {
            throw invalid("a job binds at most " + MAX + " connections, this one " + bindings.size());
        }
        List<String> prefixes = new ArrayList<>();
        for (int i = 0; i < bindings.size(); i++) {
            ConnectionBinding b = bindings.get(i);
            String at = "connection_bindings[" + i + "]";
            if (b == null) {
                throw invalid(at + " is empty");
            }
            if (b.getConnectionId() == null || b.getConnectionId().isBlank()) {
                throw invalid(at + ".connection_id is required");
            }
            if (!ConnectionBinding.SOURCE.equals(b.getRole()) && !ConnectionBinding.DESTINATION.equals(b.getRole())) {
                throw invalid(at + ".role must be source or destination");
            }
            String prefix = b.getPrefix();
            if (prefix == null || !PREFIX.matcher(prefix).matches()) {
                throw invalid(at + ".prefix must match " + PREFIX_PATTERN);
            }
            for (String reserved : RESERVED) {
                if (prefix.equals(reserved) || prefix.startsWith(reserved + "_")) {
                    throw invalid(at + ".prefix " + prefix + " is reserved (" + RESERVED + " and their sub-prefixes are variables of the platform)");
                }
            }
            for (String other : prefixes) {
                if (other.equals(prefix)) {
                    throw invalid(at + ".prefix " + prefix + " is used twice in this job");
                }
                if (prefix.startsWith(other + "_") || other.startsWith(prefix + "_")) {
                    throw invalid(at + ".prefix " + prefix + " and " + other + " overlap (one extends the other): their variables could collide");
                }
            }
            prefixes.add(prefix);
        }
    }

    /**
     * What the bound connection must be, once read: a supported type and its fields, and none of its names already
     * set by the user in {@code env} (the binding would overwrite it without saying so).
     */
    public static void check(int index, ConnectionBinding binding, DataConnection c, Map<String, String> userEnv) {
        String at = "connection_bindings[" + index + "]";
        if (!supports(c.getType())) {
            throw invalid(at + ": connection " + c.getId() + " is of type " + c.getType()
                    + ", a run receives the connections of type " + DataConnection.DATABASES + ", http, s3 or ecphoria only (cite it in options.connections to open its network egress)");
        }
        if (DataConnection.ECPHORIA.equals(c.getType()) && (c.getDataStoreId() == null || c.getDataStoreId().isBlank())) {
            throw invalid(at + ": connection " + c.getId() + " is an ecphoria connection that designates no managed data store (data_store_id)");
        }
        if (DataConnection.HTTP.equals(c.getType()) && (c.getBaseUrl() == null || c.getBaseUrl().isBlank())) {
            throw invalid(at + ": connection " + c.getId() + " has no base_url");
        }
        if (c.oauth() && (c.getTokenUrl() == null || c.getTokenUrl().isBlank())) {
            throw invalid(at + ": connection " + c.getId() + " authenticates by " + c.getAuthType() + " but has no token_url");
        }
        if (DataConnection.S3.equals(c.getType()) && (c.getBucketId() == null || c.getBucketId().isBlank())) {
            throw invalid(at + ": connection " + c.getId() + " has no bucket_id");
        }
        if (DataConnection.DATABASES.contains(c.getType()) && (c.getHost() == null || c.getHost().isBlank())) {
            throw invalid(at + ": connection " + c.getId() + " has no host");
        }
        if (userEnv != null) {
            for (String name : names(c.getType(), binding.getPrefix())) {
                if (userEnv.containsKey(name)) {
                    throw invalid(at + ": options.env already sets " + name + ", a variable of this binding");
                }
            }
        }
    }

    public static RuntimeException invalid(String reason) {
        return StandardErrorCodes.JOB_INVALID.wrapAsException(reason);
    }
}
