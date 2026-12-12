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
 * Les règles des connexions LIÉES à un job (ADR 0109, 2026-11-05) — forme des liaisons, types pris en charge, noms des
 * variables du run. Partagées par l'écriture du job ({@code JobManager}, 400 {@code JOB_INVALID}) et le lancement
 * ({@code scheduler.k8s.ConnectionBindings}) : un nom ne se calcule qu'ici.
 *
 * <h2>Les noms</h2>
 * <p>{@code <prefix><sep><SUFFIXE>}, où le séparateur vaut {@code __} si le préfixe contient déjà {@code __} (convention
 * des chemins de configuration de dlt : {@code DESTINATION__POSTGRES} donne {@code DESTINATION__POSTGRES__CREDENTIALS},
 * le DSN que dlt lit), {@code _} sinon ({@code SOURCE_PG} donne {@code SOURCE_PG_PASSWORD}). Les suffixes par famille :
 * {@link #DATABASE_SUFFIXES}, {@link #HTTP_SUFFIXES}, {@link #S3_SUFFIXES}.</p>
 *
 * <h2>Pourquoi les préfixes réservés et l'imbrication interdite</h2>
 * <p>Les variables d'une liaison sont posées APRÈS celles de l'utilisateur et de la plateforme : sans ces deux règles,
 * un préfixe {@code AWS} remplacerait les clés S3 du low-code, un préfixe {@code GRAAL} les variables du run, et deux
 * liaisons {@code A} et {@code A_BASE} produiraient toutes deux {@code A_BASE_URL}.</p>
 */
public final class ConnectionBindingRules {

    /** Au plus 16 liaisons par job (comme les connexions citées, {@link RunConnections#MAX}). */
    public static final int MAX = 16;
    public static final String PREFIX_PATTERN = "^[A-Z][A-Z0-9_]{0,47}$";
    private static final Pattern PREFIX = Pattern.compile(PREFIX_PATTERN);

    /** Les préfixes des variables de la plateforme et des outils du pod : un préfixe de liaison ne les prend pas. */
    public static final List<String> RESERVED = List.of("GRAAL", "LOWCODE", "OTEL", "AWS", "KRB5", "HADOOP", "SPARK",
            "JDK", "JAVA", "PYTHON", "LIQUIBASE", "POD", "NODE", "VIDEO");

    /** Ce que porte une variable : une valeur en clair dans le Job, une valeur du Secret du run, un fichier monté. */
    public enum Kind { PLAIN, SECRET, FILE }

    public static final List<String> DATABASE_SUFFIXES = List.of("TYPE", "ROLE", "HOST", "PORT", "DATABASE", "SCHEMA", "USER",
            "SSLMODE", "SSLROOTCERT", "PASSWORD", "URL", "CREDENTIALS", "JDBC_URL");
    /**
     * {@code URL} porte la même valeur que {@code BASE_URL} (2026-11-06 : client360 lit {@code BOOND_API_URL},
     * {@code WEBFLOW_API_URL}… ; un préfixe {@code BOOND_API} les fournit). Les modes OAuth (ADR 0112) ajoutent
     * {@code TOKEN_URL}, {@code CLIENT_ID}, {@code SCOPE} (en clair), les chemins
     * {@code TOKEN_FILE} et {@code AUTH_HEADER_FILE}, et {@code TOKEN_EXPIRES_AT}, exporté depuis son fichier comme
     * {@code TOKEN} et {@code AUTH_HEADER}.
     */
    public static final List<String> HTTP_SUFFIXES = List.of("TYPE", "ROLE", "BASE_URL", "URL", "USER", "PASSWORD", "TOKEN",
            "AUTH_HEADER_NAME", "AUTH_HEADER", "TOKEN_URL", "CLIENT_ID", "SCOPE", "TOKEN_FILE", "AUTH_HEADER_FILE", "TOKEN_EXPIRES_AT");
    public static final List<String> S3_SUFFIXES = List.of("TYPE", "ROLE", "ENDPOINT_URL", "BUCKET", "REGION", "PATH", "URL",
            "ACCESS_KEY_ID", "SECRET_ACCESS_KEY");

    /**
     * Un magasin {@code ecphoria} (ADR 0109 étendue, ADR 0126) : l'adresse REST, la clé de LA liaison (jamais celle d'administration),
     * le locataire fixe du magasin et, seulement si l'adresse est en https, le certificat racine à épingler.
     */
    public static final List<String> ECPHORIA_SUFFIXES = List.of("TYPE", "ROLE", "BASE_URL", "API_KEY", "TENANT", "SSLROOTCERT");

    private ConnectionBindingRules() {
    }

    /**
     * Les types qu'une liaison sait remettre à un run : les bases, {@code http}, {@code s3} et {@code ecphoria}. Les autres
     * magasins gérés (neo4j, milvus, qdrant, opensearch) ne se lient qu'implicitement, par un DAG low-code.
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

    /** Tous les noms qu'une liaison de ce type PEUT produire (selon les champs de la connexion, certains restent absents). */
    public static List<String> names(String type, String prefix) {
        List<String> suffixes = DataConnection.HTTP.equals(type) ? HTTP_SUFFIXES
                : DataConnection.S3.equals(type) ? S3_SUFFIXES
                : DataConnection.ECPHORIA.equals(type) ? ECPHORIA_SUFFIXES
                : DataConnection.DATABASES.contains(type) ? DATABASE_SUFFIXES : List.of();
        List<String> names = new ArrayList<>(suffixes.size());
        suffixes.forEach(s -> names.add(name(prefix, s)));
        return names;
    }

    /** Les connexions que le job cite ({@code connections}) et celles qu'il LIE, sans doublon, dans cet ordre. */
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
     * La forme des liaisons, sans rien lire : au plus {@value #MAX}, une connexion, un rôle {@code source} ou
     * {@code destination}, un préfixe {@value #PREFIX_PATTERN} hors {@link #RESERVED}, unique, et qu'aucun autre ne
     * prolonge ({@code A} et {@code A_B} : refusé). 400 {@code JOB_INVALID} qui nomme la liaison.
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
     * Ce que la connexion liée doit être, une fois lue : un type pris en charge et ses champs, et aucun de ses noms déjà
     * posé par l'utilisateur dans {@code env} (la liaison l'écraserait sans le dire).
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
