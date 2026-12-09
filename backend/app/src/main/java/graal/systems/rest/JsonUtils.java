package graal.systems.rest;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

/**
 * Frontière unique entre les deux Jackson du backend.
 *
 * <p>Le contrat REST expose du JSON Patch (RFC 6902), implémenté par
 * {@code com.github.java-json-tools:json-patch}. Cette bibliothèque est figée depuis 2020 et
 * n'existe que pour Jackson&nbsp;2 : {@link JsonPatch#fromJson} et {@link JsonPatch#apply}
 * prennent et rendent des {@code com.fasterxml.jackson.databind.JsonNode}. Tout le reste du
 * backend est passé à Jackson&nbsp;3 ({@code tools.jackson.*}), et Spring Boot&nbsp;4 publie
 * volontairement les deux BOM ({@code jackson-2-bom} et {@code jackson-bom}) pour permettre cette
 * cohabitation.</p>
 *
 * <p>Cette classe est le SEUL endroit du backend où un type Jackson&nbsp;2 est nommé. Les handlers
 * REST ne manipulent que du Jackson&nbsp;3 ({@code tools.jackson.databind.JsonNode}, le
 * {@code ObjectMapper} applicatif) et la valeur opaque {@link JsonPatch}.</p>
 *
 * <h2>Comment se fait la traversée</h2>
 * <p>Les deux bibliothèques ne partagent aucun type : {@code tools.jackson.databind.JsonNode} et
 * {@code com.fasterxml.jackson.databind.JsonNode} n'ont ni ancêtre ni interface communs. Le seul
 * pont possible est donc le <strong>texte JSON</strong> : on sérialise l'arbre d'un côté, on le
 * relit de l'autre.</p>
 *
 * <h2>Fidélité du pont : ce qui a été mesuré</h2>
 * <ul>
 *   <li><strong>Décimaux</strong> : les deux réglages du mapper de pont sont indispensables.
 *       Sans {@link DeserializationFeature#USE_BIG_DECIMAL_FOR_FLOATS}, {@code 10.00} est relu en
 *       {@code double} et ressort {@code 10.0} (échelle perdue). Avec, mais sans désactiver
 *       {@link JsonNodeFeature#STRIP_TRAILING_BIGDECIMAL_ZEROES}, la fabrique de nœuds de Jackson 2
 *       applique {@code stripTrailingZeros()} et {@code 10.00} ressort {@code 1E+1}. Avec les deux,
 *       {@code 10.00} reste {@code 10.00}, identique à ce que produit Jackson 3 seul. Cela compte
 *       pour les montants de {@code billing} (Invoice, Price, PaymentMethod).
 *       À noter : le code d'origine, entièrement Jackson 2, produisait {@code 1E+1} — ce pont est
 *       donc plus fidèle que lui, et aligné sur Jackson 3.
 *       Ces deux réglages ne suffisent cependant que pour les valeurs de l'entité cible : celles
 *       portées par le document de patch sont désérialisées à part, d'où le choix fait dans
 *       {@link #toJsonPatch}.</li>
 *   <li><strong>Entiers</strong> : un champ {@code long} de petite valeur revient en
 *       {@code IntNode} (relecture depuis le texte), là où {@code convertValue} produisait un
 *       {@code LongNode}. Sans effet sur {@code add} / {@code remove} / {@code replace} / {@code move}
 *       / {@code copy}. En revanche l'opération {@code test} compare les entiers par
 *       {@code JsonNode.equals()} (via {@code JsonNumEquals}), et {@code IntNode(5)} n'est pas égal à
 *       {@code LongNode(5)} : un {@code test} sur un champ {@code long} de petite valeur échouait
 *       avant et réussit maintenant. C'est le comportement attendu par la RFC 6902, mais c'est un
 *       changement.</li>
 *   <li><strong>Non-nombres</strong> : {@code NaN} et les infinis sont écrits entre guillemets par
 *       défaut et reviennent donc en chaînes, là où {@code convertValue} conservait un
 *       {@code DoubleNode}. Aucune entité du domaine n'en produit aujourd'hui.</li>
 *   <li><strong>Ordre des clés, échappements, caractères non ASCII</strong> : préservés — les deux
 *       bibliothèques stockent les objets dans un {@code LinkedHashMap} et l'échappement est
 *       symétrique.</li>
 *   <li><strong>Coût</strong> : deux sérialisations texte supplémentaires par requête {@code PATCH},
 *       proportionnelles à la taille de l'entité.</li>
 * </ul>
 */
@Slf4j
public abstract class JsonUtils {

