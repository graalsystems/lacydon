package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Ecphoria (ADR 0120, moteur de la famille {@code search}) : une mémoire documentaire interrogeable (recherche hybride,
 * lexicale et vectorielle) qui tient dans un seul binaire.
 *
 * <ul>
 *   <li>{@code embedding} : le fournisseur de vecteurs ({@code none}, {@code ollama}, {@code openai_compatible},
 *       {@code local}), son modèle, sa dimension et son adresse ;</li>
 *   <li>{@code lexical_profile} : {@code default} ou {@code multilingual} ;</li>
 *   <li>{@code client_keys} : des clés d'API déclarées par leur EMPREINTE seule ({@code sha256}) — la plateforme ne
 *       détient jamais le secret d'un client ; Ecphoria les accepte sous la forme {@code sha256:<64 hex>@<locataire>:<rôle>} ;</li>
 *   <li>{@code external_clients} : des pods hors du locataire (un namespace et les labels de leurs pods) admis en entrée
 *       sur le port client par la NetworkPolicy du magasin.</li>
 * </ul>
 *
 * <p>Ces options se posent à la création du magasin ; après elle, seuls {@code client_keys} et {@code external_clients} se
 * modifient (PATCH : {@link #accessSettings()}), {@code embedding} et {@code lexical_profile} jamais
 * ({@link #indexSettings()}, 400 {@code DATASTORE_OPTIONS_IMMUTABLE}). {@link #validate()} refuse, en 400 {@code DATASTORE_INVALID} qui
 * nomme le champ, tout ce qui sortirait de ces formes (rôle inconnu, empreinte qui n'est pas 64 chiffres hexadécimaux
 * minuscules, noms en double, namespace qui n'est pas une étiquette DNS, {@code pod_labels} vide : un sélecteur de pods
 * vide ouvrirait tout un namespace).</p>
 */
@Getter
@Setter
public class EcphoriaDataStoreOptions extends DataStoreOptions {

    public static final String LEXICAL_DEFAULT = "default";
    public static final String LEXICAL_MULTILINGUAL = "multilingual";
    public static final List<String> LEXICAL_PROFILES = List.of(LEXICAL_DEFAULT, LEXICAL_MULTILINGUAL);

    public static final String EMBEDDING_NONE = "none";
    public static final List<String> EMBEDDING_PROVIDERS = List.of(EMBEDDING_NONE, "ollama", "openai_compatible", "local");

    /** Les rôles d'une clé cliente : {@code service} lit et peut affirmer les principaux d'un appelant (contrat C3). */
    public static final List<String> ROLES = List.of("reader", "writer", "service", "admin");

    public static final int MAX_CLIENT_KEYS = 20;
    public static final int MAX_EXTERNAL_CLIENTS = 20;
    public static final int MAX_POD_LABELS = 10;
    public static final int MAX_DIMENSION = 8192;

    private static final Pattern NAME = Pattern.compile("[a-z0-9]([a-z0-9_-]{0,61}[a-z0-9])?");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    /** Un segment de label Kubernetes (nom ou valeur), 63 caractères au plus. */
    private static final Pattern LABEL_NAME = Pattern.compile("[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?");
    private static final Pattern LABEL_VALUE = Pattern.compile("([A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?)?");
    private static final Pattern DNS_SUBDOMAIN = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");

    private Embedding embedding;
    private String lexicalProfile;
    private List<ClientKey> clientKeys;
    private List<ExternalClient> externalClients;

    @Override
    public String engine() {
        return "ecphoria";
    }

    /** Le fournisseur de vecteurs. */
    @Getter
    @Setter
    public static class Embedding {
        private String provider;
        private String model;
        private Integer dimension;
        private String url;
    }

    /** Une clé d'API déclarée par son empreinte : jamais le secret. */
    @Getter
    @Setter
    public static class ClientKey {
        private String name;
        private String role;
        private String sha256;
    }

    /** Des pods d'un autre namespace admis sur le port client. */
    @Getter
    @Setter
    public static class ExternalClient {
        private String namespace;
        private Map<String, String> podLabels;
    }

    /** Le profil lexical, {@code default} si absent. */
    public String effectiveLexicalProfile() {
        return lexicalProfile == null || lexicalProfile.isBlank() ? LEXICAL_DEFAULT : lexicalProfile.strip().toLowerCase(Locale.ROOT);
    }

    /** Le fournisseur de vecteurs, {@code none} si absent. */
    public String effectiveProvider() {
        return embedding == null || embedding.getProvider() == null || embedding.getProvider().isBlank()
                ? EMBEDDING_NONE : embedding.getProvider().strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Valide et normalise EN PLACE (casse du fournisseur, du profil, du rôle, de l'empreinte) ; 400
     * {@code DATASTORE_INVALID} nommant le champ sinon.
     */
    public void validate() {
        validateEmbedding();
        String profile = effectiveLexicalProfile();
        if (!LEXICAL_PROFILES.contains(profile)) {
            throw invalid("options.lexical_profile must be one of " + LEXICAL_PROFILES);
        }
        this.lexicalProfile = profile;
        validateClientKeys();
        validateExternalClients();
    }

    private void validateEmbedding() {
        if (embedding == null) {
            return;
        }
        String provider = effectiveProvider();
        if (!EMBEDDING_PROVIDERS.contains(provider)) {
            throw invalid("options.embedding.provider must be one of " + EMBEDDING_PROVIDERS);
        }
        embedding.setProvider(provider);
        if (embedding.getModel() != null) {
            String model = embedding.getModel().strip();
            if (model.length() > 200 || model.chars().anyMatch(c -> Character.isISOControl(c) || c == '"' || c == '\\')) {
                throw invalid("options.embedding.model is at most 200 characters, without control characters, quotes or backslashes");
            }
            embedding.setModel(model.isEmpty() ? null : model);
        }
        if (embedding.getDimension() != null && (embedding.getDimension() < 1 || embedding.getDimension() > MAX_DIMENSION)) {
            throw invalid("options.embedding.dimension must be between 1 and " + MAX_DIMENSION);
        }
        if (embedding.getUrl() != null) {
            String url = embedding.getUrl().strip();
            if (!url.isEmpty()) {
                boolean http = url.startsWith("http://") || url.startsWith("https://");
                if (!http || url.length() > 2048 || url.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c) || c == '"' || c == '\\')) {
                    throw invalid("options.embedding.url must be an http(s) address (2048 characters at most, no whitespace or quote)");
                }
            }
            embedding.setUrl(url.isEmpty() ? null : url);
        }
        if (EMBEDDING_NONE.equals(provider) && (embedding.getUrl() != null || embedding.getModel() != null)) {
            throw invalid("options.embedding.model and url are meaningless with provider none");
        }
    }

    private void validateClientKeys() {
        if (clientKeys == null) {
            return;
        }
        if (clientKeys.size() > MAX_CLIENT_KEYS) {
            throw invalid("options.client_keys holds at most " + MAX_CLIENT_KEYS + " keys");
        }
        Set<String> names = new HashSet<>();
        for (int i = 0; i < clientKeys.size(); i++) {
            ClientKey key = clientKeys.get(i);
            String at = "options.client_keys[" + i + "]";
            if (key == null) {
                throw invalid(at + " is empty");
            }
            String name = key.getName() == null ? "" : key.getName().strip();
            if (!NAME.matcher(name).matches()) {
                throw invalid(at + ".name must be 1 to 63 lowercase letters, digits, '-' or '_', starting and ending with a letter or digit");
            }
            if (!names.add(name)) {
                throw invalid(at + ".name '" + name + "' is already used by another client key");
            }
            key.setName(name);
            String role = key.getRole() == null ? "" : key.getRole().strip().toLowerCase(Locale.ROOT);
            if (!ROLES.contains(role)) {
                throw invalid(at + ".role must be one of " + ROLES);
            }
            key.setRole(role);
            String sha = key.getSha256() == null ? "" : key.getSha256().strip();
            if (!SHA256.matcher(sha).matches()) {
                throw invalid(at + ".sha256 must be exactly 64 lowercase hexadecimal characters (the SHA-256 of the secret, never the secret)");
            }
            key.setSha256(sha);
        }
    }

    private void validateExternalClients() {
        if (externalClients == null) {
            return;
        }
        if (externalClients.size() > MAX_EXTERNAL_CLIENTS) {
            throw invalid("options.external_clients holds at most " + MAX_EXTERNAL_CLIENTS + " entries");
        }
        for (int i = 0; i < externalClients.size(); i++) {
            ExternalClient client = externalClients.get(i);
            String at = "options.external_clients[" + i + "]";
            if (client == null) {
                throw invalid(at + " is empty");
            }
            String namespace = client.getNamespace() == null ? "" : client.getNamespace().strip();
            if (!DNS_LABEL.matcher(namespace).matches()) {
                throw invalid(at + ".namespace must be a DNS label (lowercase letters, digits and '-', 63 characters at most)");
            }
            client.setNamespace(namespace);
            Map<String, String> labels = client.getPodLabels();
            if (labels == null || labels.isEmpty()) {
                // Un sélecteur de pods vide admettrait TOUS les pods du namespace.
                throw invalid(at + ".pod_labels is required: an empty selector would open the whole namespace " + namespace);
            }
            if (labels.size() > MAX_POD_LABELS) {
                throw invalid(at + ".pod_labels holds at most " + MAX_POD_LABELS + " labels");
            }
            Map<String, String> clean = new LinkedHashMap<>();
            for (Map.Entry<String, String> label : new java.util.TreeMap<>(labels).entrySet()) {
                String key = label.getKey() == null ? "" : label.getKey().strip();
                String value = label.getValue() == null ? "" : label.getValue().strip();
                if (!labelKey(key)) {
                    throw invalid(at + ".pod_labels has an invalid label name '" + printable(key) + "'");
                }
                if (!LABEL_VALUE.matcher(value).matches()) {
                    throw invalid(at + ".pod_labels['" + key + "'] is not a valid label value (63 characters at most)");
                }
                clean.put(key, value);
            }
            client.setPodLabels(clean);
        }
    }

    /** {@code [prefixe DNS/]nom}, comme un label Kubernetes. */
    private static boolean labelKey(String key) {
        int slash = key.indexOf('/');
        if (slash < 0) {
            return LABEL_NAME.matcher(key).matches();
        }
        String prefix = key.substring(0, slash);
        return DNS_SUBDOMAIN.matcher(prefix).matches() && LABEL_NAME.matcher(key.substring(slash + 1)).matches();
    }

    private static String printable(String s) {
        String shown = s.length() > 40 ? s.substring(0, 40) + "…" : s;
        return shown.replaceAll("\\p{Cntrl}", "?");
    }

    private static graal.systems.core.InternalException invalid(String message) {
        return StandardErrorCodes.DATASTORE_INVALID.wrapAsException(message);
    }

    /**
     * Ce qui fixe l'index du magasin : fournisseur, modèle, dimension et adresse des vecteurs, profil lexical. Les changer
     * rendrait les vecteurs et les jetons déjà écrits incohérents avec les requêtes : cette valeur canonique ne change
     * jamais après la création. À comparer après {@link #validate()} (normalisation).
     */
    public String indexSettings() {
        Embedding e = embedding;
        return String.join("|", effectiveProvider(),
                e == null || e.getModel() == null || e.getModel().isBlank() ? "" : e.getModel().strip(),
                e == null || e.getDimension() == null ? "" : String.valueOf(e.getDimension()),
                e == null || e.getUrl() == null || e.getUrl().isBlank() ? "" : e.getUrl().strip(),
                effectiveLexicalProfile());
    }

    /**
     * Ce qui se modifie après la création : les clés clientes (nom, rôle, empreinte) et les clients externes (namespace,
     * labels), indépendamment de l'ordre de déclaration. Deux options de même valeur canonique ne demandent aucun geste.
     */
    public String accessSettings() {
        List<String> keys = new ArrayList<>();
        for (ClientKey k : clientKeysOrEmpty()) {
            keys.add(k.getName() + ":" + k.getRole() + ":" + k.getSha256());
        }
        java.util.Collections.sort(keys);
        List<String> clients = new ArrayList<>();
        for (ExternalClient c : externalClientsOrEmpty()) {
            clients.add(c.getNamespace() + ":" + new java.util.TreeMap<>(c.getPodLabels() == null ? Map.<String, String>of() : c.getPodLabels()));
        }
        java.util.Collections.sort(clients);
        return keys + "/" + clients;
    }

    /** Les clés déclarées (jamais {@code null}). */
    public List<ClientKey> clientKeysOrEmpty() {
        return clientKeys == null ? List.of() : new ArrayList<>(clientKeys);
    }

    /** Les clients externes (jamais {@code null}). */
    public List<ExternalClient> externalClientsOrEmpty() {
        return externalClients == null ? List.of() : new ArrayList<>(externalClients);
    }
}
