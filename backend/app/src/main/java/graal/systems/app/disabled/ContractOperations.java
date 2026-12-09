package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RequestPredicate;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Les operations du contrat REST, lues dans {@code merged.yaml} tel qu'il est embarque dans
 * {@code graal-api.jar} (le module {@code protocol} le met a la racine du classpath).
 *
 * <p>Le contrat ne declare aucun {@code servers} : toutes ses routes vivent sous
 * {@value #PREFIX}. Quelques chemins portent un discriminant de requete, heritage du legacy qui
 * servait deux operations sur le meme chemin selon un parametre :
 * {@code /tenants/{tenantId}?attribute=realm} (valeur imposee), {@code /secrets/{secretId}?data}
 * (parametre present), {@code /paymentmethods?favorite|random} (l'un OU l'autre).</p>
 */
public final class ContractOperations {

    /** Le prefixe de toutes les routes du contrat. */
    public static final String PREFIX = "/api/v1";

    /** La ressource lue : celle du module {@code protocol}, jamais une copie. */
    public static final String RESOURCE = "merged.yaml";

    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "patch");

    private ContractOperations() {
    }

    /**
     * Une operation du contrat. {@code query} est le discriminant apres {@code ?}, ou {@code null} ;
     * {@code requiredQueryParameters}, les parametres de requete que le contrat declare obligatoires
     * (certains routeurs les exigent dans leur predicat, comme {@code /verifications}).
     */
    public record Operation(HttpMethod method, String path, String query, String operationId,
                            String requestContentType, List<String> requiredQueryParameters,
                            List<MediaType> responseContentTypes, List<MediaType> requestContentTypes) {

        /**
         * Vrai si le corps envoyé ({@code Content-Type}) est l'un des types que le contrat déclare pour
         * cette opération. Sans {@code Content-Type}, ou pour une opération sans corps, tout est admis :
         * seul un type DÉCLARÉ et différent est une erreur de l'appelant (415), pas une fonction coupée.
         */
        public boolean acceptsBody(java.util.Optional<MediaType> contentType) {
            if (contentType.isEmpty() || this.requestContentTypes.isEmpty()) {
                return true;
            }
            return this.requestContentTypes.stream().anyMatch(t -> t.isCompatibleWith(contentType.get()));
        }

        /**
         * Vrai si l'en-tete {@code Accept} admet l'un des types de reponse 2xx du contrat. Sans
         * {@code Accept} explicite, ou pour une operation sans corps de reponse, tout est admis.
         */
        public boolean accepts(List<MediaType> accept) {
            if (accept.isEmpty() || this.responseContentTypes.isEmpty()) {
                return true;
            }
            return accept.stream().anyMatch(a -> this.responseContentTypes.stream().anyMatch(a::isCompatibleWith));
        }

        /** Le chemin tel qu'il est servi : {@value #PREFIX} + le chemin du contrat, sans discriminant. */
        public String route() {
            return PREFIX + this.path;
        }

        /** Ce que le contrat ecrit, a l'identique : {@code GET /tenants/{tenantId}?attribute=realm}. */
        public String signature() {
            return this.method.name() + " " + this.path + (this.query == null ? "" : "?" + this.query);
        }

        /**
         * Le discriminant de requete comme predicat : {@code a=b} impose une valeur (casse
         * ignoree, comme le fait la chaine de securite pour {@code attribute=realm}), {@code a}
         * exige la presence du parametre, {@code a|b} l'un ou l'autre.
         */
        public RequestPredicate queryPredicate() {
            if (this.query == null) {
                return request -> true;
            }
            int equals = this.query.indexOf('=');
            if (equals > 0) {
                String name = this.query.substring(0, equals);
                String value = this.query.substring(equals + 1);
                return request -> request.queryParam(name).filter(value::equalsIgnoreCase).isPresent();
            }
            List<String> names = Arrays.asList(this.query.split("\\|"));
            return request -> names.stream().anyMatch(request.queryParams()::containsKey);
        }
    }

    /** Lu une fois par processus : voir {@link #load()}. */
    private static volatile List<Operation> loaded;

    /**
     * Les operations de {@code merged.yaml}, dans l'ordre du fichier.
     *
     * <p><strong>Lu une seule fois par processus</strong> (2026-11-03, chantier démarrage). Deux
     * beans le demandent au démarrage ({@code AuditRoutes} et {@code ContractFallbackRouting}), et
     * chaque lecture analyse les 46 000 lignes du contrat sur le fil {@code main} : 680 ms à froid
     * puis 390 ms pour la seconde, mesurés sur 2 CPU (JDK 25.0.5). La liste est immuable
     * ({@code List.copyOf} partout, enregistrements) et la ressource ne change pas pendant la vie du
     * processus : la partager ne change rien pour les appelants.</p>
     */
    public static List<Operation> load() {
        List<Operation> operations = loaded;
        if (operations == null) {
            synchronized (ContractOperations.class) {
                operations = loaded;
                if (operations == null) {
                    operations = read();
                    loaded = operations;
                }
            }
        }
        return operations;
    }

    private static List<Operation> read() {
        try (InputStream in = ContractOperations.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " absent du classpath : le module protocol n'est pas embarque");
            }
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(16 * 1024 * 1024);
            Map<String, Object> contract = new Yaml(new SafeConstructor(options)).load(in);
            return parse(contract);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static List<Operation> parse(Map<String, Object> contract) {
        List<Operation> operations = new ArrayList<>();
        Map<String, Object> paths = (Map<String, Object>) contract.get("paths");
        for (Map.Entry<String, Object> path : paths.entrySet()) {
            String raw = path.getKey();
            int question = raw.indexOf('?');
            String route = question < 0 ? raw : raw.substring(0, question);
            String query = question < 0 ? null : raw.substring(question + 1);
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) path.getValue()).entrySet()) {
                String method = entry.getKey().toLowerCase(Locale.ROOT);
                if (!METHODS.contains(method)) {
                    continue;
                }
                Map<String, Object> operation = (Map<String, Object>) entry.getValue();
                operations.add(new Operation(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)), route, query,
                        String.valueOf(operation.get("operationId")), requestContentType(operation),
                        requiredQueryParameters(operation), responseContentTypes(operation), requestContentTypes(operation)));
            }
        }
        return List.copyOf(operations);
    }

    private static List<String> requiredQueryParameters(Map<String, Object> operation) {
        List<String> names = new ArrayList<>();
        if (operation.get("parameters") instanceof List<?> parameters) {
            for (Object parameter : parameters) {
                if (parameter instanceof Map<?, ?> p && "query".equals(p.get("in")) && Boolean.TRUE.equals(p.get("required"))) {
                    names.add(String.valueOf(p.get("name")));
                }
            }
        }
        return List.copyOf(names);
    }

    /** Les types des reponses 2xx ; ceux des erreurs ne disent pas ce que l'operation sert. */
    private static List<MediaType> responseContentTypes(Map<String, Object> operation) {
        Set<MediaType> types = new LinkedHashSet<>();
        if (operation.get("responses") instanceof Map<?, ?> responses) {
            for (Map.Entry<?, ?> response : responses.entrySet()) {
                if (String.valueOf(response.getKey()).startsWith("2") && response.getValue() instanceof Map<?, ?> r
                        && r.get("content") instanceof Map<?, ?> content) {
                    content.keySet().forEach(type -> types.add(MediaType.parseMediaType(String.valueOf(type))));
                }
            }
        }
        return List.copyOf(types);
    }

    /** Tous les types de corps que le contrat déclare pour l'opération ; vide sans corps. */
    private static List<MediaType> requestContentTypes(Map<String, Object> operation) {
        Set<MediaType> types = new LinkedHashSet<>();
        if (operation.get("requestBody") instanceof Map<?, ?> requestBody && requestBody.get("content") instanceof Map<?, ?> content) {
            content.keySet().forEach(type -> types.add(MediaType.parseMediaType(String.valueOf(type))));
        }
        return List.copyOf(types);
    }

    @SuppressWarnings("unchecked")
    private static String requestContentType(Map<String, Object> operation) {
        Object body = operation.get("requestBody");
        if (!(body instanceof Map<?, ?> requestBody) || !(requestBody.get("content") instanceof Map<?, ?> content)
                || content.isEmpty()) {
            return null;
        }
        return String.valueOf(((Map<String, Object>) content).keySet().iterator().next());
    }
}