    /**
     * Mapper Jackson 2 réservé au pont : il ne sert qu'à lire et écrire des arbres, jamais à
     * (dé)sérialiser une entité du domaine. Il n'a donc besoin d'aucune configuration applicative.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper PONT_JACKSON_2 =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    // Sans ceci, 10.00 est relu en double puis réécrit 10.0 : les montants de
                    // billing perdraient leur échelle.
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    // Sans ceci, la fabrique de nœuds de Jackson 2 applique stripTrailingZeros()
                    // et 10.00 devient 1E+1. Jackson 3 n'a plus ce comportement : il faut le
                    // désactiver explicitement côté Jackson 2 pour que l'aller-retour soit neutre.
                    .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .build();

    /**
     * Mapper Jackson 3 réservé au pont : il ne sert qu'à écrire en texte l'arbre du corps de
     * requête déjà décodé par le codec de WebFlux.
     */
    private static final ObjectMapper PONT_JACKSON_3 = JsonMapper.builder().build();

    /**
     * Convertit le corps d'une requête {@code PATCH} (arbre Jackson 3) en {@link JsonPatch}.
     *
     * <p>On désérialise le document avec {@link #PONT_JACKSON_2} plutôt que par
     * {@code JsonPatch.fromJson(...)}. Ce n'est pas un détail : {@code fromJson} délègue à un
     * {@code ObjectReader} statique de {@code jackson-coreutils}, construit sur
     * {@code JsonNodeFactory.instance} — donc avec {@code stripTrailingZeros()} actif. Une valeur
     * {@code 19.90} portée par le patch lui-même serait ramenée à {@code 19.9} <em>avant</em>
     * d'atteindre l'entité, et nos deux réglages de {@link #PONT_JACKSON_2} n'y pourraient rien :
     * ils ne gouvernent que l'arbre de l'entité cible. En passant par notre propre mapper, les
     * valeurs injectées par le patch sont protégées comme celles de l'entité.</p>
     *
     * <p>{@code JsonPatch} est désérialisable directement : son constructeur porte
     * {@code @JsonCreator} et {@code JsonPatchOperation} déclare ses six sous-types via
     * {@code @JsonTypeInfo(property = "op")}. Les six opérations ont été vérifiées.</p>
     *
     * @param patchDocument le document JSON Patch tel que décodé par WebFlux
     * @return le patch RFC 6902 prêt à être appliqué par {@link #applyPatch}
     */
    /**
     * Un champ en ÉCRITURE SEULE (une valeur de secret) n'est pas dans le document que sérialise
     * {@link #applyPatch} : un {@code replace} y échoue (« no such path »), et la valeur ne pouvait donc
     * jamais être remplacée par un PATCH (2026-10-05, rotation d'un secret depuis la console). Sépare du
     * patch les opérations {@code add} / {@code replace} sur {@code /<field>} : {@code value} porte la
     * dernière valeur demandée (vide si aucune), {@code others} le reste du patch, et {@code removed} dit si
     * le patch tente de retirer le champ (à refuser par l'appelant).
     */
    public record WriteOnlyPatch(tools.jackson.databind.JsonNode others, java.util.Optional<String> value, boolean removed) {
    }

    public static WriteOnlyPatch splitWriteOnly(tools.jackson.databind.JsonNode patchDocument, String field) {
        if (patchDocument == null || !patchDocument.isArray()) {
            return new WriteOnlyPatch(patchDocument, java.util.Optional.empty(), false);
        }
        String path = "/" + field;
        tools.jackson.databind.node.ArrayNode others = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        java.util.Optional<String> value = java.util.Optional.empty();
        boolean removed = false;
        for (tools.jackson.databind.JsonNode op : patchDocument) {
            String operation = op.path("op").asString("");
            if (path.equals(op.path("path").asString(""))) {
                if (("add".equals(operation) || "replace".equals(operation)) && op.has("value") && op.get("value").isString()) {
                    value = java.util.Optional.of(op.get("value").asString());
                    continue;
                }
                if ("remove".equals(operation)) {
                    removed = true;
                    continue;
                }
            }
            others.add(op);
        }
        return new WriteOnlyPatch(others, value, removed);
    }

    public static JsonPatch toJsonPatch(JsonNode patchDocument) {
        if (patchDocument == null) {
            // Même contrat que JsonPatch.fromJson, qui refuse null par un NullPointerException.
            throw new NullPointerException("le document JSON Patch est absent");
        }
        try {
            return PONT_JACKSON_2.readValue(PONT_JACKSON_3.writeValueAsString(patchDocument), JsonPatch.class);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Applique un patch RFC 6902 à une entité et rend l'entité patchée.
     *
     * <p>Remplace, dans chaque handler, le triplet
     * {@code convertValue} / {@code patch.apply} / {@code treeToValue}. La (dé)sérialisation de
     * l'entité reste faite par le {@code ObjectMapper} applicatif passé en paramètre, afin de
     * conserver exactement la configuration du service (stratégie de nommage, inclusion, formats de
     * date). Seule la traversée arbre&nbsp;↔&nbsp;arbre passe par le mapper de pont.</p>
     *
     * <p>Les exceptions sont celles d'avant : un patch invalide remonte tel quel en
     * {@link JsonPatchException}, sans enrobage.</p>
     *
     * @param objectMapper le {@code ObjectMapper} Jackson 3 du service
     * @param patch        le patch à appliquer
     * @param cible        l'entité à patcher
     * @param type         la classe de l'entité, pour la relecture
     * @return l'entité patchée
     */
    @SneakyThrows
    public static <T> T applyPatch(ObjectMapper objectMapper, JsonPatch patch, T cible, Class<T> type) {
        // Entité -> texte, avec le mapper applicatif (Jackson 3).
        com.fasterxml.jackson.databind.JsonNode avant = PONT_JACKSON_2.readTree(objectMapper.writeValueAsString(cible));
        com.fasterxml.jackson.databind.JsonNode apres;
        try {
            com.fasterxml.jackson.databind.JsonNode visible =
                    PONT_JACKSON_2.readTree(objectMapper.writerWithView(graal.systems.core.Views.Public.class).writeValueAsString(cible));
            refuseHiddenReads(patch, avant, visible);
            HiddenValues hidden = new HiddenValues();
            apres = hidden.restore(patch.apply(hidden.mask(avant, visible, "")), "");
        } catch (JsonPatchException e) {
            // Remplace la trace du fork de ReplaceOperation, supprimé : on nomme l'entité et la
            // cause, sans recopier le document ni la valeur du patch (Secret, Identity,
            // PaymentMethod passent par ici).
            log.debug("Échec d'application du JSON Patch sur {} : {}", type.getSimpleName(), e.getMessage());
            throw e;
        }
        apres = keepDesignation(avant, apres);
        // Texte -> entité, avec le mapper applicatif (Jackson 3).
        return objectMapper.readValue(PONT_JACKSON_2.writeValueAsString(apres), type);
    }

    /**
     * Un patch ne LIT que ce que la vue publique montre (audit du 2026-10-25, suite de l'ADR 0088). Le document
     * patché est l'entité ENTIÈRE, champs {@code @JsonView(Views.Internal.class)} compris : {@code copy} du
     * {@code secret} d'une identité ou de la cible d'un appareil vers {@code /description} le rendait dans la
     * réponse, {@code test} en faisait un oracle, {@code move} le déplaçait. Toute opération dont la source
     * ({@code from} d'un {@code copy} / {@code move}, {@code path} d'un {@code test}) n'est pas identique dans
     * la vue publique est refusée (400 {@code INVALID_PATCH}) — la racine et les ancêtres d'un champ caché
     * compris. Les écritures ({@code add}, {@code replace}, {@code remove}) ne lisent rien : inchangées.
     *
     * <p>Ce contrôle donne un refus lisible pour les cas directs ; la garantie vient de {@link HiddenValues},
     * qui ne dépend pas de la lecture des pointeurs (revue du 2026-10-25 : {@code /items/+1} ou un index décalé
     * par un {@code add} préalable passaient un contrôle fait une seule fois sur le document de départ).</p>
     */
    static void refuseHiddenReads(JsonPatch patch, com.fasterxml.jackson.databind.JsonNode avant,
                                  com.fasterxml.jackson.databind.JsonNode visible) throws JsonPatchException {
        for (com.fasterxml.jackson.databind.JsonNode operation : PONT_JACKSON_2.<com.fasterxml.jackson.databind.JsonNode>valueToTree(patch)) {
            String op = operation.path("op").asText("");
            String source = switch (op) {
                case "copy", "move" -> operation.path("from").asText(null);
                case "test" -> operation.path("path").asText(null);
                default -> null;
            };
            if (source == null) {
                continue;
            }
            com.fasterxml.jackson.core.JsonPointer pointer = com.fasterxml.jackson.core.JsonPointer.compile(source);
            com.fasterxml.jackson.databind.JsonNode read = avant.at(pointer);
            if (!read.isMissingNode() && !read.equals(visible.at(pointer))) {
                throw new JsonPatchException(op + " reads " + (source.isEmpty() ? "/" : source) + ", which is not readable");
            }
        }
    }

    /**
     * Le patch s'applique à un document dont chaque valeur que la vue publique ne montre pas est remplacée par une
     * sentinelle unique (le modèle de {@code KubeconfigPatchGuard}). Après le patch, chaque sentinelle doit être
     * à SA place et une seule fois : elle y reprend sa valeur. Ailleurs ou en double, une opération l'a lue
     * ({@code copy}, {@code move}) : refus. Absente, une écriture l'a remplacée : la nouvelle valeur reste. Un
     * {@code test} ne compare jamais qu'à la sentinelle.
     */
    static final class HiddenValues {

        private final String prefix = "hidden-" + java.util.UUID.randomUUID() + "-";
        private final java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> originals = new java.util.HashMap<>();
        private final java.util.Map<String, String> places = new java.util.HashMap<>();
        private final java.util.Set<String> restored = new java.util.HashSet<>();

        com.fasterxml.jackson.databind.JsonNode mask(com.fasterxml.jackson.databind.JsonNode full,
                                                    com.fasterxml.jackson.databind.JsonNode visible, String pointer) {
            if (full.isObject()) {
                com.fasterxml.jackson.databind.node.ObjectNode masked = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                for (java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> field : full.properties()) {
                    com.fasterxml.jackson.databind.JsonNode seen = visible != null && visible.isObject() ? visible.get(field.getKey()) : null;
                    masked.set(field.getKey(), mask(field.getValue(), seen, pointer + "/" + escape(field.getKey())));
                }
                return masked;
            }
            if (full.isArray()) {
                boolean same = visible != null && visible.isArray() && visible.size() == full.size();
                com.fasterxml.jackson.databind.node.ArrayNode masked = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
                for (int i = 0; i < full.size(); i++) {
                    masked.add(mask(full.get(i), same ? visible.get(i) : null, pointer + "/" + i));
                }
                return masked;
            }
            if (full.isNull() || full.equals(visible)) {
                return full;
            }
            String sentinel = this.prefix + this.originals.size();
            this.originals.put(sentinel, full);
            this.places.put(sentinel, pointer);
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.textNode(sentinel);
        }

        com.fasterxml.jackson.databind.JsonNode restore(com.fasterxml.jackson.databind.JsonNode node, String pointer) throws JsonPatchException {
            if (node instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                for (java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> field : object.properties()) {
                    field.setValue(restore(field.getValue(), pointer + "/" + escape(field.getKey())));
                }
                return object;
            }
            if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
                for (int i = 0; i < array.size(); i++) {
                    array.set(i, restore(array.get(i), pointer + "/" + i));
                }
                return array;
            }
            if (node.isTextual() && node.asText().contains(this.prefix)) {
                String sentinel = node.asText();
                if (!pointer.equals(this.places.get(sentinel)) || !this.restored.add(sentinel)) {
                    throw new JsonPatchException("the patch reads a value which is not readable");
                }
                return this.originals.get(sentinel);
            }
            return node;
        }

        private static String escape(String name) {
            return name.replace("~", "~0").replace("/", "~1");
        }
    }

    /**
     * Les champs qui DÉSIGNENT la ressource : son id, ses rattachements, sa création. Audit du
     * 2026-10-02 (lot A) : les managers vérifient le droit sur l'objet LU (l'id de l'URL), puis
     * écrivent l'objet PATCHÉ — un {@code replace /id} réécrivait une AUTRE ressource (constaté pour
     * les secrets, les bridges, les groupes ; 24 managers sur 31 ne remettaient pas l'id), et un
     * {@code replace /project_id} déplaçait un job dans un projet où personne n'avait vérifié le droit.
     * Ils ne se changent jamais par un PATCH : la valeur d'avant est remise, un champ absent ne s'ajoute pas.
     */
    static final java.util.Set<String> DESIGNATION = java.util.Set.of(
            "id", "created",
            "tenant_id", "tenantId", "project_id", "projectId", "job_id", "jobId",
            "workflow_id", "workflowId", "experiment_id", "experimentId", "run_id", "runId",
            "layer_id", "layerId", "database_id", "databaseId", "table_id", "tableId",
            "runtime_id", "runtimeId", "model_id", "modelId",
            // Le lien vers le compte du fournisseur d'identité (le `sub` des jetons, dette 15) :
            // `PATCH /users/{id}` est permis à l'utilisateur sur lui-même SANS droit, et réécrivait
            // ce lien — un compte local rattaché au compte Keycloak d'un autre.
            "remote_user_id", "remoteUserId",
            // Le client Keycloak d'une identité (revue du 2026-10-25) : réécrit, la rotation du secret et la
            // suppression visaient le client d'une AUTRE identité du realm.
            "remote_identity_id", "remoteIdentityId");

    static com.fasterxml.jackson.databind.JsonNode keepDesignation(com.fasterxml.jackson.databind.JsonNode avant,
                                                                  com.fasterxml.jackson.databind.JsonNode apres) {
        if (!(apres instanceof com.fasterxml.jackson.databind.node.ObjectNode patched) || !avant.isObject()) {
            return apres;
        }
        for (String field : DESIGNATION) {
            if (avant.has(field)) {
                patched.set(field, avant.get(field));
            } else {
                patched.remove(field);
            }
        }
        return patched;
    }
}
